package io.horizontalsystems.solanakit.transactions

import com.solana.actions.Action
import com.solana.core.PublicKey
import com.solana.core.TransactionInstruction
import io.horizontalsystems.solanakit.ISigner
import io.horizontalsystems.solanakit.RawTransaction
import io.horizontalsystems.solanakit.SignatureVerifier
import io.horizontalsystems.solanakit.SolanaKit
import io.horizontalsystems.solanakit.core.TokenAccountManager
import io.horizontalsystems.solanakit.database.transaction.TransactionStorage
import io.horizontalsystems.solanakit.models.Address
import io.horizontalsystems.solanakit.models.FullTokenTransfer
import io.horizontalsystems.solanakit.models.FullTransaction
import io.horizontalsystems.solanakit.models.TokenAccount
import io.horizontalsystems.solanakit.models.TokenTransfer
import io.horizontalsystems.solanakit.models.Transaction
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext
import com.squareup.moshi.Moshi
import com.squareup.moshi.kotlin.reflect.KotlinJsonAdapterFactory
import org.sol4k.Connection
import org.sol4k.Constants.TOKEN_2022_PROGRAM_ID
import org.sol4k.RpcUrl
import org.sol4k.VersionedTransaction
import org.sol4k.api.Blockhash
import org.sol4k.api.Commitment
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.math.BigDecimal
import java.time.Instant
import java.util.Base64

