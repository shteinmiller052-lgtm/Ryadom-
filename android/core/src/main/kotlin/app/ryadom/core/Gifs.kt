package app.ryadom.core

import java.io.File
import java.io.IOException
import java.net.URI
import java.time.Duration
import kotlin.coroutines.resume
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import okhttp3.Cache
import okhttp3.Call
import okhttp3.Callback
import okhttp3.CookieJar
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response

/**
 * Гифка в чате: зашифрованный текст с размерами и ссылкой на картинку, вид общий с iPhone. Старые версии показывают ссылку.
 * Картинку телефон берёт прямо у KLIPY, поэтому чужой адрес не годится: его владелец узнал бы IP получателя.
 */
data class Gif(val url: String, val width: Int, val height: Int) {
    val body get() = "GIF $width×$height\n$url"
    val ratio get() = width.toFloat() / height

    companion object {
        private val shape = Regex("GIF ([1-9][0-9]{0,3})×([1-9][0-9]{0,3})\\n(https://\\S+)")
        private val hosts = setOf("static.klipy.com", "static1.klipy.com", "static2.klipy.com")

        fun of(url: String, width: Int, height: Int): Gif? = if (width in 1..4096 && height in 1..4096 && isTrusted(url)) Gif(url, width, height) else null
        fun parse(text: String): Gif? = shape.matchEntire(text)?.destructured?.let { (w, h, url) -> of(url, w.toInt(), h.toInt()) }

        private fun isTrusted(url: String): Boolean {
            if (url.length > 1024) return false
            val it = try { URI(url) } catch (_: Exception) { return false }
            return it.scheme == "https" && it.rawAuthority in hosts && it.rawPath.orEmpty().endsWith(".webp")
        }
    }
}

/** База гифок и ключ к ней. Ключ нигде не записывается: он стоит внутри адреса запроса. */
@Serializable class GifKey(val provider: String, val key: String)

/** Гифка из поиска: маленькая для сетки и большая для чата. */
class FoundGif(val id: String, val title: String, val small: Gif, val large: Gif)
class GifPage(val gifs: List<FoundGif>, val hasNext: Boolean)

/** Причина названа своими словами: в чужой ошибке мог бы оказаться адрес с ключом. */
class GifsUnavailable(val reason: String, val code: Int = 0) : IOException("База гифок сейчас недоступна ($reason)") {
    companion object {
        const val NO_LINK = "Нет связи с KLIPY"
        const val STRANGE = "Непонятный ответ KLIPY"
        fun of(code: Int) = GifsUnavailable(when (code) {
            401, 403 -> "KLIPY не принимает ключ, код $code"
            429 -> "Запросы на этот час закончились, код $code"
            else -> "Ошибка KLIPY, код $code"
        }, code)
    }
}

/** Запросы к KLIPY идут прямо с телефона, посредника их правила не разрешают. Наш вход и cookie туда не попадают. */
class GifBase(cache: File, private val api: HttpUrl = "https://api.klipy.com/".toHttpUrl()) {
    private val open = OkHttpClient.Builder().followRedirects(false).followSslRedirects(false).cookieJar(CookieJar.NO_COOKIES)
        .connectTimeout(Duration.ofSeconds(15)).readTimeout(Duration.ofSeconds(20)).build()
    private val pictures = open.newBuilder().cache(Cache(cache, 64L shl 20)).build()

    /** Без запроса приходит популярное. Порядок и состав менять нельзя, непонятное пропускается. */
    suspend fun page(key: GifKey, query: String, page: Int): GifPage {
        val url = api.newBuilder().addPathSegments("api/v1").addPathSegment(key.key).addPathSegments(if (query.isEmpty()) "gifs/trending" else "gifs/search")
            .apply { if (query.isNotEmpty()) addQueryParameter("q", query) }
            .addQueryParameter("page", "$page").addQueryParameter("per_page", "24").addQueryParameter("locale", "ru").addQueryParameter("content_filter", "medium").addQueryParameter("format_filter", "webp,jpg").build()
        val text = load(open, url, 4 shl 20).decodeToString()
        return try { read(text) } catch (_: Exception) { throw GifsUnavailable(GifsUnavailable.STRANGE) }
    }

    suspend fun picture(gif: Gif): ByteArray = load(pictures, gif.url.toHttpUrl(), 16 shl 20)

    private suspend fun load(client: OkHttpClient, url: HttpUrl, limit: Int): ByteArray = suspendCancellableCoroutine { c ->
        val call = client.newCall(Request.Builder().url(url).build())
        c.invokeOnCancellation { call.cancel() }
        call.enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) { if (c.isActive) c.resumeWith(Result.failure(GifsUnavailable(GifsUnavailable.NO_LINK))) }
            override fun onResponse(call: Call, response: Response) {
                val result = try {
                    response.use {
                        if (it.code != 200) throw GifsUnavailable.of(it.code)
                        val source = it.body.source()
                        if (source.request(limit + 1L)) throw GifsUnavailable("Слишком большой ответ KLIPY")
                        source.readByteArray()
                    }
                } catch (e: GifsUnavailable) { if (c.isActive) c.resumeWith(Result.failure(e)); return } catch (_: Exception) { if (c.isActive) c.resumeWith(Result.failure(GifsUnavailable(GifsUnavailable.NO_LINK))); return }
                if (c.isActive) c.resume(result)
            }
        })
    }

    companion object {
        internal fun read(text: String): GifPage {
            val data = Json.parseToJsonElement(text).obj("data") ?: error("data")
            val gifs = (data["data"] as? JsonArray ?: error("list")).mapNotNull { item ->
                if (item !is JsonObject || item.text("type") != "gif") return@mapNotNull null
                val file = item.obj("file") ?: return@mapNotNull null
                fun pick(vararg sizes: String) = sizes.firstNotNullOfOrNull { size ->
                    file.obj(size)?.obj("webp")?.let { Gif.of(it.text("url").orEmpty(), (it["width"] as? JsonPrimitive)?.intOrNull ?: 0, (it["height"] as? JsonPrimitive)?.intOrNull ?: 0) }
                }
                val large = pick("hd", "md", "sm") ?: return@mapNotNull null
                FoundGif(item.text("slug") ?: large.url, item.text("title").orEmpty(), pick("sm", "xs", "md", "hd") ?: large, large)
            }
            return GifPage(gifs, (data["has_next"] as? JsonPrimitive)?.booleanOrNull == true)
        }
        private fun kotlinx.serialization.json.JsonElement.obj(name: String) = (this as? JsonObject)?.get(name) as? JsonObject
        private fun JsonObject.text(name: String) = (this[name] as? JsonPrimitive)?.contentOrNull
    }
}
