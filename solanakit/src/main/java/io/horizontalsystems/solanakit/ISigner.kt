package io.horizontalsystems.solanakit

import com.solana.vendor.TweetNaclFast
import io.horizontalsystems.solanakit.models.SignedTransaction
import org.sol4k.Base58
import org.sol4k.Binary
import org.sol4k.TransactionMessage
import java.io.ByteArrayOutputStream
import java.math.BigInteger

/**
 * Signs on behalf of one Solana account without exposing its secret to the kit.
 *
 * The kit builds and serializes everything itself and hands the signer only the final bytes.
 * It does not trust the result: before anything is broadcast, stored or returned, the signature
 * is verified with Ed25519 against the bytes the kit asked to sign and the account key the
 * transaction expects, and a [SolanaKit.SignError] is thrown when it does not match.
 * An exception thrown by the signer (including `CancellationException`) is rethrown unchanged,
 * and in that case nothing is broadcast and nothing is stored.
 */
interface ISigner {
    /** The raw 32-byte Ed25519 public key of the account. Its Base58 form is the Solana address. */
    val publicKey: ByteArray

    /**
     * Signs [message] with pure Ed25519 (RFC 8032, no prehash).
     *
     * @param message the exact bytes to sign, of any length. For a transaction this is the
     * serialized message: the wire transaction without its signatures section (for a versioned
     * transaction it starts with the version byte, `0x80` for v0). It is NOT a hash and must not
     * be hashed by the signer. For [SolanaKit.signMessage] it is the caller's bytes as given.
     * @return the raw 64-byte Ed25519 signature (`R || S`).
     */
    suspend fun sign(message: ByteArray): ByteArray
}

/** Errors thrown by [Signer.signTransaction] and [SolanaKit.signTransaction]. See also [SolanaKit.SignError]. */
sealed class SignRawTransactionError(message: String) : Exception(message) {
    /** The signer's address is not among the transaction's required signers. */
    class SignerNotRequired(val address: String) :
        SignRawTransactionError("$address is not a required signer of the transaction")
}

internal object SignatureVerifier {
    private const val PUBLIC_KEY_SIZE = 32
    private const val SIGNATURE_SIZE = 64

    // L, the order of the ed25519 group: 2^252 + 27742317777372353535851937790883648493
    private val GROUP_ORDER = BigInteger("1000000000000000000000000000000014def9dea2f79cd65812631a5cf5d3ed", 16)

    fun publicKey(publicKey: ByteArray): ByteArray {
        if (publicKey.size != PUBLIC_KEY_SIZE) throw SolanaKit.SignError.InvalidPublicKey()

        return publicKey.copyOf()
    }

    fun publicKey(signer: ISigner): ByteArray = publicKey(signer.publicKey)

    fun require(signer: ISigner, expected: ByteArray) {
        val actual = publicKey(signer)

        if (!actual.contentEquals(expected)) {
            throw SolanaKit.SignError.SignerMismatch(expected = Base58.encode(expected), actual = Base58.encode(actual))
        }
    }

    fun verified(signature: ByteArray, message: ByteArray, publicKey: ByteArray): ByteArray {
        val signature = signature.copyOf()

        if (signature.size != SIGNATURE_SIZE) throw SolanaKit.SignError.InvalidSignatureLength()

        // The verifier alone is not as strict as a node. It takes S modulo the group order, so it
        // would accept S + L as well; and for a public key or an R of small order it accepts
        // signatures that nobody needed a private key for.
        val valid = publicKey.size == PUBLIC_KEY_SIZE && isCanonical(signature) &&
                !Ed25519Point.isSmallOrder(publicKey) &&
                !Ed25519Point.isSmallOrder(signature.copyOfRange(0, PUBLIC_KEY_SIZE)) &&
                TweetNaclFast.Signature(publicKey, ByteArray(0)).detached_verify(message, signature)
        if (!valid) throw SolanaKit.SignError.InvalidSignature()

        return signature
    }

    // S, the second half of the signature as a little-endian number, is below the group order
    private fun isCanonical(signature: ByteArray): Boolean {
        val s = BigInteger(1, signature.copyOfRange(32, SIGNATURE_SIZE).reversedArray())

        return s < GROUP_ORDER
    }

    // The signer gets a copy: the signature is checked against the bytes the kit goes on to
    // use, so a signer that writes into its argument cannot change what is broadcast.
    suspend fun signature(message: ByteArray, signer: ISigner, publicKey: ByteArray): ByteArray =
        verified(signer.sign(message.copyOf()), message, publicKey)
}

/**
 * Just enough of the ed25519 curve to tell whether 32 bytes are a point of small order: one of
 * the eight points that give the identity when multiplied by 8. Bytes that are no canonical
 * encoding of a point count as such, since a node refuses them as well.
 */
internal object Ed25519Point {
    private val P = BigInteger.TWO.pow(255) - BigInteger.valueOf(19)
    private val D = (-BigInteger.valueOf(121665) * BigInteger.valueOf(121666).modInverse(P)).mod(P)
    private val SQRT_MINUS_ONE = BigInteger.TWO.modPow((P - BigInteger.ONE) / BigInteger.valueOf(4), P)

    fun isSmallOrder(encoded: ByteArray): Boolean {
        var point = decode(encoded) ?: return true
        repeat(3) { point = add(point, point) }

        return point.first.signum() == 0 && point.second == BigInteger.ONE
    }

