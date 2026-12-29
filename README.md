# solana-kit-android
Pure Kotlin Solana kit. Uses metaplex-foundation/SolanaKT. Syncs solana wallet and provides structured data.


## Signing

`SolanaKit` holds no key material. Everything that needs a signature takes an `ISigner`, which the app implements on top of its own key storage (keystore, hardware key):

```kotlin
interface ISigner {
    val publicKey: ByteArray                              // raw 32-byte Ed25519 public key
    suspend fun sign(message: ByteArray): ByteArray       // raw 64-byte Ed25519 signature
}
```

`message` is the exact byte string to sign with pure Ed25519. For a transaction it is the serialized message (the wire transaction without its signatures section, starting with `0x80` for a v0 transaction). It is not a hash and must not be hashed by the signer.

```kotlin
val transaction = kit.sendSol(toAddress, lamports, signer)
val transaction = kit.sendSpl(mintAddress, toAddress, amount, signer)

// Externally built transaction (swap): refreshes the blockhash when the signer is the only signer, signs as fee payer, broadcasts
val transaction = kit.sendRawTransaction(rawTransaction, signer)

// Sign only, message untouched (WalletConnect solana_signTransaction)
val signed = SolanaKit.signTransaction(rawTransaction, signer)

// Arbitrary bytes (WalletConnect solana_signMessage); refuses a serialized transaction message
val signature = SolanaKit.signMessage(message, signer)

val address = Signer.addressFromPublicKey(signer.publicKey)
```

The kit does not trust the signer:

- `sendSol` and `sendSpl` require `signer.publicKey` to be the kit's address, `sendRawTransaction` requires it to be the fee payer (first account key), otherwise `SolanaKit.SignError.SignerMismatch` is thrown before any request is made. `SolanaKit.signTransaction` throws `SignRawTransactionError.SignerNotRequired` when the key is not a required signer.
- The returned signature must be 64 bytes and a valid Ed25519 signature of the requested bytes for that key, otherwise `SolanaKit.SignError.InvalidSignatureLength` or `InvalidSignature` is thrown. Nothing is broadcast or stored in that case.
- An exception thrown by the signer, `CancellationException` included, is rethrown unchanged, and nothing is broadcast or stored. A send cancelled while the signer works is not broadcast.

The seed-based `Signer` implements `ISigner` and keeps working with every method above. `Signer.getInstance(seed)` is deprecated: with it the seed has to be handed to the kit.
