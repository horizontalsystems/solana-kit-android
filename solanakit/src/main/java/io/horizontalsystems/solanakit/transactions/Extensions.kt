package io.horizontalsystems.solanakit.transactions

import com.solana.actions.Action
import com.solana.actions.findSPLTokenDestinationAddress
import com.solana.api.Api
import com.solana.api.getBalance
import com.solana.api.getBlockHeight
import com.solana.api.getConfirmedTransaction
import com.solana.api.getMultipleAccounts
import com.solana.core.Account
import com.solana.core.PublicKey
import com.solana.core.Transaction
import com.solana.core.TransactionInstruction
import com.solana.models.ConfirmedTransaction
import com.solana.models.RpcSendTransactionConfig
import com.solana.models.buffer.BufferInfo
import com.solana.programs.AssociatedTokenProgram
import com.solana.programs.SystemProgram
import com.solana.programs.TokenProgram
import com.solana.vendor.ResultError
import io.horizontalsystems.solanakit.ISigner
import io.horizontalsystems.solanakit.SignatureVerifier
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.suspendCancellableCoroutine
import java.util.Base64
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * Bridges a SolanaKT callback-style API call (`(Result<T>) -> Unit`) to a suspending call.
 */
private suspend fun <T> awaitResult(block: ((Result<T>) -> Unit) -> Unit): T =
    suspendCancellableCoroutine { continuation ->
        block { result ->
            if (!continuation.isActive) return@block
            result
                .onSuccess { continuation.resume(it) }
                .onFailure { continuation.resumeWithException(it) }
        }
    }

suspend fun Api.getBalance(account: PublicKey): Long =
    awaitResult { getBalance(account, it) }

suspend fun Api.getBlockHeight(): Long =
    awaitResult { getBlockHeight(it) }

suspend fun Api.getConfirmedTransaction(signature: String): ConfirmedTransaction =
    awaitResult { getConfirmedTransaction(signature, it) }

suspend fun <T> Api.getMultipleAccounts(
    accounts: List<PublicKey>,
    decodeTo: Class<T>
): List<BufferInfo<T>?> =
    awaitResult { getMultipleAccounts(accounts, decodeTo, it) }

suspend fun Action.sendSOL(
    account: Account,
    destination: PublicKey,
    amount: Long,
    instructions: List<TransactionInstruction>,
    recentBlockHash: String
): Pair<String, String> =
    sendSOL(account.publicKey, destination, amount, instructions, recentBlockHash, AccountSigner(account))

internal suspend fun Action.sendSOL(
    feePayer: PublicKey,
    destination: PublicKey,
    amount: Long,
    instructions: List<TransactionInstruction>,
    recentBlockHash: String,
    signer: ISigner
): Pair<String, String> {
    val transferInstruction = SystemProgram.transfer(feePayer, destination, amount)
    val transaction = Transaction()

    if (instructions.isNotEmpty()) {
        transaction.add(*instructions.toTypedArray())
    }

    transaction.add(transferInstruction)

    val base64Trx = signed(transaction, feePayer, recentBlockHash, signer)
    return Pair(broadcast(base64Trx), base64Trx)
}

suspend fun Action.sendSPLTokens(
    mintAddress: PublicKey,
    fromPublicKey: PublicKey,
    destinationAddress: PublicKey,
    amount: Long,
    allowUnfundedRecipient: Boolean = false,
    account: Account,
    instructions: List<TransactionInstruction>,
    recentBlockHash: String
): Pair<String, String> = sendSPLTokens(
    mintAddress = mintAddress,
    fromPublicKey = fromPublicKey,
    destinationAddress = destinationAddress,
    amount = amount,
    allowUnfundedRecipient = allowUnfundedRecipient,
    feePayer = account.publicKey,
    instructions = instructions,
    recentBlockHash = recentBlockHash,
    signer = AccountSigner(account)
)

internal suspend fun Action.sendSPLTokens(
    mintAddress: PublicKey,
    fromPublicKey: PublicKey,
    destinationAddress: PublicKey,
    amount: Long,
    allowUnfundedRecipient: Boolean = false,
    feePayer: PublicKey,
    instructions: List<TransactionInstruction>,
    recentBlockHash: String,
    signer: ISigner
): Pair<String, String> {
    val (toPublicKey, unregisteredAssociatedToken) = suspendCancellableCoroutine { continuation ->
        findSPLTokenDestinationAddress(mintAddress, destinationAddress, allowUnfundedRecipient) { result ->
            // The lookup can report a failure and then a result; only the first one counts.
            if (!continuation.isActive) return@findSPLTokenDestinationAddress
            result
                .onSuccess { continuation.resume(it) }
                .onFailure { continuation.resumeWithException(it) }
        }
    }

    if (fromPublicKey.toBase58() == toPublicKey.toBase58()) {
        throw ResultError("Same send and destination address.")
    }

    val transaction = Transaction()

    if (instructions.isNotEmpty()) {
        transaction.add(*instructions.toTypedArray())
    }

    // create associated token address
    if (unregisteredAssociatedToken) {
        val createATokenInstruction = AssociatedTokenProgram.createAssociatedTokenAccountInstruction(
            mint = mintAddress,
            associatedAccount = toPublicKey,
            owner = destinationAddress,
            payer = feePayer
        )
        transaction.add(createATokenInstruction)
    }

    // send instruction
    transaction.add(TokenProgram.transfer(fromPublicKey, toPublicKey, amount, feePayer))

    val base64Trx = signed(transaction, feePayer, recentBlockHash, signer)
    val transactionHash = try {
        broadcast(base64Trx)
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        // A failed broadcast of a token send has always been reported wrapped.
        throw ResultError(e)
    }

    return Pair(transactionHash, base64Trx)
}

/**
 * Signs [transaction] as [feePayer], its only signer, and returns it serialized in Base64.
 *
 * The signature is verified against the message and [feePayer] here, so a wrong signature or an
 * exception of the signer leaves nothing to broadcast.
 */
private suspend fun signed(
    transaction: Transaction,
    feePayer: PublicKey,
    recentBlockHash: String,
    signer: ISigner
): String {
    transaction.setRecentBlockHash(recentBlockHash)
    transaction.feePayer = feePayer

    val signature = SignatureVerifier.signature(transaction.serializeMessage(), signer, feePayer.pubkey)
    currentCoroutineContext().ensureActive()
    transaction.addSignature(feePayer, signature)

    return Base64.getEncoder().encodeToString(transaction.serialize())
}

/** Broadcasts a signed transaction and returns the transaction hash the node answers with. */
private suspend fun Action.broadcast(base64Trx: String): String =
    awaitResult { callback ->
        api.router.request("sendTransaction", listOf(base64Trx, RpcSendTransactionConfig()), String::class.java, callback)
    }

/** Lets an account of the SolanaKT library sign through the same path as an [ISigner]. */
private class AccountSigner(private val account: Account) : ISigner {
    override val publicKey: ByteArray
        get() = account.publicKey.pubkey

    override suspend fun sign(message: ByteArray): ByteArray = account.sign(message)
}