class TransactionManager(
    private val address: Address,
    private val storage: TransactionStorage,
    private val rpcAction: Action,
    private val tokenAccountManager: TokenAccountManager,
    private val rpcEndpointUrl: String,
    private val httpClient: OkHttpClient,
    // Raw transactions have always gone out through the public mainnet node.
    private val rawTransactionRpcUrl: String = RpcUrl.MAINNNET.value
) {

    private val addressString = address.publicKey.toBase58()
    private val token2022Sender = Token2022Sender(rpcEndpointUrl)
    private val _transactionsFlow = MutableStateFlow<List<FullTransaction>>(listOf())
    val transactionsFlow: StateFlow<List<FullTransaction>> = _transactionsFlow

    fun allTransactionsFlow(incoming: Boolean?): Flow<List<FullTransaction>> = _transactionsFlow.map { txList ->
        val incoming = incoming ?: return@map txList

        txList.filter { fullTransaction ->
            hasSolTransfer(fullTransaction, incoming) || fullTransaction.tokenTransfers.any { it.tokenTransfer.incoming == incoming }
        }
    }.filter { it.isNotEmpty() }

    fun solTransactionsFlow(incoming: Boolean?): Flow<List<FullTransaction>> = _transactionsFlow.map { txList ->
        txList.filter { hasSolTransfer(it, incoming) }
    }.filter { it.isNotEmpty() }

    fun splTransactionsFlow(mintAddress: String, incoming: Boolean?): Flow<List<FullTransaction>> = _transactionsFlow.map { txList ->
        txList.filter { fullTransaction ->
            hasSplTransfer(mintAddress, fullTransaction.tokenTransfers, incoming)
        }
    }.filter { it.isNotEmpty() }


    suspend fun getAllTransaction(incoming: Boolean?, fromHash: String?, limit: Int?): List<FullTransaction> =
        storage.getTransactions(incoming, fromHash, limit)

    suspend fun getSolTransaction(incoming: Boolean?, fromHash: String?, limit: Int?): List<FullTransaction> =
        storage.getSolTransactions(incoming, fromHash, limit)

    suspend fun getSplTransaction(mintAddress: String, incoming: Boolean?, fromHash: String?, limit: Int?): List<FullTransaction> =
        storage.getSplTransactions(mintAddress, incoming, fromHash, limit)

    suspend fun handle(syncedTransactions: List<FullTransaction>, syncedTokenAccounts: List<TokenAccount>) {
        val existingMintAddresses = mutableListOf<String>()

        if (syncedTransactions.isNotEmpty()) {
            val existingTransactionsMap = storage.getFullTransactions(syncedTransactions.map { it.transaction.hash }).groupBy { it.transaction.hash }
            val transactions = syncedTransactions.map { syncedTx ->
                val existingTx = existingTransactionsMap[syncedTx.transaction.hash]?.firstOrNull()

                if (existingTx == null) syncedTx
                else {
                    val syncedTxHeader = syncedTx.transaction
                    val existingTxHeader = existingTx.transaction

                    FullTransaction(
                        // Merge by COPYING the stored record: columns not named here (blockHash,
                        // lastValidBlockHeight, base64Encoded, retryCount, and any future ones)
                        // keep their stored values automatically, so a column can't be silently
                        // reset to its default by an incomplete constructor call.
                        transaction = existingTxHeader.copy(
                            // Keep the stored timestamp when the confirmed record reports none
                            // (blockTime can be null on a just-confirmed tx) — the pending row's
                            // send-time value beats overwriting it with 0, which would jump the
                            // row to 1970.
                            timestamp = if (syncedTxHeader.timestamp != 0L) syncedTxHeader.timestamp else existingTxHeader.timestamp,
                            fee = syncedTxHeader.fee,
                            from = syncedTxHeader.from ?: existingTxHeader.from,
                            to = syncedTxHeader.to ?: existingTxHeader.to,
                            amount = syncedTxHeader.amount ?: existingTxHeader.amount,
                            error = syncedTxHeader.error,
                            pending = syncedTxHeader.pending,
                            // Freshly derived tag wins (the stored one may predate the program
                            // joining KnownPrograms); fall back to the stored value when the
                            // sync derived none.
                            programIds = syncedTxHeader.programIds ?: existingTxHeader.programIds,
                            // Confirmed parse decides token-account rent; keep a pending/stored flag
                            // only when the sync couldn't (null).
                            createdTokenAccount = syncedTxHeader.createdTokenAccount ?: existingTxHeader.createdTokenAccount,
                            // Same rule as programIds: the confirmed parse wins, the stored pair
                            // (from the raw send-time parse) fills in when it derived none.
                            swapSrcMint = syncedTxHeader.swapSrcMint ?: existingTxHeader.swapSrcMint,
                            swapDstMint = syncedTxHeader.swapDstMint ?: existingTxHeader.swapDstMint,
                        ),
                        tokenTransfers = syncedTx.tokenTransfers.ifEmpty {
                            for (tokenTransfer in existingTx.tokenTransfers) {
                                existingMintAddresses.add(tokenTransfer.mintAccount.address)
                            }

                            existingTx.tokenTransfers
                        }
                    )
                }
            }

            storage.addTransactions(transactions)
            _transactionsFlow.tryEmit(transactions)
        }

        if (syncedTokenAccounts.isNotEmpty() || existingMintAddresses.isNotEmpty()) {
            tokenAccountManager.addAccount(syncedTokenAccounts.toSet().toList(), existingMintAddresses.toSet().toList())
        }
    }

    fun notifyTransactionsUpdate(transactions: List<FullTransaction>) {
        _transactionsFlow.tryEmit(transactions)
    }

    // Persists and emits a just-broadcast transaction (same as the sendSol/sendSpl tail), so an
    // externally-built raw send (e.g. a Jupiter swap) appears in history immediately as pending.
    fun registerPendingTransaction(fullTransaction: FullTransaction) {
        storage.addTransactions(listOf(fullTransaction))
        _transactionsFlow.tryEmit(listOf(fullTransaction))
    }

    private fun hasSolTransfer(fullTransaction: FullTransaction, incoming: Boolean?): Boolean {
        val amount = fullTransaction.transaction.amount ?: return false
        val incoming = incoming ?: return true

        return amount > BigDecimal.ZERO &&
                ((incoming && fullTransaction.transaction.to == addressString) || (!incoming && fullTransaction.transaction.from == addressString))
    }

    private fun hasSplTransfer(mintAddress: String, tokenTransfers: List<FullTokenTransfer>, incoming: Boolean?): Boolean =
        tokenTransfers.any { fullTokenTransfer ->
            if (fullTokenTransfer.mintAccount.address != mintAddress) return@any false
            val incoming = incoming ?: return@any true

            fullTokenTransfer.tokenTransfer.incoming == incoming
        }

    private suspend fun getLatestBlockhash(): Pair<String, Long> = withContext(Dispatchers.IO) {
        val rpcRequest = RpcRequest(method = "getLatestBlockhash", params = listOf(mapOf("commitment" to "finalized")))
        val requestBody = rpcRequestAdapter.toJson(rpcRequest).toRequestBody("application/json".toMediaType())
        val request = Request.Builder()
            .url(rpcEndpointUrl)
            .post(requestBody)
            .build()
        val response = httpClient.newCall(request).execute()
        response.use { resp ->
            val parsed = blockhashResponseAdapter.fromJson(resp.body.string())
            val value = parsed?.result?.value ?: throw Exception("Invalid getLatestBlockhash response")
            Pair(value.blockhash, value.lastValidBlockHeight)
        }
    }

    suspend fun sendSol(toAddress: Address, amount: Long, signer: ISigner): FullTransaction {
        SignatureVerifier.require(signer, address.publicKey.pubkey)

        val (blockhash, lastValidBlockHeight) = getLatestBlockhash()
        val (transactionHash, base64Encoded) = rpcAction.sendSOL(
            feePayer = address.publicKey,
            destination = toAddress.publicKey,
            amount = amount,
            instructions = priorityFeeInstructions(),
            recentBlockHash = blockhash,
            signer = signer
        )

        val fullTransaction = FullTransaction(
            Transaction(
                hash = transactionHash,
                timestamp = Instant.now().epochSecond,
                fee = SolanaKit.fee,
                from = addressString,
                to = toAddress.publicKey.toBase58(),
                amount = amount.toBigDecimal(),
                pending = true,
                blockHash = blockhash,
                lastValidBlockHeight = lastValidBlockHeight,
                base64Encoded = base64Encoded
            ),
            listOf()
        )

        storage.addTransactions(listOf(fullTransaction))
        _transactionsFlow.tryEmit(listOf(fullTransaction))

        return fullTransaction
    }

    private fun priorityFeeInstructions(): List<TransactionInstruction> {
        val computeUnitLimit = ComputeBudgetProgram.setComputeUnitLimit(units = 300_000)
        val computeUnitPrice = ComputeBudgetProgram.setComputeUnitPrice(microLamports = 500_000)
        return listOf(computeUnitLimit, computeUnitPrice)
    }

    suspend fun sendSpl(mintAddress: Address, toAddress: Address, amount: Long, signer: ISigner): FullTransaction {
        SignatureVerifier.require(signer, address.publicKey.pubkey)

        val mintAddressString = mintAddress.publicKey.toBase58()
        val fullTokenAccount = tokenAccountManager.getFullTokenAccountByMintAddress(mintAddressString)
            ?: throw Exception("TokenAccount not found for $mintAddressString")
        val tokenAccount = fullTokenAccount.tokenAccount
        val mintAccount = fullTokenAccount.mintAccount

        // A mint is Token-2022 when its account is owned by the Token-2022 program. The classic
        // com.solana send path only handles classic SPL Token; Token-2022 goes through sol4k.
        val isToken2022 = withContext(Dispatchers.IO) {
            org.sol4k.Connection(rpcEndpointUrl)
                .getAccountInfo(org.sol4k.PublicKey(mintAddressString))?.owner == TOKEN_2022_PROGRAM_ID
        }

        val transactionHash: String
        val base64Trx: String
        val blockhash: String
        val lastValidBlockHeight: Long

        if (isToken2022) {
            val result = token2022Sender.send(
                mint = org.sol4k.PublicKey(mintAddressString),
                walletAddress = org.sol4k.PublicKey(addressString),
                recipient = org.sol4k.PublicKey(toAddress.publicKey.toBase58()),
                amount = amount,
                decimals = tokenAccount.decimals,
                signer = signer,
            )
            transactionHash = result.transactionHash
            base64Trx = result.base64Encoded
            blockhash = result.blockhash
            lastValidBlockHeight = result.lastValidBlockHeight
        } else {
            val (classicBlockhash, classicLastValidBlockHeight) = getLatestBlockhash()

            val classicResult = rpcAction.sendSPLTokens(
                mintAddress = mintAddress.publicKey,
                fromPublicKey = PublicKey(tokenAccount.address),
                destinationAddress = toAddress.publicKey,
                amount = amount,
                allowUnfundedRecipient = true,
                feePayer = address.publicKey,
                instructions = priorityFeeInstructions(),
                recentBlockHash = classicBlockhash,
                signer = signer
            )

            transactionHash = classicResult.first
            base64Trx = classicResult.second
            blockhash = classicBlockhash
            lastValidBlockHeight = classicLastValidBlockHeight
        }

        val fullTransaction = FullTransaction(
            Transaction(
                hash = transactionHash,
                timestamp = Instant.now().epochSecond,
                fee = SolanaKit.fee,
                pending = true,
                blockHash = blockhash,
                lastValidBlockHeight = lastValidBlockHeight,
                base64Encoded = base64Trx
            ),
            listOf(
                FullTokenTransfer(
                    TokenTransfer(transactionHash, mintAddressString, false, amount.toBigDecimal()),
                    mintAccount
                )
            )
        )

        storage.addTransactions(listOf(fullTransaction))
        _transactionsFlow.tryEmit(listOf(fullTransaction))

        return fullTransaction
    }

    /**
     * Signs an externally built transaction as its fee payer, broadcasts it and stores it as
     * pending, so it appears in history at once instead of after the next sync finds it.
     */
    suspend fun sendRawTransaction(rawTransaction: ByteArray, signer: ISigner): FullTransaction {
        val parsed = RawTransactionParser.parse(rawTransaction)
        val transaction = RawTransaction.parse(rawTransaction)

        // The signature goes into slot 0, so the signer has to be the fee payer.
        val feePayer = transaction.signerKeys.firstOrNull()
            ?: throw IllegalArgumentException("The transaction has no required signers")
        SignatureVerifier.require(signer, feePayer)

        val connection = Connection(rawTransactionRpcUrl)

        // Refresh the recent blockhash just before signing. Externally-built transactions
        // (e.g. server-assembled Jupiter swaps) routinely outlive their embedded blockhash
        // (~60-90s) while the user reviews a confirmation screen — broadcasting then fails
        // with "Blockhash not found". Replacing it is only safe while nobody else has signed
        // (a co-signature covers the old bytes), so it is limited to single-signer
        // transactions. The response is reused below for `lastValidBlockHeight`, which then
        // describes the blockhash actually embedded in the broadcast transaction; on the
        // co-signed path it is fetched separately, as before — an UPPER BOUND for the older
        // embedded blockhash, so pending-expiry detection can lag but never fires early.
        var refreshedBlockhash: Blockhash? = null
        var messageBytes = transaction.messageBytes
        if (parsed.requiredSignatures <= 1) {
            refreshedBlockhash = withContext(Dispatchers.IO) { connection.getLatestBlockhashExtended(Commitment.FINALIZED) }
            messageBytes = transaction.message.withNewBlockhash(refreshedBlockhash.blockhash).serialize()
        }

        // The signer signs the message as it is broadcast, after the blockhash is settled.
        val signature = SignatureVerifier.signature(messageBytes, signer, feePayer)
        currentCoroutineContext().ensureActive()

        val signatures = transaction.paddedSignatures()
        signatures[0] = signature
        val signedTransaction = RawTransaction.serialize(signatures, messageBytes)
        val base64WithSignature = Base64.getEncoder().encodeToString(signedTransaction)

        // From the broadcast on the send is not cancellable: a transaction that went out is
        // always stored as pending.
        return withContext(NonCancellable + Dispatchers.IO) {
            val transactionHash = connection.sendTransaction(signedTransaction)

            // Reused from the pre-signing refresh when the message was rewritten; fetched only now,
            // post-broadcast, on the co-signed path — a transient RPC failure must not abort a send
            // whose embedded blockhash is still valid.
            val blockhashInfo = refreshedBlockhash ?: connection.getLatestBlockhashExtended(Commitment.FINALIZED)
            val swapMints = OneInchFusionProgram.swapMints(parsed.instructions)

            val fullTransaction = FullTransaction(
                transaction = Transaction(
                    hash = transactionHash,
                    timestamp = Instant.now().epochSecond,
                    fee = VersionedTransaction.from(base64WithSignature).calculateFee(SolanaKit.baseFeeLamports),
                    from = addressString,
                    to = null,
                    amount = null,
                    pending = true,
                    blockHash = refreshedBlockhash?.blockhash ?: parsed.recentBlockhash,
                    lastValidBlockHeight = blockhashInfo.lastValidBlockHeight,
                    base64Encoded = base64WithSignature,
                    // The program invoked by each compiled instruction (program ids are always
                    // static account keys), filtered to the recognized set — lets clients render
                    // e.g. a Jupiter interaction as a swap while it is still pending. Same
                    // instruction-based derivation as TransactionSyncer's.
                    programIds = KnownPrograms.recognized(parsed.invokedProgramIds),
                    createdTokenAccount = KnownPrograms.createsTokenAccount(parsed.invokedProgramIds),
                    // A Fusion order-create names the pair it will swap, so the pending row can
                    // already show the bought token (its transfer only lands in the resolver's fill).
                    swapSrcMint = swapMints?.srcMint,
                    swapDstMint = swapMints?.dstMint
                ),
                listOf()
            )

            registerPendingTransaction(fullTransaction)

            fullTransaction
        }
    }

    private data class RpcRequest(
        val jsonrpc: String = "2.0",
        val id: Int = 1,
        val method: String,
        val params: List<Any>
    )

    
    private data class BlockhashResponse(val result: BlockhashResult?)
    private data class BlockhashResult(val value: BlockhashValue?)
    private data class BlockhashValue(val blockhash: String, val lastValidBlockHeight: Long)

    companion object {
        private val moshi = Moshi.Builder().addLast(KotlinJsonAdapterFactory()).build()
        private val rpcRequestAdapter = moshi.adapter(RpcRequest::class.java)
        private val blockhashResponseAdapter = moshi.adapter(BlockhashResponse::class.java)
    }

}
