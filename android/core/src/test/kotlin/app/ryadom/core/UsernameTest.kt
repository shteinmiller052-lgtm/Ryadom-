package app.ryadom.core

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

class UsernameTest {
    @Test fun query() {
        assertEquals("marti_7", Username.query(" @Marti_7 "))
        for (text in listOf("", "@", "abc", "7marti", "_marti", "Марти", "ma rti", "marti!", "a".repeat(33))) assertNull(Username.query(text), text)
    }

    @Test fun problem() {
        for (name in listOf("", "m", "mar", "marti", "a".repeat(32))) assertNull(Username.problem(name), name)
        for (name in listOf("марти", "7marti", "mar-ti", "a".repeat(33))) assertNotNull(Username.problem(name), name)
    }
}
