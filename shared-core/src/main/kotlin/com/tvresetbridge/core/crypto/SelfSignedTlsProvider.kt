package com.tvresetbridge.core.crypto

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.nio.charset.StandardCharsets
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.PrivateKey
import java.security.SecureRandom
import java.security.Signature
import java.security.cert.CertificateException
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.security.spec.ECGenParameterSpec
import java.util.Locale
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLServerSocket
import javax.net.ssl.SSLSocket
import javax.net.ssl.TrustManager
import javax.net.ssl.X509TrustManager

/**
 * Generates ephemeral/in-memory ECDSA P-256 X.509v3 TLS credentials with zero
 * third-party dependencies and provides certificate-pinned TLS client sockets.
 */
class TlsIdentity(
    val keyPair: KeyPair,
    val certificate: X509Certificate,
    val fingerprintSha256: String,
    val serverSslContext: SSLContext
) {
    val shortFingerprint: String
        get() = fingerprintSha256.take(16).chunked(4).joinToString(":").uppercase(Locale.US)
}

object SelfSignedTlsProvider {

    private val ALLOWED_PROTOCOLS = arrayOf("TLSv1.3", "TLSv1.2")

    // OID 1.2.840.10045.4.3.2 (ecdsa-with-SHA256)
    private val OID_ECDSA_SHA256 = byteArrayOf(
        0x06, 0x08, 0x2A, 0x86.toByte(), 0x48, 0xCE.toByte(), 0x3D, 0x04, 0x03, 0x02
    )

    // OID 2.5.4.3 (commonName)
    private val OID_COMMON_NAME = byteArrayOf(0x06, 0x03, 0x55, 0x04, 0x03)

    fun generateIdentity(commonName: String = "TVResetBridge-Local"): TlsIdentity {
        val kpg = KeyPairGenerator.getInstance("EC")
        kpg.initialize(ECGenParameterSpec("secp256r1"), SecureRandom())
        val keyPair = kpg.generateKeyPair()

        val certBytes = buildSelfSignedEcdsaX509v3(keyPair, commonName)
        val cf = CertificateFactory.getInstance("X.509")
        val cert = cf.generateCertificate(ByteArrayInputStream(certBytes)) as X509Certificate
        val fingerprint = BridgeCrypto.sha256Hex(cert.encoded)

        val ksPassword = BridgeCrypto.generateRandomHex(16).toCharArray()
        val ks = KeyStore.getInstance(KeyStore.getDefaultType())
        ks.load(null, null)
        ks.setKeyEntry("tvbridge-tls", keyPair.private, ksPassword, arrayOf(cert))

        val kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm())
        kmf.init(ks, ksPassword)

        val sslContext = createBestTlsContext()
        sslContext.init(kmf.keyManagers, null, SecureRandom())

