package app.ryadom.core

import com.sun.net.httpserver.HttpServer
import java.net.InetSocketAddress
import java.nio.file.Files
import kotlin.test.*
import kotlinx.coroutines.runBlocking
import okhttp3.HttpUrl.Companion.toHttpUrl

class GifsTest {
    private val good = "GIF 498×280\nhttps://static2.klipy.com/a/b.webp"

    @Test fun onlyExactMessageIsGif() {
        assertEquals(Gif("https://static2.klipy.com/a/b.webp", 498, 280), Gif.parse(good))
        assertEquals(good, Gif.parse(good)!!.body)
        for (bad in listOf(
            good.replace("static2.klipy.com", "static.klipy.com.evil.ru"), good.replace("static2.klipy.com", "static.klipy.com@evil.ru"), good.replace("static2.klipy.com", "evil.ru\\@static.klipy.com"),
            good.replace("static2.klipy.com", "u:p@static.klipy.com"), good.replace("https", "http"), good.replace(".com/", ".com:8443/"), good.replace(".webp", ".mp4"), good.replace(".webp", ".mp4?x=.webp"), good.replace(".webp", ".mp4#.webp"),
            good.replace("498", "0"), good.replace("498", "4097"), good.replace("498", "12345"), good + "\nещё", good + "\n", " $good", good.replace("×", "x"), good.replace("/a/", "/" + "a".repeat(1100) + "/"),
        )) assertNull(Gif.parse(bad), bad)
    }

    @Test fun strangeAnswersAreSkipped() {
        fun picture(host: String = "static.klipy.com") = """{"webp":{"url":"https://$host/x.webp","width":100,"height":50,"size":1}}"""
        val page = GifBase.read("""{"result":true,"data":{"data":[
            {"slug":"a","title":"Кот","type":"gif","file":{"hd":${picture()},"sm":${picture("static1.klipy.com")}}},
            {"type":"ad","content":"<b>"}, 5, {"type":"gif"}, {"slug":"b","type":"gif","file":{"hd":${picture("evil.ru")}}},
            {"slug":"c","type":"gif","file":{"md":${picture()},"hd":{"jpg":{}}}}],"current_page":1,"per_page":24,"has_next":true}}""")
        assertEquals(listOf("a", "c"), page.gifs.map { it.id })
        assertEquals("https://static1.klipy.com/x.webp", page.gifs[0].small.url)
        assertEquals("https://static.klipy.com/x.webp", page.gifs[0].large.url)
        assertTrue(page.hasNext)
    }

    @Test fun keyNeverGetsIntoErrors() = runBlocking {
        val asked = mutableListOf<String>()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { x ->
            asked += x.requestURI.toString()
            val text = if ("q=" in x.requestURI.toString()) "сломано" else """{"data":{"data":[],"has_next":false}}"""
            if (asked.size == 3) { x.responseHeaders.add("Location", "http://127.0.0.1:1/"); x.sendResponseHeaders(302, -1) } else { x.sendResponseHeaders(200, 0); x.responseBody.write(text.toByteArray()) }
            x.close()
        }
        server.start()
        val base = GifBase(Files.createTempDirectory("gif").toFile(), "http://127.0.0.1:${server.address.port}/".toHttpUrl())
        val key = GifKey("klipy", "TAYNA")
        try {
            assertEquals(0, base.page(key, "", 1).gifs.size)
            assertTrue(asked[0].startsWith("/api/v1/TAYNA/gifs/trending?page=1&per_page=24&locale=ru&content_filter=medium&format_filter=webp"), asked[0])
            val errors = listOf(assertFailsWith<GifsUnavailable> { base.page(key, "кот & пёс", 2) }, assertFailsWith<GifsUnavailable> { base.page(key, "", 1) }).also { server.stop(0) } + assertFailsWith<GifsUnavailable> { base.page(key, "", 1) }
            assertTrue("q=%D0%BA%D0%BE%D1%82%20%26" in asked[1] || "q=%D0%BA%D0%BE%D1%82+%26" in asked[1], asked[1])
            assertEquals(listOf(GifsUnavailable.STRANGE, "Ошибка KLIPY, код 302", GifsUnavailable.NO_LINK), errors.map { it.reason })
            for (e in errors) assertFalse("TAYNA" in e.stackTraceToString() || "127.0.0.1" in e.stackTraceToString(), e.toString())
        } finally { server.stop(0) }
        assertFalse(key.toString().contains("TAYNA"))
    }
}
