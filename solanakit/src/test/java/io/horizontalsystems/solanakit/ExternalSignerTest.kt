package io.horizontalsystems.solanakit

import com.google.gson.JsonParser
import com.solana.actions.Action
import com.solana.api.Api
import com.solana.core.HotAccount
import com.solana.core.PublicKey
import com.solana.core.SerializeConfig
import com.solana.networking.Network
import com.solana.networking.OkHttpNetworkingRouter
import com.solana.networking.RPCEndpoint
import com.solana.programs.SystemProgram
import com.solana.vendor.TweetNaclFast
import io.horizontalsystems.solanakit.core.TokenAccountManager
import io.horizontalsystems.solanakit.database.transaction.TransactionStorage
import io.horizontalsystems.solanakit.models.Address
import io.horizontalsystems.solanakit.models.FullTokenAccount
import io.horizontalsystems.solanakit.models.MintAccount
import io.horizontalsystems.solanakit.models.TokenAccount
import io.horizontalsystems.solanakit.transactions.ComputeBudgetProgram
import io.horizontalsystems.solanakit.transactions.Token2022Sender
import io.horizontalsystems.solanakit.transactions.TransactionManager
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.mockito.ArgumentMatchers.anyList
import org.mockito.Mockito.mock
import org.mockito.Mockito.never
import org.mockito.Mockito.times
import org.mockito.Mockito.verify
import org.mockito.Mockito.`when`
import org.sol4k.Base58
import org.sol4k.Constants.TOKEN_2022_PROGRAM_ID
import org.sol4k.VersionedTransaction
import org.sol4k.instruction.SetComputeUnitLimitInstruction
import org.sol4k.instruction.SetComputeUnitPriceInstruction
import org.sol4k.instruction.Token2022TransferInstruction
import java.math.BigDecimal
import java.net.URL
import java.util.Base64
import java.util.Collections

class ExternalSignerTest {

    private class StubSigner(
        override val publicKey: ByteArray,
        private val handler: suspend (ByteArray) -> ByteArray,
    ) : ISigner {
        override suspend fun sign(message: ByteArray): ByteArray = handler(message)
    }

    private class StubError : Exception()

    /** A node that answers the requests of a send and keeps what was broadcast. */
    private class Node {
        val server = MockWebServer()
        val methods: MutableList<String> = Collections.synchronizedList(mutableListOf())
        val broadcasts: MutableList<ByteArray> = Collections.synchronizedList(mutableListOf())

        val url: String
            get() = server.url("/").toString()