    // y in the low 255 bits, little-endian; the top bit is the parity of x
    private fun decode(encoded: ByteArray): Pair<BigInteger, BigInteger>? {
        if (encoded.size != 32) return null

        val bytes = encoded.reversedArray()
        val odd = bytes[0].toInt() and 0x80 != 0
        bytes[0] = (bytes[0].toInt() and 0x7F).toByte()
        val y = BigInteger(1, bytes)
        if (y >= P) return null

        // x^2 = (y^2 - 1) / (d y^2 + 1)
        val y2 = y * y
        val x2 = ((y2 - BigInteger.ONE) * (D * y2 + BigInteger.ONE).modInverse(P)).mod(P)
        var x = x2.modPow((P + BigInteger.valueOf(3)) / BigInteger.valueOf(8), P)
        if ((x * x).mod(P) != x2) x = (x * SQRT_MINUS_ONE).mod(P)
        if ((x * x).mod(P) != x2) return null
        if (x.signum() == 0 && odd) return null
        if (x.testBit(0) != odd) x = P - x

        return Pair(x, y)
    }

    private fun add(a: Pair<BigInteger, BigInteger>, b: Pair<BigInteger, BigInteger>): Pair<BigInteger, BigInteger> {
        val (x1, y1) = a
        val (x2, y2) = b
        val product = (D * x1 * x2 * y1 * y2).mod(P)
        val x = ((x1 * y2 + x2 * y1) * (BigInteger.ONE + product).modInverse(P)).mod(P)
        val y = ((y1 * y2 + x1 * x2) * (BigInteger.ONE - product).mod(P).modInverse(P)).mod(P)

        return Pair(x, y)
    }
}

/**
 * A wire transaction split into its signatures and its message. The message is carried in
 * sol4k's type and written back by it, as the kit did before for raw transactions.
 */
internal class RawTransaction(
    val signatures: List<ByteArray>,
    val message: TransactionMessage,
) {
    val messageBytes: ByteArray = message.serialize()

    /** The keys that have to sign, in the order of their signature slots. The first is the fee payer. */
    val signerKeys: List<ByteArray>

    init {
        // sol4k keeps the header and the account keys internal, so they are read off the bytes:
        // an optional version byte (high bit set), three header bytes, the key count, the keys.
        var offset = if (messageBytes[0].toInt() and 0x80 != 0) 1 else 0
        val requiredSignatures = messageBytes[offset].toInt() and 0xFF
        offset += 3

        val keyCount = Binary.decodeLength(messageBytes.copyOfRange(offset, messageBytes.size))
        offset = messageBytes.size - keyCount.bytes.size
        require(requiredSignatures <= keyCount.length) { "More required signatures than account keys" }
        // Missing slots are filled in later; slots beyond the header's count contradict it
        require(signatures.size <= requiredSignatures) { "More signatures than required signers" }

        signerKeys = List(requiredSignatures) { messageBytes.copyOfRange(offset + it * 32, offset + (it + 1) * 32) }
    }

    /** The signatures with one slot per required signer; missing ones are zero placeholders. */
    fun paddedSignatures(): MutableList<ByteArray> {
        val padded = signatures.toMutableList()
        while (padded.size < signerKeys.size) padded.add(ByteArray(SIGNATURE_SIZE))
        return padded
    }

    companion object {
        const val SIGNATURE_SIZE = 64

        fun parse(rawTransaction: ByteArray): RawTransaction {
            val count = Binary.decodeLength(rawTransaction)
            var rest = count.bytes
            // By division: the count is read off the wire, and times 64 it can wrap around
            require(count.length >= 0 && count.length <= rest.size / SIGNATURE_SIZE) { "Transaction is shorter than its signatures" }

            val signatures = List(count.length) {
                rest.copyOfRange(it * SIGNATURE_SIZE, (it + 1) * SIGNATURE_SIZE)
            }
            rest = rest.copyOfRange(count.length * SIGNATURE_SIZE, rest.size)

            return RawTransaction(signatures, TransactionMessage.deserialize(rest))
        }

        fun serialize(signatures: List<ByteArray>, messageBytes: ByteArray): ByteArray {
            val output = ByteArrayOutputStream()
            output.write(Binary.encodeLength(signatures.size))
            signatures.forEach { output.write(it) }
            output.write(messageBytes)
            return output.toByteArray()
        }
    }
}

/**
 * Signing of a raw transaction whose message must stay as it is: the signature goes into the
 * slot of [publicKey] among the required signers, the other signatures are kept.
 */
internal class RawTransactionSigning(rawTransaction: ByteArray, private val publicKey: ByteArray) {
    private val transaction = RawTransaction.parse(rawTransaction)
    private val index = transaction.signerKeys.indexOfFirst { it.contentEquals(publicKey) }

    val messageBytes: ByteArray
        get() = transaction.messageBytes.copyOf()

    init {
        if (index < 0) throw SignRawTransactionError.SignerNotRequired(Base58.encode(publicKey))
    }

    fun signed(signature: ByteArray): SignedTransaction {
        val verified = SignatureVerifier.verified(signature, transaction.messageBytes, publicKey)

        val signatures = transaction.paddedSignatures()
        signatures[index] = verified

        return SignedTransaction(RawTransaction.serialize(signatures, transaction.messageBytes), verified)
    }
}
