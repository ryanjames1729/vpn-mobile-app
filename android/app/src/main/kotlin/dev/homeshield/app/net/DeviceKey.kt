package dev.homeshield.app.net

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.PrivateKey
import java.security.ProviderException
import java.security.Signature
import java.security.spec.ECGenParameterSpec

/** The phone's own signing key. The private half is never available to the app, only its use. */
interface DeviceKey {
    /** DER SubjectPublicKeyInfo. */
    fun publicKeyDer(): ByteArray

    /** The hardware's statement about the key, DER certificates, leaf first. Empty if there is none. */
    fun attestationChain(): List<ByteArray>

    /** A DER ECDSA signature over the SHA-256 of [data]. */
    fun sign(data: ByteArray): ByteArray

    /** True when the key lives in the phone's separate security chip. */
    val strongBox: Boolean
}

/**
 * The device key in the Android Keystore (docs/ARCHITECTURE.md section 3,
 * step 5): EC P-256, signing only, not exportable, in StrongBox when the
 * phone has it. It needs no unlock to use, because the background job must
 * sign check-ins while the phone is locked.
 */
object KeystoreDeviceKey {
    private const val PROVIDER = "AndroidKeyStore"
    private const val ALIAS = "hs_device_key"

    private fun keyStore(): KeyStore = KeyStore.getInstance(PROVIDER).apply { load(null) }

    /**
     * Makes a new key, replacing any old one. [challenge] is built into the
     * attestation, tying the key to this one enrollment.
     */
    fun create(challenge: ByteArray): DeviceKey {
        delete()
        val strongBox = try {
            generate(challenge, strongBox = true)
            true
        } catch (e: ProviderException) {
            // StrongBoxUnavailableException is one of these. Some phones that claim
            // StrongBox fail there with another; the phone's main secure hardware is tried either way.
            generate(challenge, strongBox = false)
            false
        }
        return load(strongBox) ?: error("the new key is not in the keystore")
    }

    private fun generate(challenge: ByteArray, strongBox: Boolean) {
        val spec = KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_SIGN)
            .setAlgorithmParameterSpec(ECGenParameterSpec("secp256r1"))
            .setDigests(KeyProperties.DIGEST_SHA256)
            .setAttestationChallenge(challenge)
            .setIsStrongBoxBacked(strongBox)
            .build()
        KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_EC, PROVIDER).run {
            initialize(spec)
            generateKeyPair()
        }
    }

    /** The key made at enrollment, or null if there is none. */
    fun load(strongBox: Boolean): DeviceKey? {
        val store = keyStore()
        val private = store.getKey(ALIAS, null) as? PrivateKey ?: return null
        val chain = store.getCertificateChain(ALIAS)?.toList().orEmpty()
        val leaf = chain.firstOrNull() ?: return null
        return object : DeviceKey {
            override val strongBox = strongBox
            override fun publicKeyDer(): ByteArray = leaf.publicKey.encoded
            override fun attestationChain(): List<ByteArray> = chain.map { it.encoded }
            override fun sign(data: ByteArray): ByteArray =
                Signature.getInstance("SHA256withECDSA").run {
                    initSign(private)
                    update(data)
                    sign()
                }
        }
    }

    fun delete() {
        keyStore().deleteEntry(ALIAS)
    }
}
