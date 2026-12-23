package dev.homeshield.app.diagnostics.probes

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyInfo
import android.security.keystore.KeyProperties
import android.security.keystore.StrongBoxUnavailableException
import dev.homeshield.app.diagnostics.Probe
import dev.homeshield.app.diagnostics.ProbeResult
import dev.homeshield.app.diagnostics.ProbeStatus
import dev.homeshield.app.diagnostics.attempt
import java.security.KeyFactory
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.SecureRandom
import java.security.Signature
import java.security.spec.ECGenParameterSpec

/**
 * Probe 9: can the app create the kind of key the check-in design needs?
 * A non-exportable EC P-256 signing key, in StrongBox if the phone has it,
 * with a hardware attestation certificate chain. The key is deleted afterwards.
 */
class KeystoreProbe : Probe {
    override val id = "keystore"
    override val title = "Hardware-backed signing key"

    override fun run(context: Context): ProbeResult {
        val keyStore = KeyStore.getInstance(PROVIDER).apply { load(null) }
        keyStore.deleteEntry(ALIAS)
        val challenge = ByteArray(32).also { SecureRandom().nextBytes(it) }
        val facts = linkedMapOf<String, String>()

        try {
            val started = System.nanoTime()
            val (pair, strongBox) = try {
                generate(challenge, strongBox = true) to true
            } catch (e: StrongBoxUnavailableException) {
                facts["strongbox_unavailable"] = e.message?.take(120) ?: "true"
                generate(challenge, strongBox = false) to false
            }
            facts["generate_ms"] = ((System.nanoTime() - started) / 1_000_000).toString()
            facts["strongbox"] = strongBox.toString()

            facts["security_level"] = attempt {
                val info = KeyFactory.getInstance(pair.private.algorithm, PROVIDER).getKeySpec(pair.private, KeyInfo::class.java)
                when (val level = info.securityLevel) {
                    KeyProperties.SECURITY_LEVEL_STRONGBOX -> "STRONGBOX"
                    KeyProperties.SECURITY_LEVEL_TRUSTED_ENVIRONMENT -> "TRUSTED_ENVIRONMENT"
                    KeyProperties.SECURITY_LEVEL_SOFTWARE -> "SOFTWARE"
                    else -> "OTHER($level)"
                }
            }

            val chain = keyStore.getCertificateChain(ALIAS).orEmpty()
            facts["attestation_chain_length"] = chain.size.toString()

            val message = "homeshield probe".toByteArray()
            val signature = Signature.getInstance(SIGNATURE_ALGORITHM).run {
                initSign(pair.private)
                update(message)
                sign()
            }
            val verified = Signature.getInstance(SIGNATURE_ALGORITHM).run {
                initVerify(pair.public)
                update(message)
                verify(signature)
            }
            facts["sign_and_verify"] = verified.toString()

            val good = verified && chain.size > 1
            return ProbeResult(
                id, title,
                if (good) ProbeStatus.WORKS else ProbeStatus.ERROR,
                "Key created in ${if (strongBox) "StrongBox" else "the trusted environment (no StrongBox)"}; " +
                    "attestation chain of ${chain.size} certificate(s); signing ${if (verified) "works" else "FAILED"}.",
                facts,
            )
        } finally {
            keyStore.deleteEntry(ALIAS)
        }
    }

    private fun generate(challenge: ByteArray, strongBox: Boolean): KeyPair {
        val spec = KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_SIGN)
            .setAlgorithmParameterSpec(ECGenParameterSpec("secp256r1"))
            .setDigests(KeyProperties.DIGEST_SHA256)
            .setAttestationChallenge(challenge)
            .setIsStrongBoxBacked(strongBox)
            .build()
        return KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_EC, PROVIDER).run {
            initialize(spec)
            generateKeyPair()
        }
    }

    private companion object {
        const val PROVIDER = "AndroidKeyStore"
        const val ALIAS = "hs_probe_key"
        const val SIGNATURE_ALGORITHM = "SHA256withECDSA"
    }
}
