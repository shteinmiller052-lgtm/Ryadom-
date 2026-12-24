package app.ryadom.core

import java.io.File
import kotlin.test.*

class StickersTest {
    private val folder = File("../../stickers")
    private val catalog = StickerCatalog.parse(folder.resolve("catalog.json").readText()).also { StickerCatalog.current = it }

    @Test fun everythingFromCatalogIsInPlace() {
        assertTrue(catalog.packs.isNotEmpty() && catalog.quickReactions.isNotEmpty())
        for (pack in catalog.packs) {
            assertNotNull(catalog.find(StickerName(pack.id, pack.cover)), "обложка ${pack.id}")
            for (s in pack.stickers) {
                for (kind in listOf("json", "webp")) assertTrue(folder.resolve("packs/${pack.id}/${s.id}.$kind").isFile, "${pack.id}/${s.id}.$kind")
                assertEquals(StickerName(pack.id, s.id), StickerName.parse(StickerName(pack.id, s.id).fileName))
            }
        }
        for (e in catalog.emoji.flatMap { it.items }) {
            assertTrue(folder.resolve("emoji/${e.file}.json").isFile, e.file)
            assertTrue(File("../app/src/main/assets/still/${e.file}.webp").isFile, "неподвижный ${e.e} (${e.file})")
            assertEquals(listOf(e.e), BigEmoji.split(e.e), "${e.e} узнаётся")
            assertEquals(e.file, catalog.animation(BigEmoji.plain(e.e)))
        }
        for (e in catalog.quickReactions) assertNotNull(catalog.animation(e), e)
    }

    @Test fun strangeNamesAreNotStickers() {
        for (name in listOf("IMG_1.webp", "ryadom-sticker.kot.mur.png", "ryadom-sticker.kot.mur.webp.exe", "ryadom-sticker.../../x.webp", "ryadom-sticker.kot.МУР.webp", "xryadom-sticker.kot.mur.webp", "ryadom-sticker.kot.mur.webp\n"))
            assertNull(StickerName.parse(name), name)
        assertEquals("Стикер", StickerName("novyy", "nabor").label)
        assertEquals(catalog.find(StickerName("kot", "mur"))!!.emoji + " Стикер", StickerName.parse("ryadom-sticker.kot.mur.webp")!!.label)
    }

    @Test fun bigEmojiAreOnlyEmoji() {
        assertEquals(listOf("❤", "🔥", "👍🏽"), BigEmoji.split(" ❤🔥 👍🏽"))
        for (one in listOf("👨‍👩‍👧‍👦", "🇷🇺", "🏴󠁧󠁢󠁥󠁮󠁧󠁿", "1️⃣", "🤷🏻‍♀️", "☺️", "🫪")) assertEquals(listOf(one), BigEmoji.split(one), one)
        for (text in listOf("", "  ", "Ура 🎉", "🎉!", "123", "❤️❤️❤️❤️", "™", "🇷", "→", "👍\u200D")) assertNull(BigEmoji.split(text), text)
    }

    @Test fun searchByWordsAndEmoji() {
        assertTrue(StickerName("kot", "lapki") in catalog.search("лапки"))
        assertTrue(StickerName("ryadom", "lyublyu") in catalog.search("❤"))
        assertEquals(emptyList(), catalog.search(" "))
    }
}
