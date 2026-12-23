package app.ryadom.core

import java.math.BigInteger
import java.net.URI
import java.net.URLDecoder
import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.PrivateKey
import java.security.Signature
import java.security.interfaces.ECPublicKey
import java.security.spec.ECGenParameterSpec
import java.security.spec.PKCS8EncodedKeySpec
import java.util.Base64
import kotlinx.serialization.Serializable

/** Приглашение из ссылки `https://chat.example.ru/i#t=…` или `ryadom://invite?s=…&t=…`. */
data class InviteLink(val server: String, val token: String) {
    companion object {
        private val tokenFormat = Regex("[a-z0-9]{32}")

        fun parse(text: String): InviteLink? {
            val uri = runCatching { URI(text.trim()) }.getOrNull() ?: return null
            val scheme = uri.scheme?.lowercase() ?: return null
            val host = uri.host
            val server: String
            val fields: Map<String, String>
            if (scheme == "ryadom" && host == "invite") {
                fields = fields(uri.rawQuery)
                val target = fields["s"].orEmpty()
                // Только имя сервера: ни пути, ни учётных данных, иначе ссылка могла бы увести в другое место.
                val check = runCatching { URI("https://$target") }.getOrNull()
                if (target.isEmpty() || check?.host == null || check.rawAuthority != target || !check.rawPath.isNullOrEmpty() || check.rawUserInfo != null) return null
                server = "https://$target"
            } else if ((scheme == "https" || scheme == "http" && host?.endsWith(".test") == true) && uri.path == "/i") {
                // Без TLS приложение работает только с тестовым стендом на зарезервированном домене `.test`.
                if (host == null || uri.rawUserInfo != null) return null
                fields = fields(uri.rawFragment)
                server = "$scheme://$host" + if (uri.port > 0) ":${uri.port}" else ""
            } else {
                return null
            }
            val token = fields["t"] ?: return null
            return if (tokenFormat.matches(token)) InviteLink(server, token) else null
        }

        private fun fields(raw: String?): Map<String, String> = raw.orEmpty().split("&").mapNotNull {
            val parts = it.split("=", limit = 2)
            if (parts.size == 2) parts[0] to runCatching { URLDecoder.decode(parts[1], "UTF-8") }.getOrDefault("") else null
        }.toMap()
    }
}

/** Шесть цифр, которые человек и администратор сверяют голосом. Каждый телефон считает их сам из ключа устройства. */
object PairingCode {
    fun make(claimId: String, publicKey: ByteArray): String {
        val digest = MessageDigest.getInstance("SHA-256").digest("ryadom-pairing\n$claimId\n".toByteArray() + publicKey)
        val number = digest.take(4).fold(0L) { n, b -> n shl 8 or (b.toLong() and 0xff) } % 1_000_000
        val digits = number.toString().padStart(6, '0')
        return digits.take(3) + " " + digits.takeLast(3)
    }
}

/** Ключ телефона на время регистрации: P-256, как на iPhone. */
class DeviceKey private constructor(private val secret: PrivateKey, val publicKey: ByteArray) {
    fun export(): String = base64(secret.encoded) + "." + base64(publicKey)

    internal fun sign(claimId: String, action: String, seconds: Long = System.currentTimeMillis() / 1000): SignedRequest {
        val signature = Signature.getInstance("SHA256withECDSA").run {
            initSign(secret)
            update("ryadom-claim\n$claimId\n$action\n$seconds".toByteArray())
            sign()
        }
        return SignedRequest(seconds, base64(signature))
    }

    companion object {
        fun generate(): DeviceKey {
            val pair = KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp256r1")) }.generateKeyPair()
            val point = (pair.public as ECPublicKey).w
            return DeviceKey(pair.private, byteArrayOf(4) + fixed(point.affineX) + fixed(point.affineY))
        }

        fun import(text: String): DeviceKey? = runCatching {
            val (secret, public) = text.split(".").map { Base64.getDecoder().decode(it) }
            DeviceKey(KeyFactory.getInstance("EC").generatePrivate(PKCS8EncodedKeySpec(secret)), public)
        }.getOrNull()

        /** Координата ровно в 32 байта: BigInteger убирает ведущие нули и добавляет знак. */
        private fun fixed(n: BigInteger): ByteArray {
            val raw = n.toByteArray()
            return if (raw.size >= 32) raw.copyOfRange(raw.size - 32, raw.size) else ByteArray(32 - raw.size) + raw
        }

        internal fun base64(data: ByteArray): String = Base64.getEncoder().encodeToString(data)
    }
}

@Serializable
internal data class SignedRequest(val timestamp: Long, val signature: String)
