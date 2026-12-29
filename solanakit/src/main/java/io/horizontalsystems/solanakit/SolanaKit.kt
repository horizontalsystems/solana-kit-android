package io.horizontalsystems.solanakit

import android.app.Application
import android.content.Context
import android.util.Log
import com.metaplex.lib.programs.token_metadata.accounts.MetadataAccountJsonAdapterFactory
import com.metaplex.lib.programs.token_metadata.accounts.MetadataAccountRule
import com.solana.actions.Action
import com.solana.api.Api
import com.solana.networking.NetworkingRouterConfig
import com.solana.networking.OkHttpNetworkingRouter
import io.horizontalsystems.solanakit.core.BalanceManager
import io.horizontalsystems.solanakit.core.ISyncListener
import io.horizontalsystems.solanakit.core.SolanaDatabaseManager
import io.horizontalsystems.solanakit.core.SyncManager
import io.horizontalsystems.solanakit.core.TokenAccountManager
import io.horizontalsystems.solanakit.core.TokenProvider
import io.horizontalsystems.solanakit.database.main.MainStorage
import io.horizontalsystems.solanakit.database.transaction.TransactionStorage
import io.horizontalsystems.solanakit.models.Address
import io.horizontalsystems.solanakit.models.BufferInfoJsonAdapterFactory
import io.horizontalsystems.solanakit.models.FullTokenAccount
import io.horizontalsystems.solanakit.models.FullTransaction
import io.horizontalsystems.solanakit.models.TokenInfo
import io.horizontalsystems.solanakit.models.RpcSource
import io.horizontalsystems.solanakit.models.SignedTransaction
import io.horizontalsystems.solanakit.network.ConnectionManager
import io.horizontalsystems.solanakit.noderpc.ApiSyncer
import io.horizontalsystems.solanakit.noderpc.NftClient
import io.horizontalsystems.solanakit.transactions.JupiterApiService
import io.horizontalsystems.solanakit.transactions.PendingTransactionSyncer
import io.horizontalsystems.solanakit.transactions.TransactionManager
import io.horizontalsystems.solanakit.transactions.TransactionSyncer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import okhttp3.logging.HttpLoggingInterceptor
import org.sol4k.TransactionMessage
import org.sol4k.VersionedTransaction
import java.math.BigDecimal
import java.util.Base64
import java.util.Objects

