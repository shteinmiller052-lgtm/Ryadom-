package app.ryadom.core

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class UsernameTest {
    @Test fun query() {
        assertEquals("marti_7", Username.query(" @Marti_7 "))
        for (text in listOf("", "@", "abc", "7marti", "_marti", "Марти", "ma rti", "marti!", "a".repeat(33))) assertNull(Username.query(text), text)
    }

    @Test fun matches() {
        for (text in listOf("", " ", "@", "мар", "МАРТИ ", "marti", "@Marti", "@ti_7", "_7", "ти к")) assertTrue(Username.matches(text, "Марти Котов", "marti_7"), text)
        for (text in listOf("@мар", "@марти", "nina", "@nina", "марти_7")) assertFalse(Username.matches(text, "Марти Котов", "marti_7"), text)
        assertTrue(Username.matches("@", "Дача", ""))
        assertFalse(Username.matches("@dacha", "Дача", ""))
    }

    @Test fun problem() {
        for (name in listOf("", "m", "mar", "marti", "a".repeat(32))) assertNull(Username.problem(name), name)
        for (name in listOf("марти", "7marti", "mar-ti", "a".repeat(33))) assertNotNull(Username.problem(name), name)
    }
}
