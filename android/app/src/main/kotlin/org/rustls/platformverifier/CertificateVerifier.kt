package org.rustls.platformverifier

import android.content.Context
import android.net.http.X509TrustManagerExtensions
import java.security.KeyStore
import java.security.cert.CertPathValidator
import java.security.cert.CertPathValidatorException
import java.security.cert.CertPathValidatorException.BasicReason
import java.security.cert.CertificateException
import java.security.cert.CertificateExpiredException
import java.security.cert.CertificateFactory
import java.security.cert.CertificateNotYetValidException
import java.security.cert.PKIXBuilderParameters
import java.security.cert.PKIXRevocationChecker
import java.security.cert.X509Certificate
import java.util.Date
import java.util.EnumSet
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509TrustManager

/**
 * Проверка сертификата сервера, которую вызывает Matrix SDK (rustls-platform-verifier). Имена и подписи методов заданы его кодом на Rust.
 *
 * Своя вместо готовой библиотеки: та на каждое соединение скачивает по HTTP список отозванных сертификатов, а если список не
 * скачался, объявляет сертификат отозванным. При плохой связи «Рядом» из-за этого не входил бы совсем. Здесь те же правила,
 * что у остальных приложений Android: цепочку проверяет система, а отзыв учитывается, если ответ об отзыве прислал сам сервер.
 * Сертификаты, которые добавлены в телефон вручную, не принимаются. Имя сервера проверяет Rust.
 */
@Suppress("unused")
internal object CertificateVerifier {
    private const val OK = 0
    private const val UNAVAILABLE = 1
    private const val EXPIRED = 2
    private const val UNKNOWN = 3
    private const val REVOKED = 4
    private const val BAD_ENCODING = 5
    private const val BAD_PURPOSE = 6

    private val trust: X509TrustManagerExtensions? by lazy {
        val factory = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()).apply { init(null as KeyStore?) }
        factory.trustManagers.firstNotNullOfOrNull { it as? X509TrustManager }?.let(::X509TrustManagerExtensions)
    }

    @JvmStatic
    @Synchronized
    fun verifyCertificateChain(context: Context, serverName: String, authMethod: String, allowedEkus: Array<String>, ocspResponse: ByteArray?, time: Long, certChain: Array<ByteArray>): VerificationResult {
        val chain = try {
            val factory = CertificateFactory.getInstance("X.509")
            certChain.map { factory.generateCertificate(it.inputStream()) as X509Certificate }
        } catch (e: CertificateException) { return VerificationResult(BAD_ENCODING, "$e") }
        val server = chain.first()
        try {
            server.checkValidity(Date(time))
            if (server.extendedKeyUsage?.none { it in allowedEkus } == true) return VerificationResult(BAD_PURPOSE, "${server.extendedKeyUsage}")
        } catch (e: CertificateExpiredException) { return VerificationResult(EXPIRED, "$e")
        } catch (e: CertificateNotYetValidException) { return VerificationResult(EXPIRED, "$e")
        } catch (e: CertificateException) { return VerificationResult(BAD_PURPOSE, "$e") }

        val trusted = try {
            (trust ?: return VerificationResult(UNAVAILABLE, null)).checkServerTrusted(chain.toTypedArray(), authMethod, serverName)
        } catch (e: CertificateException) { return VerificationResult(UNKNOWN, "$e") }
        return if (ocspResponse != null && isRevoked(trusted, ocspResponse)) VerificationResult(REVOKED, "Сертификат отозван") else VerificationResult(OK, null)
    }

    private fun isRevoked(chain: List<X509Certificate>, response: ByteArray): Boolean = try {
        val validator = CertPathValidator.getInstance("PKIX")
        val checker = (validator.revocationChecker as PKIXRevocationChecker).apply {
            options = EnumSet.of(PKIXRevocationChecker.Option.SOFT_FAIL, PKIXRevocationChecker.Option.ONLY_END_ENTITY, PKIXRevocationChecker.Option.NO_FALLBACK)
            ocspResponses = mapOf(chain.first() to response)
        }
        val roots = KeyStore.getInstance("AndroidCAStore").apply { load(null) }
        validator.validate(CertificateFactory.getInstance("X.509").generateCertPath(chain), PKIXBuilderParameters(roots, null).apply {
            isRevocationEnabled = false
            addCertPathChecker(checker)
        })
        false
    } catch (e: CertPathValidatorException) { e.reason == BasicReason.REVOKED }
}

/** Поля `code` и `message` читает Rust. */
internal class VerificationResult(@JvmField val code: Int, @JvmField val message: String?)
