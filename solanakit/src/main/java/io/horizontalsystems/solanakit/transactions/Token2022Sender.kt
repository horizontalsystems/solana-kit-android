package io.horizontalsystems.solanakit.transactions

import io.horizontalsystems.solanakit.ISigner
import io.horizontalsystems.solanakit.SignatureVerifier
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import org.sol4k.Base58
import org.sol4k.Connection
import org.sol4k.Constants.TOKEN_2022_PROGRAM_ID
import org.sol4k.PublicKey
import org.sol4k.Transaction
import org.sol4k.api.Blockhash
import org.sol4k.api.Commitment
import org.sol4k.instruction.CreateAssociatedToken2022AccountInstruction
import org.sol4k.instruction.Instruction
import org.sol4k.instruction.SetComputeUnitLimitInstruction
import org.sol4k.instruction.SetComputeUnitPriceInstruction
import org.sol4k.instruction.Token2022TransferInstruction
import java.util.Base64

/**
 * Builds, signs and submits an SPL Token-2022 (Token Extensions) transfer via sol4k.
 *
 * The classic com.solana send path ([Extensions.sendSPLTokens]) is hardcoded to the classic SPL
 * Token program and cannot transfer Token-2022 mints: the associated token account is derived with
 * the wrong program id in the PDA seeds, and fee-bearing mints (e.g. Pump.fun tokens) reject the
 * plain `Transfer` instruction. This path derives the ATAs with `TOKEN_2022_PROGRAM_ID` and uses
 * `TransferChecked` (which Token-2022 requires, and which carries the mint + decimals).
 *
 * The requests are blocking (sol4k uses HttpURLConnection) and run on the IO dispatcher. The
 * signer is asked between them, on the caller's dispatcher, for a signature of the message; it
 * is verified against the message and the wallet's key before the transaction is sent.
 */
class Token2022Sender(private val rpcUrl: String) {

    data class Result(
        val transactionHash: String,
        val base64Encoded: String,
        val blockhash: String,
        val lastValidBlockHeight: Long,
    )

    suspend fun send(
        mint: PublicKey,
        walletAddress: PublicKey,
        recipient: PublicKey,
        amount: Long,
        decimals: Int,
        signer: ISigner,
    ): Result {
        val connection = Connection(rpcUrl)
        val (transaction, blockhashInfo) = withContext(Dispatchers.IO) {
            build(connection, mint, walletAddress, recipient, amount, decimals)
        }

        val signature = SignatureVerifier.signature(messageOf(transaction), signer, walletAddress.bytes())
        currentCoroutineContext().ensureActive()
        transaction.addSignature(Base58.encode(signature))

        val serialized = transaction.serialize()
        val transactionHash = withContext(Dispatchers.IO) { connection.sendTransaction(serialized) }

        return Result(
            transactionHash,
            Base64.getEncoder().encodeToString(serialized),
            blockhashInfo.blockhash,
            blockhashInfo.lastValidBlockHeight
        )
    }

    private fun build(
        connection: Connection,
        mint: PublicKey,
        walletAddress: PublicKey,
        recipient: PublicKey,
        amount: Long,
        decimals: Int,
    ): Pair<Transaction, Blockhash> {

        // ATA derivation MUST use the Token-2022 program id in the seeds.
        val source = PublicKey.findProgramDerivedAddress(walletAddress, mint, TOKEN_2022_PROGRAM_ID).publicKey
        val destination = PublicKey.findProgramDerivedAddress(recipient, mint, TOKEN_2022_PROGRAM_ID).publicKey

        val instructions = mutableListOf<Instruction>(
            SetComputeUnitLimitInstruction(COMPUTE_UNIT_LIMIT),
            SetComputeUnitPriceInstruction(COMPUTE_UNIT_PRICE),
        )

        // Create the recipient's associated token account if it does not exist yet.
        if (connection.getAccountInfo(destination) == null) {
            instructions.add(
                CreateAssociatedToken2022AccountInstruction(
                    payer = walletAddress,
                    associatedToken = destination,
                    owner = recipient,
                    mint = mint,
                )
            )
        }

        instructions.add(
            Token2022TransferInstruction(
                from = source,
                to = destination,
                mint = mint,
                owner = walletAddress,
                amount = amount,
                decimals = decimals,
            )
        )

        val blockhashInfo = connection.getLatestBlockhashExtended(Commitment.FINALIZED)
        return Pair(Transaction(blockhashInfo.blockhash, instructions, walletAddress), blockhashInfo)
    }

    companion object {
        // sol4k keeps the message private and signs it only with a key it holds. A transaction
        // with no signatures serializes as a zero signature count, one byte, then the message.
        internal fun messageOf(unsigned: Transaction): ByteArray =
            unsigned.serialize().let { it.copyOfRange(1, it.size) }

        // Mirror TransactionManager.priorityFeeInstructions().
        private const val COMPUTE_UNIT_LIMIT = 300_000L
        private const val COMPUTE_UNIT_PRICE = 500_000L
    }
}