        init {
            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    val body = JsonParser.parseString(request.body.readUtf8()).asJsonObject
                    val method = body["method"].asString
                    methods.add(method)

                    val result = when (method) {
                        "getLatestBlockhash" ->
                            """{"context":{"slot":1,"apiVersion":"2.0.0"},"value":{"blockhash":"$BLOCKHASH","lastValidBlockHeight":100}}"""

                        "sendTransaction" -> {
                            val transaction = Base64.getDecoder().decode(body["params"].asJsonArray[0].asString)
                            broadcasts.add(transaction)
                            "\"${Base58.encode(transaction.copyOfRange(1, 65))}\""
                        }

                        // Every account exists and belongs to the Token-2022 program.
                        "getAccountInfo" ->
                            """{"context":{"slot":1,"apiVersion":"2.0.0"},"value":{"data":["","base64"],"executable":false,"lamports":1,"owner":"$TOKEN_2022_PROGRAM_ID","rentEpoch":0,"space":0}}"""

                        else -> return MockResponse().setResponseCode(500)
                    }

                    return MockResponse().setBody("""{"jsonrpc":"2.0","id":1,"result":$result}""")
                }
            }
            server.start()
        }
    }

    private class Context(
        val manager: TransactionManager,
        val node: Node,
        val storage: TransactionStorage,
        val tokenAccountManager: TokenAccountManager,
    )

    private val nodes = mutableListOf<Node>()

    @Before
    fun setUp() {
        nodes.clear()
    }

    @After
    fun tearDown() {
        nodes.forEach { it.server.shutdown() }
    }

    // Helpers

    private val secretKey = Signer.privateKey(SEED)
    private val foreignSecretKey = Signer.privateKey(FOREIGN_SEED)
    private val publicKey = secretKey.copyOfRange(32, 64)
    private val foreignPublicKey = foreignSecretKey.copyOfRange(32, 64)
    private val recipient = Address(PublicKey(ByteArray(32) { 9 }))

    @Suppress("DEPRECATION")
    private fun legacySigner(seed: ByteArray = SEED): Signer = Signer.getInstance(seed)

    private fun signature(message: ByteArray, secretKey: ByteArray = this.secretKey): ByteArray =
        TweetNaclFast.Signature(ByteArray(0), secretKey).detached(message)

    private fun externalSigner(
        secretKey: ByteArray = this.secretKey,
        recorder: MutableList<ByteArray>? = null,
    ) = StubSigner(secretKey.copyOfRange(32, 64)) { message ->
        recorder?.add(message.copyOf())
        signature(message, secretKey)
    }

    private fun isValid(signature: ByteArray, message: ByteArray, publicKey: ByteArray = this.publicKey): Boolean =
        TweetNaclFast.Signature(publicKey, ByteArray(0)).detached_verify(message, signature)

    private class Fixture(val transaction: ByteArray, val message: ByteArray, val foreignSignature: ByteArray)

    /** Two required signers: ours (fee payer, slot 0) and a foreign one (slot 1), which has already signed. */
    private fun partiallySignedTransaction(): Fixture {
        val foreign = HotAccount(foreignSecretKey)
        val transaction = com.solana.core.Transaction()
        transaction.feePayer = PublicKey(publicKey)
        transaction.setRecentBlockHash(BLOCKHASH)
        transaction.add(SystemProgram.transfer(foreign.publicKey, recipient.publicKey, 1000))
        transaction.partialSign(foreign)

        val message = transaction.serializeMessage()
        val bytes = transaction.serialize(SerializeConfig(requireAllSignatures = false, verifySignatures = true))
        return Fixture(bytes, message, signature(message, foreignSecretKey))
    }

    /** One required signer (ours), placeholder signature, a blockhash the node does not serve. */
    private fun unsignedTransaction(): ByteArray {
        val transaction = com.solana.core.Transaction()
        transaction.feePayer = PublicKey(publicKey)
        transaction.setRecentBlockHash(Base58.encode(ByteArray(32) { 1 }))
        transaction.add(SystemProgram.transfer(PublicKey(publicKey), recipient.publicKey, 1000))
        return transaction.serialize(SerializeConfig(requireAllSignatures = false, verifySignatures = false))
    }

    private fun makeManager(): Context {
        val node = Node().also { nodes.add(it) }
        val httpClient = OkHttpClient()
        val endpoint = RPCEndpoint.custom(URL(node.url), URL(node.url), Network.mainnetBeta)
        val storage = mock(TransactionStorage::class.java)
        val tokenAccountManager = mock(TokenAccountManager::class.java)
        val manager = TransactionManager(
            address = Address(PublicKey(publicKey)),
            storage = storage,
            rpcAction = Action(Api(OkHttpNetworkingRouter(endpoint, httpClient)), listOf()),
            tokenAccountManager = tokenAccountManager,
            rpcEndpointUrl = node.url,
            httpClient = httpClient,
            rawTransactionRpcUrl = node.url,
        )
        return Context(manager, node, storage, tokenAccountManager)
    }

    private class Parts(val signatures: List<ByteArray>, val message: ByteArray)

    private fun split(transaction: ByteArray): Parts {
        val parsed = RawTransaction.parse(transaction)
        return Parts(parsed.signatures, parsed.messageBytes)
    }

    /** The signed transaction as the kit made it before signers could be injected. */
    private fun legacySigned(rawTransaction: ByteArray, blockhash: String? = null): ByteArray {
        var transaction = VersionedTransaction.from(Base64.getEncoder().encodeToString(rawTransaction))
        if (blockhash != null) {
            transaction = VersionedTransaction(transaction.message.withNewBlockhash(blockhash))
        }
        transaction.addSignature(Base58.encode(signature(transaction.message.serialize())))
        return transaction.serialize()
    }

    private inline fun <reified T : Throwable> assertThrows(body: () -> Unit): T {
        try {
            body()
        } catch (e: Throwable) {
            if (e is T) return e
            throw AssertionError("Expected ${T::class.simpleName}, got $e", e)
        }
        throw AssertionError("Expected ${T::class.simpleName}")
    }

    private fun assertNothingSent(context: Context) {
        assertTrue(context.node.broadcasts.isEmpty())
        verify(context.storage, never()).addTransactions(anyList())
    }

    // Signer conformance and address

    @Test
    fun legacySignerExposesItsPublicKey() = runBlocking {
        val signer = legacySigner()
        val message = "message".toByteArray()

        assertArrayEquals(publicKey, signer.publicKey)
        assertEquals(Signer.address(SEED), Base58.encode(signer.publicKey))

        val signature = (signer as ISigner).sign(message)
        assertTrue(isValid(signature, message))
        assertArrayEquals(signature(message), signature)
    }

    @Test
    fun addressFromPublicKey() {
        assertEquals(Signer.address(SEED), Signer.addressFromPublicKey(legacySigner().publicKey))

        assertThrows<SolanaKit.SignError.InvalidPublicKey> { Signer.addressFromPublicKey(ByteArray(31) { 1 }) }
        assertThrows<SolanaKit.SignError.InvalidPublicKey> { Signer.addressFromPublicKey(ByteArray(33) { 1 }) }
    }

    // Raw transaction signing

    @Test
    fun rawSigningMatchesLegacyPath() = runBlocking {
        val fixture = partiallySignedTransaction()
        val recorder = mutableListOf<ByteArray>()

        val legacy = legacySigner().signTransaction(fixture.transaction)
        val external = SolanaKit.signTransaction(fixture.transaction, externalSigner(recorder = recorder))

        assertEquals(1, recorder.size)
        assertArrayEquals(fixture.message, recorder[0])

        val legacyParts = split(legacy.serializedTransaction)
        val externalParts = split(external.serializedTransaction)

        assertArrayEquals(fixture.message, legacyParts.message)
        assertArrayEquals(fixture.message, externalParts.message)
        assertArrayEquals(fixture.foreignSignature, legacyParts.signatures[1])
        assertArrayEquals(fixture.foreignSignature, externalParts.signatures[1])
        assertArrayEquals(legacy.signature, legacyParts.signatures[0])
        assertArrayEquals(external.signature, externalParts.signatures[0])
        assertTrue(isValid(external.signature, fixture.message))

        // Ed25519 is deterministic here, so the two paths agree to the byte, with each other
        // and with what the kit returned before.
        assertArrayEquals(legacy.signature, external.signature)
        assertArrayEquals(legacy.serializedTransaction, external.serializedTransaction)
        assertArrayEquals(legacySigned(fixture.transaction), external.serializedTransaction)
    }

    @Test
    fun rawSigningOfV0AndLegacyTransactionsMatchesLegacyPath() = runBlocking {
        for (base64 in listOf(JUPITER_V0_TX, VOTE_LEGACY_TX)) {
            val rawTransaction = Base64.getDecoder().decode(base64)
            // The fixtures are of foreign accounts: sign as their fee payer.
            val feePayer = RawTransaction.parse(rawTransaction).signerKeys[0]
            val recorder = mutableListOf<ByteArray>()
            val signer = StubSigner(feePayer) { recorder.add(it); ByteArray(64) }

            assertThrows<SolanaKit.SignError.InvalidSignature> { SolanaKit.signTransaction(rawTransaction, signer) }

            // The bytes handed to the signer are the ones the kit signed before.
            val message = VersionedTransaction.from(base64).message.serialize()
            assertArrayEquals(message, recorder.single())
            assertEquals(base64 == JUPITER_V0_TX, message[0] == 0x80.toByte())
        }
    }

    @Test
    fun rawSigningWithLegacySignerThroughInterface() = runBlocking {
        val fixture = partiallySignedTransaction()
        val signer: ISigner = legacySigner()

        val result = SolanaKit.signTransaction(fixture.transaction, signer)

        assertTrue(isValid(result.signature, fixture.message))
    }

    @Test
    fun rawSigningRejectsSignatureOfAnotherKey() = runBlocking {
        val fixture = partiallySignedTransaction()
        val signer = StubSigner(publicKey) { signature(it, foreignSecretKey) }

        assertThrows<SolanaKit.SignError.InvalidSignature> { SolanaKit.signTransaction(fixture.transaction, signer) }
        Unit
    }

    @Test
    fun rawSigningRejectsSignatureWithGroupOrderAddedToS() = runBlocking {
        val fixture = partiallySignedTransaction()
        val groupOrder = java.math.BigInteger("1000000000000000000000000000000014def9dea2f79cd65812631a5cf5d3ed", 16)
        // The same signature to a verifier that reduces S, which a node does not
        val signer = StubSigner(publicKey) { message ->
            val valid = signature(message)
            val s = java.math.BigInteger(1, valid.copyOfRange(32, 64).reversedArray()) + groupOrder
            val bytes = s.toByteArray().reversedArray().copyOf(32)
            valid.copyOfRange(0, 32) + bytes
        }

        assertThrows<SolanaKit.SignError.InvalidSignature> { SolanaKit.signTransaction(fixture.transaction, signer) }
        Unit
    }

    @Test
    fun pointsOfSmallOrderAreTold() {
        fun point(first: Int, last: Int = 0, fill: Int = 0) =
            ByteArray(32) { fill.toByte() }.also { it[0] = first.toByte(); it[31] = last.toByte() }

        // The identity, the point of order 2 (y = -1) and those of order 4 (y = 0)
        assertTrue(Ed25519Point.isSmallOrder(point(1)))
        assertTrue(Ed25519Point.isSmallOrder(point(0xEC, 0x7F, 0xFF)))
        assertTrue(Ed25519Point.isSmallOrder(point(0)))
        assertTrue(Ed25519Point.isSmallOrder(point(0, 0x80)))
        // No canonical encodings: y = p, and the identity with the sign bit
        assertTrue(Ed25519Point.isSmallOrder(point(0xED, 0x7F, 0xFF)))
        assertTrue(Ed25519Point.isSmallOrder(point(1, 0x80)))
        assertTrue(Ed25519Point.isSmallOrder(ByteArray(31)))

        // The base point and keys in use
        assertTrue(!Ed25519Point.isSmallOrder(point(0x58, 0x66, 0x66)))
        assertTrue(!Ed25519Point.isSmallOrder(publicKey))
        assertTrue(!Ed25519Point.isSmallOrder(recipient.publicKey.toByteArray()))
    }

    @Test
    fun signatureForAKeyOfSmallOrderIsRefused() {
        // Verifies for any message with a verifier that does not look at the order of the points
        val weakKey = ByteArray(32).also { it[0] = 1 }
        val forged = ByteArray(64).also { it[0] = 1 }

        assertThrows<SolanaKit.SignError.InvalidSignature> {
            SignatureVerifier.verified(forged, "any message".toByteArray(), weakKey)
        }
        // A signature whose R is the identity is refused for an ordinary key as well
        assertThrows<SolanaKit.SignError.InvalidSignature> {
            SignatureVerifier.verified(forged, "any message".toByteArray(), publicKey)
        }
    }

    @Test
    fun rawTransactionWithAnImpossibleSignatureCountIsRefused() {
        // The count 0x7FFFFFFF: times 64 it wraps around to a negative number
        val huge = byteArrayOf(0xFF.toByte(), 0xFF.toByte(), 0xFF.toByte(), 0xFF.toByte(), 0x07, 0x00)

        assertThrows<IllegalArgumentException> { RawTransaction.parse(huge) }
    }

    @Test
    fun rawTransactionWithMoreSignaturesThanSignersIsRefused() = runBlocking {
        val parsed = RawTransaction.parse(unsignedTransaction())
        val twoSlots = RawTransaction.serialize(listOf(ByteArray(64), ByteArray(64)), parsed.messageBytes)
        var asked = 0
        val signer = StubSigner(publicKey) { asked++; signature(it) }

        assertEquals(1, parsed.signerKeys.size)
        assertThrows<IllegalArgumentException> { RawTransaction.parse(twoSlots) }
        assertThrows<IllegalArgumentException> { SolanaKit.signTransaction(twoSlots, signer) }
        assertEquals(0, asked)
    }

    @Test
    fun rawSigningRejectsSignatureOverOtherBytes() = runBlocking {
        val fixture = partiallySignedTransaction()
        val signer = StubSigner(publicKey) { signature(it + 0) }

        assertThrows<SolanaKit.SignError.InvalidSignature> { SolanaKit.signTransaction(fixture.transaction, signer) }
        Unit
    }

    @Test
    fun rawSigningRejectsWrongSignatureLength() = runBlocking {
        val fixture = partiallySignedTransaction()

        for (signer in listOf(
            StubSigner(publicKey) { signature(it) + 0 },
            StubSigner(publicKey) { signature(it).copyOf(63) },
            StubSigner(publicKey) { ByteArray(0) },
        )) {
            assertThrows<SolanaKit.SignError.InvalidSignatureLength> { SolanaKit.signTransaction(fixture.transaction, signer) }
        }
    }

    @Test
    fun rawSigningRejectsInvalidPublicKey() = runBlocking {
        val fixture = partiallySignedTransaction()
        var asked = false
        val signer = StubSigner(ByteArray(33) { 1 }) { asked = true; ByteArray(64) }

        assertThrows<SolanaKit.SignError.InvalidPublicKey> { SolanaKit.signTransaction(fixture.transaction, signer) }
        assertFalse(asked)
    }

    @Test
    fun rawSigningDoesNotAskSignerThatIsNotRequired() = runBlocking {
        val fixture = partiallySignedTransaction()
        val recorder = mutableListOf<ByteArray>()
        val other = Signer.privateKey(ByteArray(64) { 42 })

        val error = assertThrows<SignRawTransactionError.SignerNotRequired> {
            SolanaKit.signTransaction(fixture.transaction, externalSigner(other, recorder))
        }

        assertEquals(Base58.encode(other.copyOfRange(32, 64)), error.address)
        assertTrue(recorder.isEmpty())

        assertThrows<SignRawTransactionError.SignerNotRequired> {
            legacySigner(ByteArray(64) { 42 }).signTransaction(fixture.transaction)
        }
        Unit
    }

    @Test
    fun rawSigningRethrowsSignerError() = runBlocking {
        val fixture = partiallySignedTransaction()

        assertThrows<StubError> {
            SolanaKit.signTransaction(fixture.transaction, StubSigner(publicKey) { throw StubError() })
        }
        assertThrows<CancellationException> {
            SolanaKit.signTransaction(fixture.transaction, StubSigner(publicKey) { throw CancellationException() })
        }
        Unit
    }

    @Test
    fun signerCannotChangeTheSignedBytes() = runBlocking {
        val fixture = partiallySignedTransaction()
        // Signs honestly, then writes into the array it was given.
        val signer = StubSigner(publicKey) { message -> signature(message).also { message.fill(0) } }

        val result = SolanaKit.signTransaction(fixture.transaction, signer)

        assertArrayEquals(fixture.message, split(result.serializedTransaction).message)
    }

    // Message signing

    @Test
    fun messageSigning() = runBlocking {
        val message = "Sign in to example".toByteArray()
        val recorder = mutableListOf<ByteArray>()

        val signature = SolanaKit.signMessage(message, externalSigner(recorder = recorder))

        assertArrayEquals(message, recorder.single())
        assertTrue(isValid(signature, message))
        assertArrayEquals(legacySigner().signMessage(message), signature)
        assertArrayEquals(signature, SolanaKit.signMessage(message, legacySigner()))
    }

    @Test
    fun messageSigningRejectsBadSignature() = runBlocking {
        val message = "Sign in to example".toByteArray()

        assertThrows<SolanaKit.SignError.InvalidSignature> {
            SolanaKit.signMessage(message, StubSigner(publicKey) { signature(it, foreignSecretKey) })
        }
        assertThrows<SolanaKit.SignError.InvalidSignatureLength> {
            SolanaKit.signMessage(message, StubSigner(publicKey) { ByteArray(0) })
        }
        assertThrows<SolanaKit.SignError.InvalidPublicKey> {
            SolanaKit.signMessage(message, StubSigner(ByteArray(31)) { ByteArray(64) })
        }
        assertThrows<StubError> {
            SolanaKit.signMessage(message, StubSigner(publicKey) { throw StubError() })
        }
        Unit
    }

    @Test
    fun messageSigningRefusesTransactionMessage() = runBlocking {
        val fixture = partiallySignedTransaction()
        val recorder = mutableListOf<ByteArray>()

        assertTrue(SolanaKit.isTransactionMessage(fixture.message))
        assertThrows<TransactionMessageSignRefusedException> {
            SolanaKit.signMessage(fixture.message, externalSigner(recorder = recorder))
        }
        assertTrue(recorder.isEmpty())
    }

    // Send SOL

    @Test
    fun sendSolSignsSameMessageThroughBothPaths() = runBlocking {
        val recorder = mutableListOf<ByteArray>()

        val legacy = makeManager()
        legacy.manager.sendSol(recipient, 1000, legacySigner())

        val external = makeManager()
        val transaction = external.manager.sendSol(recipient, 1000, externalSigner(recorder = recorder))

        assertEquals(1, legacy.node.broadcasts.size)
        assertEquals(1, external.node.broadcasts.size)

        val legacyParts = split(legacy.node.broadcasts[0])
        val externalParts = split(external.node.broadcasts[0])

        assertArrayEquals(legacyParts.message, externalParts.message)
        assertArrayEquals(externalParts.message, recorder.single())
        assertEquals(1, externalParts.signatures.size)
        assertTrue(isValid(externalParts.signatures[0], externalParts.message))
        assertArrayEquals(legacy.node.broadcasts[0], external.node.broadcasts[0])

        assertEquals(Base58.encode(externalParts.signatures[0]), transaction.transaction.hash)
        assertEquals(Base64.getEncoder().encodeToString(external.node.broadcasts[0]), transaction.transaction.base64Encoded)
        assertEquals(BLOCKHASH, transaction.transaction.blockHash)
        verify(external.storage, times(1)).addTransactions(listOf(transaction))

        // What the kit broadcast before: the account of the library signs the transaction itself.
        val expected = com.solana.core.Transaction()
        expected.add(ComputeBudgetProgram.setComputeUnitLimit(units = 300_000))
        expected.add(ComputeBudgetProgram.setComputeUnitPrice(microLamports = 500_000))
        expected.add(SystemProgram.transfer(PublicKey(publicKey), recipient.publicKey, 1000))
        expected.setRecentBlockHash(BLOCKHASH)
        expected.sign(listOf(HotAccount(secretKey)))
        assertArrayEquals(expected.serialize(), external.node.broadcasts[0])
    }

    @Test
    fun sendSolDoesNotBroadcastBadSignature() = runBlocking {
        val signers = listOf(
            StubSigner(publicKey) { signature(it, foreignSecretKey) },
            StubSigner(publicKey) { signature(it.copyOf(it.size - 1)) },
        )

        for (signer in signers) {
            val context = makeManager()

            assertThrows<SolanaKit.SignError.InvalidSignature> { context.manager.sendSol(recipient, 1000, signer) }

            assertNothingSent(context)
        }

        val context = makeManager()
        assertThrows<SolanaKit.SignError.InvalidSignatureLength> {
            context.manager.sendSol(recipient, 1000, StubSigner(publicKey) { signature(it) + 0 })
        }
        assertNothingSent(context)
    }

    @Test
    fun sendSolRejectsSignerOfAnotherAccount() = runBlocking {
        val recorder = mutableListOf<ByteArray>()
        val context = makeManager()

        val error = assertThrows<SolanaKit.SignError.SignerMismatch> {
            context.manager.sendSol(recipient, 1000, externalSigner(foreignSecretKey, recorder))
        }

        assertEquals(Signer.address(SEED), error.expected)
        assertEquals(Base58.encode(foreignPublicKey), error.actual)
        assertTrue(recorder.isEmpty())
        assertTrue(context.node.methods.isEmpty())
        assertNothingSent(context)

        assertThrows<SolanaKit.SignError.InvalidPublicKey> {
            context.manager.sendSol(recipient, 1000, StubSigner(ByteArray(33)) { ByteArray(64) })
        }
        assertTrue(context.node.methods.isEmpty())
    }

    @Test
    fun sendSolRethrowsSignerErrorWithoutBroadcast() = runBlocking {
        val context = makeManager()

        assertThrows<CancellationException> {
            context.manager.sendSol(recipient, 1000, StubSigner(publicKey) { throw CancellationException() })
        }
        assertThrows<StubError> {
            context.manager.sendSol(recipient, 1000, StubSigner(publicKey) { throw StubError() })
        }

        assertNothingSent(context)
    }

    @Test
    fun cancelledSendDoesNotBroadcastAfterSigning() = runBlocking {
        val solContext = makeManager()
        val rawContext = makeManager()
        val rawTransaction = unsignedTransaction()

        for (send in listOf<suspend (ISigner) -> Unit>(
            { solContext.manager.sendSol(recipient, 1000, it) },
            { rawContext.manager.sendRawTransaction(rawTransaction, it) },
        )) {
            var signed = false
            val job = launch {
                // The send is cancelled while the signer works, and the signer still answers.
                send(StubSigner(publicKey) { message ->
                    this@launch.cancel()
                    signed = true
                    signature(message)
                })
                fail("The send has to be cancelled")
            }
            job.join()

            assertTrue(signed)
            assertTrue(job.isCancelled)
        }

        assertNothingSent(solContext)
        assertNothingSent(rawContext)
    }

    // Send Token-2022

    @Test
    fun sendToken2022SignsSameMessageThroughBothPaths() = runBlocking {
        val mint = Address(PublicKey(ByteArray(32) { 5 }))
        val mintAddress = mint.publicKey.toBase58()
        val wallet = org.sol4k.PublicKey(publicKey)
        val recorder = mutableListOf<ByteArray>()

        fun context() = makeManager().also {
            `when`(it.tokenAccountManager.getFullTokenAccountByMintAddress(mintAddress)).thenReturn(
                FullTokenAccount(
                    TokenAccount("token-account", mintAddress, BigDecimal.TEN, 6),
                    MintAccount(mintAddress, 6)
                )
            )
        }

        val legacy = context()
        legacy.manager.sendSpl(mint, recipient, 1000, legacySigner())

        val external = context()
        val transaction = external.manager.sendSpl(mint, recipient, 1000, externalSigner(recorder = recorder))

        assertArrayEquals(legacy.node.broadcasts.single(), external.node.broadcasts.single())
        val parts = split(external.node.broadcasts[0])
        assertArrayEquals(parts.message, recorder.single())
        assertTrue(isValid(parts.signatures.single(), parts.message))
        assertEquals(Base58.encode(parts.signatures[0]), transaction.transaction.hash)
        verify(external.storage, times(1)).addTransactions(listOf(transaction))

        // What the kit broadcast before: sol4k signs the transaction with a keypair it holds.
        val sol4kRecipient = org.sol4k.PublicKey(recipient.publicKey.toBase58())
        val sol4kMint = org.sol4k.PublicKey(mintAddress)
        val expected = org.sol4k.Transaction(
            BLOCKHASH,
            listOf(
                SetComputeUnitLimitInstruction(300_000L),
                SetComputeUnitPriceInstruction(500_000L),
                Token2022TransferInstruction(
                    from = org.sol4k.PublicKey.findProgramDerivedAddress(wallet, sol4kMint, TOKEN_2022_PROGRAM_ID).publicKey,
                    to = org.sol4k.PublicKey.findProgramDerivedAddress(sol4kRecipient, sol4kMint, TOKEN_2022_PROGRAM_ID).publicKey,
                    mint = sol4kMint,
                    owner = wallet,
                    amount = 1000,
                    decimals = 6,
                ),
            ),
            wallet
        )
        assertArrayEquals(parts.message, Token2022Sender.messageOf(expected))
        expected.sign(legacySigner().sol4kKeypair)
        assertArrayEquals(expected.serialize(), external.node.broadcasts[0])

        // A bad signature and a signer of another account stop the send before the broadcast.
        val invalid = context()
        assertThrows<SolanaKit.SignError.InvalidSignature> {
            invalid.manager.sendSpl(mint, recipient, 1000, StubSigner(publicKey) { signature(it, foreignSecretKey) })
        }
        assertNothingSent(invalid)

        val mismatch = context()
        assertThrows<SolanaKit.SignError.SignerMismatch> {
            mismatch.manager.sendSpl(mint, recipient, 1000, externalSigner(foreignSecretKey))
        }
        assertTrue(mismatch.node.methods.isEmpty())
        assertNothingSent(mismatch)
    }

    // Send raw transaction

    @Test
    fun sendRawTransactionSignsSameMessageThroughBothPaths() = runBlocking {
        val rawTransaction = unsignedTransaction()
        val recorder = mutableListOf<ByteArray>()

        val legacy = makeManager()
        legacy.manager.sendRawTransaction(rawTransaction, legacySigner())

        val external = makeManager()
        val transaction = external.manager.sendRawTransaction(rawTransaction, externalSigner(recorder = recorder))

        val legacyParts = split(legacy.node.broadcasts.single())
        val externalParts = split(external.node.broadcasts.single())

        assertArrayEquals(legacyParts.message, externalParts.message)
        // The signer signs the message with the refreshed blockhash, the one that is broadcast.
        assertArrayEquals(externalParts.message, recorder.single())
        assertFalse(split(rawTransaction).message.contentEquals(externalParts.message))
        assertTrue(isValid(externalParts.signatures.single(), externalParts.message))

        assertArrayEquals(legacy.node.broadcasts[0], external.node.broadcasts[0])
        assertArrayEquals(legacySigned(rawTransaction, BLOCKHASH), external.node.broadcasts[0])

        assertEquals(Base58.encode(externalParts.signatures[0]), transaction.transaction.hash)
        assertEquals(BLOCKHASH, transaction.transaction.blockHash)
        assertEquals(100L, transaction.transaction.lastValidBlockHeight)
        assertEquals(Signer.address(SEED), transaction.transaction.from)
        assertTrue(transaction.transaction.pending)
        verify(external.storage, times(1)).addTransactions(listOf(transaction))
    }

    @Test
    fun sendRawTransactionKeepsCoSignedMessage() = runBlocking {
        val fixture = partiallySignedTransaction()
        val recorder = mutableListOf<ByteArray>()
        val context = makeManager()

        context.manager.sendRawTransaction(fixture.transaction, externalSigner(recorder = recorder))

        val parts = split(context.node.broadcasts.single())
        assertArrayEquals(fixture.message, parts.message)
        assertArrayEquals(fixture.message, recorder.single())
        assertArrayEquals(fixture.foreignSignature, parts.signatures[1])
        assertTrue(isValid(parts.signatures[0], fixture.message))
        assertArrayEquals(legacySigned(fixture.transaction), context.node.broadcasts[0])
        // The blockhash is asked for only after the broadcast, for the pending record.
        assertEquals(listOf("sendTransaction", "getLatestBlockhash"), context.node.methods.toList())
    }

    @Test
    fun sendRawTransactionRejectsBadSignerAndSignature() = runBlocking {
        val rawTransaction = unsignedTransaction()

        val mismatch = makeManager()
        val error = assertThrows<SolanaKit.SignError.SignerMismatch> {
            mismatch.manager.sendRawTransaction(rawTransaction, externalSigner(foreignSecretKey))
        }
        assertEquals(Base58.encode(publicKey), error.expected)
        assertEquals(Base58.encode(foreignPublicKey), error.actual)
        assertTrue(mismatch.node.methods.isEmpty())
        assertNothingSent(mismatch)

        // A required signer that is not the fee payer is refused too: the signature goes into slot 0.
        val coSigner = makeManager()
        assertThrows<SolanaKit.SignError.SignerMismatch> {
            coSigner.manager.sendRawTransaction(partiallySignedTransaction().transaction, externalSigner(foreignSecretKey))
        }
        assertTrue(coSigner.node.methods.isEmpty())

        val invalid = makeManager()
        assertThrows<SolanaKit.SignError.InvalidSignature> {
            invalid.manager.sendRawTransaction(rawTransaction, StubSigner(publicKey) { signature(it, foreignSecretKey) })
        }
        assertNothingSent(invalid)

        // A signature of the transaction as it came, before the blockhash was refreshed.
        val stale = makeManager()
        val staleMessage = split(rawTransaction).message
        assertThrows<SolanaKit.SignError.InvalidSignature> {
            stale.manager.sendRawTransaction(rawTransaction, StubSigner(publicKey) { signature(staleMessage) })
        }
        assertNothingSent(stale)

        val wrongLength = makeManager()
        assertThrows<SolanaKit.SignError.InvalidSignatureLength> {
            wrongLength.manager.sendRawTransaction(rawTransaction, StubSigner(publicKey) { ByteArray(65) })
        }
        assertNothingSent(wrongLength)

        val failing = makeManager()
        assertThrows<StubError> {
            failing.manager.sendRawTransaction(rawTransaction, StubSigner(publicKey) { throw StubError() })
        }
        assertThrows<CancellationException> {
            failing.manager.sendRawTransaction(rawTransaction, StubSigner(publicKey) { throw CancellationException() })
        }
        assertNothingSent(failing)
    }

    companion object {
        private val SEED = ByteArray(64) { it.toByte() }
        private val FOREIGN_SEED = ByteArray(64) { (255 - it).toByte() }
        private val BLOCKHASH: String = Base58.encode(ByteArray(32) { 7 })

        // Real mainnet transactions (base64): a V0 Jupiter swap and a legacy Vote transaction.
        private const val JUPITER_V0_TX = SignerTest.jupiterV0Tx
        private const val VOTE_LEGACY_TX = SignerTest.voteLegacyTx
    }
}