class SolanaKit(
    private val apiSyncer: ApiSyncer,
    private val balanceManager: BalanceManager,
    private val tokenAccountManager: TokenAccountManager,
    private val transactionManager: TransactionManager,
    private val syncManager: SyncManager,
    rpcSource: RpcSource,
    private val address: Address,
) : ISyncListener {

    private var scope: CoroutineScope? = null

    private val _balanceSyncStateFlow = MutableStateFlow(syncState)
    private val _tokenBalanceSyncStateFlow = MutableStateFlow(tokenBalanceSyncState)
    private val _transactionsSyncStateFlow = MutableStateFlow(transactionsSyncState)

    private val _lastBlockHeightFlow = MutableStateFlow(lastBlockHeight)
    private val _balanceFlow = MutableStateFlow(balance)

    val isMainnet: Boolean = rpcSource.endpoint.network.name == "mainnet-beta"
    val receiveAddress = address.publicKey.toBase58()

    val lastBlockHeight: Long?
        get() = apiSyncer.lastBlockHeight
    val lastBlockHeightFlow: StateFlow<Long?> = _lastBlockHeightFlow

    // Balance API
    val syncState: SyncState
        get() = syncManager.balanceSyncState
    val balanceSyncStateFlow: StateFlow<SyncState> = _balanceSyncStateFlow
    val balance: Long?
        get() = balanceManager.balance
    val balanceFlow: StateFlow<Long?> = _balanceFlow

    // Token accounts API
    val tokenBalanceSyncState: SyncState
        get() = syncManager.tokenBalanceSyncState
    val tokenBalanceSyncStateFlow: StateFlow<SyncState> = _tokenBalanceSyncStateFlow
    val fungibleTokenAccountsFlow: Flow<List<FullTokenAccount>> = tokenAccountManager.newTokenAccountsFlow.map { tokenAccounts ->
        tokenAccounts.filter { !it.mintAccount.isNft }
    }
    val nonFungibleTokenAccountsFlow: Flow<List<FullTokenAccount>> = tokenAccountManager.tokenAccountsFlow.map { tokenAccounts ->
        tokenAccounts.filter { it.mintAccount.isNft }
    }

    fun tokenAccount(mintAddress: String): FullTokenAccount? =
        tokenAccountManager.fullTokenAccount(mintAddress)

    fun tokenAccountFlow(mintAddress: String): Flow<FullTokenAccount> = tokenAccountManager.tokenBalanceFlow(mintAddress)

    // Transactions API
    val transactionsSyncState: SyncState
        get() = syncManager.transactionsSyncState
    val transactionsSyncStateFlow: StateFlow<SyncState> = _transactionsSyncStateFlow

    fun allTransactionsFlow(incoming: Boolean?): Flow<List<FullTransaction>> = transactionManager.allTransactionsFlow(incoming)
    fun solTransactionsFlow(incoming: Boolean?): Flow<List<FullTransaction>> = transactionManager.solTransactionsFlow(incoming)
    fun splTransactionsFlow(mintAddress: String, incoming: Boolean?): Flow<List<FullTransaction>> = transactionManager.splTransactionsFlow(mintAddress, incoming)

    fun start() {
        scope = CoroutineScope(Dispatchers.IO)
        scope?.launch {
            syncManager.start(this)
        }
    }

    fun stop() {
        syncManager.stop()
        scope?.cancel()
    }

    fun pause() {
        syncManager.pause()
    }

    fun resume() {
        syncManager.resume()
    }

    fun refresh() {
        if (scope?.isActive != true) return

        scope?.launch {
            syncManager.refresh(this)
        }
    }

    fun debugInfo(): String {
        val lines = mutableListOf<String>()
        lines.add("ADDRESS: $address")
        return lines.joinToString { "\n" }
    }

    fun statusInfo(): Map<String, Any> {
        val statusInfo = LinkedHashMap<String, Any>()

        statusInfo["Last Block Height"] = lastBlockHeight ?: 0L
        statusInfo["Sync State"] = syncState

        return statusInfo
    }

    fun addTokenAccount(mintAddress: String, decimals: Int) {
        // Deriving the associated token address needs an RPC round-trip (the mint's owning
        // token program decides the PDA seeds), so run it off the caller's thread. Falls back
        // to a one-off scope so an add before start() isn't lost.
        val launchScope = scope?.takeIf { it.isActive } ?: CoroutineScope(Dispatchers.IO)
        launchScope.launch {
            tokenAccountManager.addTokenAccount(receiveAddress, mintAddress, decimals)

            refresh()
        }
    }

    override fun onUpdateLastBlockHeight(lastBlockHeight: Long) {
        _lastBlockHeightFlow.tryEmit(lastBlockHeight)
    }

    override fun onUpdateBalanceSyncState(syncState: SyncState) {
        _balanceSyncStateFlow.tryEmit(syncState)
    }

    override fun onUpdateBalance(balance: Long) {
        _balanceFlow.tryEmit(balance)
    }

    override fun onUpdateTokenSyncState(syncState: SyncState) {
        _tokenBalanceSyncStateFlow.tryEmit(syncState)
    }

    override fun onUpdateTransactionSyncState(syncState: SyncState) {
        _transactionsSyncStateFlow.tryEmit(syncState)
    }

    suspend fun getAllTransactions(incoming: Boolean? = null, fromHash: String? = null, limit: Int? = null): List<FullTransaction> =
        transactionManager.getAllTransaction(incoming, fromHash, limit)

    suspend fun getSolTransactions(incoming: Boolean? = null, fromHash: String? = null, limit: Int? = null): List<FullTransaction> =
        transactionManager.getSolTransaction(incoming, fromHash, limit)

    suspend fun getSplTransactions(
        mintAddress: String,
        incoming: Boolean? = null,
        fromHash: String? = null,
        limit: Int? = null
    ): List<FullTransaction> =
        transactionManager.getSplTransaction(mintAddress, incoming, fromHash, limit)

    /**
     * Builds, signs, broadcasts and stores a pending SOL transfer.
     *
     * @param signer the signer of the kit's address; it only receives the serialized message.
     * @throws SignError if the signer is of another account or its signature does not verify;
     * nothing is broadcast or stored then.
     */
    suspend fun sendSol(toAddress: Address, amount: Long, signer: ISigner): FullTransaction =
        transactionManager.sendSol(toAddress, amount, signer)

    /**
     * Builds, signs, broadcasts and stores a pending SPL or Token-2022 transfer.
     *
     * @param signer the signer of the kit's address; it only receives the serialized message.
     * @throws SignError if the signer is of another account or its signature does not verify;
     * nothing is broadcast or stored then.
     */
    suspend fun sendSpl(mintAddress: Address, toAddress: Address, amount: Long, signer: ISigner): FullTransaction =
        transactionManager.sendSpl(mintAddress, toAddress, amount, signer)

    fun fungibleTokenAccounts(): List<FullTokenAccount> =
        tokenAccountManager.tokenAccounts().filter { !it.mintAccount.isNft }

    fun nonFungibleTokenAccounts(): List<FullTokenAccount> =
        tokenAccountManager.tokenAccounts().filter { it.mintAccount.isNft }

    fun estimateFee(hexEncoded: ByteArray): BigDecimal {
        val base64Encoded = Base64.getEncoder().encodeToString(hexEncoded)
        val versionedTx = VersionedTransaction.from(base64Encoded)
        return versionedTx.calculateFee(baseFeeLamports)
    }

    /**
     * Signs an externally built transaction as its fee payer, broadcasts it and stores it as
     * pending. The recent blockhash is refreshed first when the signer is the only signer, and
     * the signer signs the message as it is broadcast.
     *
     * @param signer the signer of the fee payer (the first account key of the transaction).
     * @throws SignError if the signer is not the fee payer or its signature does not verify;
     * nothing is broadcast or stored then.
     */
    suspend fun sendRawTransaction(hexEncoded: ByteArray, signer: ISigner): FullTransaction =
        transactionManager.sendRawTransaction(hexEncoded, signer)

    sealed class SyncState {
        class Synced : SyncState()
        class NotSynced(val error: Throwable) : SyncState()
        class Syncing(val progress: Double? = null) : SyncState()

        override fun toString(): String = when (this) {
            is Syncing -> "Syncing ${progress?.let { "${it * 100}" } ?: ""}"
            is NotSynced -> "NotSynced ${error.javaClass.simpleName} - message: ${error.message}"
            else -> this.javaClass.simpleName
        }

        override fun equals(other: Any?): Boolean {
            if (other !is SyncState)
                return false

            if (other.javaClass != this.javaClass)
                return false

            if (other is Syncing && this is Syncing) {
                return other.progress == this.progress
            }

            return true
        }

        override fun hashCode(): Int {
            if (this is Syncing) {
                return Objects.hashCode(this.progress)
            }
            return Objects.hashCode(this.javaClass.name)
        }
    }

    open class SyncError : Exception() {
        class NotStarted : SyncError()
        class NoNetworkConnection : SyncError()
    }

    /** Thrown when a signer does not fit the request or returns an unusable signature. */
    sealed class SignError(message: String) : Exception(message) {
        /** [ISigner.publicKey] is not a 32-byte Ed25519 public key. */
        class InvalidPublicKey : SignError("The signer's public key is not 32 bytes")

        /**
         * The signer's key is not the account that has to sign: the kit's own address for
         * [sendSol] and [sendSpl], the fee payer of the transaction for [sendRawTransaction].
         * Both values are Base58 addresses.
         */
        class SignerMismatch(val expected: String, val actual: String) :
            SignError("The signer is of $actual, the signature of $expected is needed")

        /** The signer returned something other than 64 bytes. */
        class InvalidSignatureLength : SignError("The signature is not 64 bytes")

        /** The signature is not a valid Ed25519 signature of the requested bytes for the expected key. */
        class InvalidSignature : SignError("The signature does not verify for the signer's key")
    }

    companion object {

        val baseFeeLamports = 5000
        val fee = BigDecimal(0.000155)

        // Solana network will not store a SOL account with less than ~0.001 SOL.
        // Which means you can't have a SOL account with 0 SOL stored on the network.
        val accountRentAmount = BigDecimal(0.001)


        fun getInstance(
            application: Application,
            addressString: String,
            rpcSource: RpcSource,
            walletId: String,
            debug: Boolean = false
        ): SolanaKit {
            val httpClient = httpClient(debug, listOfNotNull(rpcSource.createInterceptor()))
            val config = NetworkingRouterConfig(
                listOf(MetadataAccountRule()),
                listOf(MetadataAccountJsonAdapterFactory(), BufferInfoJsonAdapterFactory())
            )

            val router = OkHttpNetworkingRouter(rpcSource.endpoint, httpClient, config)
            val connectionManager = ConnectionManager(application)

            val mainDatabase = SolanaDatabaseManager.getMainDatabase(application, walletId)
            val mainStorage = MainStorage(mainDatabase)

            val rpcApiClient = Api(router)
            val nftClient = NftClient(rpcApiClient)
            val rpcAction = Action(rpcApiClient, listOf())
            val apiSyncer = ApiSyncer(rpcApiClient, rpcSource.syncInterval, connectionManager, mainStorage)
            val address = Address(addressString)

            val balanceManager = BalanceManager(address.publicKey, rpcApiClient, mainStorage)

            val transactionDatabase = SolanaDatabaseManager.getTransactionDatabase(application, walletId)
            val transactionStorage = TransactionStorage(transactionDatabase, addressString)
            val tokenAccountManager = TokenAccountManager(addressString, rpcApiClient, rpcSource.url.toString(), transactionStorage, mainStorage)
            val transactionManager = TransactionManager(address, transactionStorage, rpcAction, tokenAccountManager, rpcSource.url.toString(), httpClient)
            val pendingTransactionSyncer = PendingTransactionSyncer(rpcApiClient, transactionStorage, transactionManager)
            val transactionSyncer = TransactionSyncer(
                address.publicKey,
                rpcApiClient,
                httpClient,
                nftClient,
                transactionStorage,
                transactionManager,
                pendingTransactionSyncer
            )

            val syncManager = SyncManager(apiSyncer, balanceManager, tokenAccountManager, transactionSyncer, transactionManager)


            val kit = SolanaKit(apiSyncer, balanceManager, tokenAccountManager, transactionManager, syncManager, rpcSource, address)
            syncManager.listener = kit

            return kit
        }

        /**
         * Signs a raw serialized transaction through an external signer without changing its
         * message: the signature goes into the slot of the signer's key among the required
         * signers, other signatures and the recent blockhash are left untouched. The signer
         * receives the serialized message; its signature is verified against these bytes and
         * its key before the transaction is returned.
         *
         * @throws SignRawTransactionError.SignerNotRequired if the signer's key is not a
         * required signer (the signer is not asked then).
         * @throws SignError if the public key or the returned signature is not valid.
         */
        suspend fun signTransaction(rawTransaction: ByteArray, signer: ISigner): SignedTransaction {
            val signing = RawTransactionSigning(rawTransaction, SignatureVerifier.publicKey(signer))
            return signing.signed(signer.sign(signing.messageBytes))
        }

        /**
         * Signs arbitrary bytes (an off-chain message, e.g. WalletConnect `solana_signMessage`)
         * through an external signer and verifies the result against the signer's key.
         *
         * Refuses bytes that are a serialized transaction message (see [isTransactionMessage])
         * before the signer is asked: a signature over them is a valid transaction signature.
         *
         * @return the raw 64-byte Ed25519 signature.
         * @throws TransactionMessageSignRefusedException if [message] is a transaction message.
         * @throws SignError if the public key or the returned signature is not valid.
         */
        suspend fun signMessage(message: ByteArray, signer: ISigner): ByteArray {
            val publicKey = SignatureVerifier.publicKey(signer)
            if (isTransactionMessage(message)) throw TransactionMessageSignRefusedException()
            return SignatureVerifier.signature(message, signer, publicKey)
        }

        /**
         * True when [message] is a serialized Solana transaction message (legacy or versioned):
         * it survives an exact deserialize and serialize round trip through the codec used for
         * signing. Genuine off-chain messages do not.
         */
        fun isTransactionMessage(message: ByteArray): Boolean {
            if (message.isEmpty()) return false
            return try {
                TransactionMessage.deserialize(message).serialize().contentEquals(message)
            } catch (e: Exception) {
                false
            }
        }

        fun clear(context: Context, walletId: String) {
            SolanaDatabaseManager.clear(context, walletId)
        }

        private fun httpClient(debug: Boolean, extraInterceptors: List<okhttp3.Interceptor> = emptyList()): OkHttpClient {
            val client = OkHttpClient.Builder()

            extraInterceptors.forEach { client.addInterceptor(it) }

            if (debug) {
                val loggingInterceptor = HttpLoggingInterceptor { message ->
                    Log.e("solana-kit", message)
                }.setLevel(HttpLoggingInterceptor.Level.BODY)

                client.addInterceptor(loggingInterceptor)
            }

            return client.build()
        }

    }

}
