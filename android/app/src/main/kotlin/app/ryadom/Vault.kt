package app.ryadom

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import app.ryadom.matrix.SessionStore
import app.ryadom.matrix.StoredSession
import java.io.File
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import kotlinx.serialization.KSerializer
import kotlinx.serialization.json.Json

/**
 * Секреты и личные данные на диске. Ключ AES лежит в Android Keystore и не покидает телефон,
 * сами файлы не попадают в резервные копии.
 */
class Vault(context: Context) : SessionStore {
    /** Базы переписки и файлы хранилища. */
    val root: File = File(context.noBackupFilesDir, "ryadom").apply { mkdirs() }
    private val json = Json { ignoreUnknownKeys = true }
    private var session: StoredSession? = null

    private val key: SecretKey by lazy {
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (store.getKey(ALIAS, null) as? SecretKey) ?: KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").run {
            init(KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM).setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).setKeySize(256).build())
            generateKey()
        }
    }

    private fun file(name: String) = File(root, "$name.bin")
    fun has(name: String) = file(name).exists()

    @Synchronized
    fun <T> write(name: String, format: KSerializer<T>, value: T) {
        val cipher = Cipher.getInstance(MODE).apply { init(Cipher.ENCRYPT_MODE, key); updateAAD(name.toByteArray()) }
        val sealed = cipher.iv + cipher.doFinal(json.encodeToString(format, value).toByteArray())
        val next = File(root, "$name.new")
        next.writeBytes(sealed)
        check(next.renameTo(file(name))) { "Не удалось сохранить данные на телефоне." }
    }

    @Synchronized
    fun <T> read(name: String, format: KSerializer<T>): T? {
        if (!has(name)) return null
        // Keystore на некоторых телефонах отвечает не с первого раза, особенно сразу после загрузки.
        repeat(3) { attempt ->
            runCatching {
                val sealed = file(name).readBytes()
                val cipher = Cipher.getInstance(MODE).apply {
                    init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, sealed, 0, IV))
                    updateAAD(name.toByteArray())
                }
                return json.decodeFromString(format, String(cipher.doFinal(sealed, IV, sealed.size - IV)))
            }
            Thread.sleep(100L * (attempt + 1))
        }
        return null
    }

    @Synchronized fun delete(name: String) { file(name).delete() }

    /** Удаляет всё: переписку, ключи, историю звонков. */
    @Synchronized
    fun wipe() {
        session = null
        root.listFiles()?.forEach { it.deleteRecursively() }
    }

    @Synchronized override fun load(): StoredSession? = session ?: read("session", StoredSession.serializer()).also { session = it }
    @Synchronized override fun save(session: StoredSession) { write("session", StoredSession.serializer(), session); this.session = session }

    private companion object {
        const val ALIAS = "ryadom"
        const val MODE = "AES/GCM/NoPadding"
        const val IV = 12
    }
}