        return TlsIdentity(
            keyPair = keyPair,
            certificate = cert,
            fingerprintSha256 = fingerprint,
            serverSslContext = sslContext
        )
    }

    /**
     * Creates a client SSLContext that pins the expected SHA-256 server certificate
     * fingerprint. During initial discovery/challenge (`expectedFingerprintSha256 == null`),
     * records `lastObservedFingerprintSha256` so the caller immediately binds it into
     * the PBKDF2 pairing proof and pins it for all subsequent requests.
     */
    class PinnedClientTls(expectedFingerprintSha256: String?) {
        @Volatile
        var expectedFingerprint: String? = expectedFingerprintSha256?.lowercase(Locale.US)

        @Volatile
        var lastObservedFingerprint: String? = null
            private set

        val sslContext: SSLContext = createBestTlsContext().apply {
            val tm = object : X509TrustManager {
                override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) {
                    throw CertificateException("Client authentication not expected")
                }

                override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) {
                    if (chain.isNullOrEmpty()) {
                        throw CertificateException("Empty server TLS certificate chain")
                    }
                    val leaf = chain[0]
                    val actualFp = BridgeCrypto.sha256Hex(leaf.encoded).lowercase(Locale.US)
                    lastObservedFingerprint = actualFp
                    val pinned = expectedFingerprint
                    if (pinned != null && !BridgeCrypto.constantTimeEquals(pinned, actualFp)) {
                        throw CertificateException(
                            "TLS certificate pin mismatch! Expected $pinned but peer presented $actualFp"
                        )
                    }
                }

                override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
            }
            init(null, arrayOf<TrustManager>(tm), SecureRandom())
        }
    }

    fun hardenServerSocket(socket: SSLServerSocket) {
        val supported = socket.supportedProtocols.toSet()
        val enabled = ALLOWED_PROTOCOLS.filter { it in supported }.toTypedArray()
        if (enabled.isNotEmpty()) {
            socket.enabledProtocols = enabled
        }
        val strongCiphers = socket.enabledCipherSuites.filter { suite ->
            val upper = suite.uppercase(Locale.US)
            !upper.contains("NULL") &&
                !upper.contains("ANON") &&
                !upper.contains("EXPORT") &&
                !upper.contains("RC4") &&
                !upper.contains("DES") &&
                !upper.contains("MD5")
        }.toTypedArray()
        if (strongCiphers.isNotEmpty()) {
            socket.enabledCipherSuites = strongCiphers
        }
    }

    fun hardenClientSocket(socket: SSLSocket) {
        val supported = socket.supportedProtocols.toSet()
        val enabled = ALLOWED_PROTOCOLS.filter { it in supported }.toTypedArray()
        if (enabled.isNotEmpty()) {
            socket.enabledProtocols = enabled
        }
    }

    private fun createBestTlsContext(): SSLContext {
        for (proto in listOf("TLSv1.3", "TLSv1.2", "TLS")) {
            try {
                return SSLContext.getInstance(proto)
            } catch (_: Exception) {
                // Fall through
            }
        }
        return SSLContext.getDefault()
    }

    /**
     * Minimalist RFC 5280 ASN.1 DER X.509v3 certificate encoder signed with SHA256withECDSA.
     */
    private fun buildSelfSignedEcdsaX509v3(keyPair: KeyPair, commonName: String): ByteArray {
        val random = SecureRandom()
        val serialBytes = ByteArray(16)
        random.nextBytes(serialBytes)
        serialBytes[0] = (serialBytes[0].toInt() and 0x7F).toByte()
        if (serialBytes[0].toInt() == 0) serialBytes[0] = 0x01

        // Version [0] EXPLICIT INTEGER 2 (v3)
        val versionExplicit = derTag(0xA0, byteArrayOf(0x02, 0x01, 0x02))
        val serialDer = derTag(0x02, serialBytes)
        val sigAlgDer = derTag(0x30, OID_ECDSA_SHA256)

        val cnUtf8 = derTag(0x0C, commonName.toByteArray(StandardCharsets.UTF_8))
        val attrTypeAndValue = derTag(0x30, concat(OID_COMMON_NAME, cnUtf8))
        val rdnSet = derTag(0x31, attrTypeAndValue)
        val nameDer = derTag(0x30, rdnSet)

        // GeneralizedTime (0x18) avoids 2050 rollover & handles uncalibrated offline TV RTCs
        val notBefore = derTag(0x18, "19700101000000Z".toByteArray(StandardCharsets.US_ASCII))
        val notAfter = derTag(0x18, "20491231235959Z".toByteArray(StandardCharsets.US_ASCII))
        val validityDer = derTag(0x30, concat(notBefore, notAfter))

        // JCA PublicKey.encoded is already a valid DER SubjectPublicKeyInfo SEQUENCE
        val spkiDer = keyPair.public.encoded

        // BasicConstraints (2.5.29.19) critical=true, cA=false (empty SEQUENCE)
        val oidBasicConstraints = byteArrayOf(0x06, 0x03, 0x55, 0x1D, 0x13)
        val criticalTrue = byteArrayOf(0x01, 0x01, 0xFF.toByte())
        val emptySeqOctets = derTag(0x04, byteArrayOf(0x30, 0x00))
        val basicConstraintsExt = derTag(0x30, concat(oidBasicConstraints, criticalTrue, emptySeqOctets))
        val extensionsExplicit = derTag(0xA3, derTag(0x30, basicConstraintsExt))

        val tbsCert = derTag(
            0x30,
            concat(
                versionExplicit,
                serialDer,
                sigAlgDer,
                nameDer,
                validityDer,
                nameDer,
                spkiDer,
                extensionsExplicit
            )
        )

        val signatureBytes = signSha256Ecdsa(keyPair.private, tbsCert)
        val bitStringPayload = ByteArray(signatureBytes.size + 1)
        bitStringPayload[0] = 0x00 // 0 unused bits
        System.arraycopy(signatureBytes, 0, bitStringPayload, 1, signatureBytes.size)
        val sigValueDer = derTag(0x03, bitStringPayload)

        return derTag(0x30, concat(tbsCert, sigAlgDer, sigValueDer))
    }

    private fun signSha256Ecdsa(privateKey: PrivateKey, data: ByteArray): ByteArray {
        val sig = Signature.getInstance("SHA256withECDSA")
        sig.initSign(privateKey, SecureRandom())
        sig.update(data)
        return sig.sign()
    }

    private fun derTag(tag: Int, content: ByteArray): ByteArray {
        val out = ByteArrayOutputStream(content.size + 8)
        out.write(tag and 0xFF)
        val len = content.size
        when {
            len < 0x80 -> out.write(len)
            len <= 0xFF -> {
                out.write(0x81)
                out.write(len)
            }
            len <= 0xFFFF -> {
                out.write(0x82)
                out.write((len ushr 8) and 0xFF)
                out.write(len and 0xFF)
            }
            else -> {
                out.write(0x83)
                out.write((len ushr 16) and 0xFF)
                out.write((len ushr 8) and 0xFF)
                out.write(len and 0xFF)
            }
        }
        out.write(content)
        return out.toByteArray()
    }

    private fun concat(vararg chunks: ByteArray): ByteArray {
        val total = chunks.sumOf { it.size }
        val out = ByteArray(total)
        var pos = 0
        for (c in chunks) {
            System.arraycopy(c, 0, out, pos, c.size)
            pos += c.size
        }
        return out
    }
}
