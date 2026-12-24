package app.ryadom.core

import java.io.File
import java.io.IOException
import java.nio.file.Files
import kotlin.test.*
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield

class PackShelfTest {
    private val root = Files.createTempDirectory("nabory").toFile()
    private val pictures = mutableMapOf<StickerName, ByteArray>()
    private var loads = 0
    private fun shelf() = PackShelf(File(root, "kept"), File(root, "passing")) { loads++; pictures.getValue(it) }
    private fun pack(n: Int, vararg data: String) = "u-%016x".format(n).let { id ->
        StickerPack(id, "Набор $n", stickers = data.map { text -> PackShelf.idOf(text.toByteArray()).also { pictures[StickerName(id, it)] = text.toByteArray() }.let { StickerPack.Sticker(it) } })
    }

    @AfterTest fun clean() { root.deleteRecursively() }

    @Test fun packsStayOnThePhone() = runBlocking {
        val shelf = shelf()
        val pack = pack(1, "раз", "два")
        val (one, two) = pack.names
        assertEquals("раз", shelf.file(one).readText()) // посмотрели в каталоге
        shelf.update(MyPacks(added = listOf(pack)))
        assertTrue(shelf.file(one).startsWith(File(root, "kept")), "просмотренное не качается второй раз")
        shelf.file(two)
        assertEquals(2, loads)
        // Другой запуск, сети нет.
        val again = PackShelf(File(root, "kept"), File(root, "passing")) { throw IOException() }
        assertEquals(listOf(pack), again.mine.added)
        assertEquals("два", again.file(two).readText())
        again.update(MyPacks())
        assertFailsWith<IOException> { again.file(two) }
        assertFalse(File(root, "kept/${pack.id}").exists())
    }

    @Test fun otherPictureIsRefused() = runBlocking {
        val name = pack(1, "раз").names.single()
        pictures[name] = "подмена".toByteArray()
        val shelf = shelf()
        assertFailsWith<IOException> { shelf.file(name) }
        assertFalse(root.walk().any { it.name.endsWith(".webp") })
        for (bad in listOf(StickerName("kot", "mur"), StickerName("u-..", name.id), StickerName(name.pack, "../x"))) assertFailsWith<IllegalArgumentException>(bad.toString()) { shelf.file(bad) }
    }

    @Test fun nothingIsLeftAfterSignOut() = runBlocking {
        val name = pack(1, "раз").names.single()
        val gate = CompletableDeferred<Unit>()
        val shelf = PackShelf(File(root, "kept"), File(root, "passing")) { gate.await(); pictures.getValue(it) }
        val loading = async { runCatching { shelf.file(name) } }
        yield()
        shelf.wipe()
        gate.complete(Unit)
        assertTrue(loading.await().isFailure)
        assertFalse(root.walk().any { it.isFile })
    }
}
