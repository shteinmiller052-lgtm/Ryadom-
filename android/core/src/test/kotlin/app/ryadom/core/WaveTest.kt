package app.ryadom.core

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class WaveTest {
    @Test fun levelFollowsLoudness() {
        assertEquals(0f, Wave.level(0))
        assertEquals(1f, Wave.level(32767))
        assertEquals(0f, Wave.level(1)) // тише порога
        assertTrue(Wave.level(3000) in .5f..<.6f)
        assertEquals(1f, Wave.level(40000))
    }

    @Test fun longWaveKeepsPeaks() {
        val levels = List(1000) { if (it == 555) 1f else .2f }
        val wave = Wave.fit(levels, Wave.SIZE)
        assertEquals(100, wave.size)
        assertEquals(1f, wave[55])
        assertEquals(99, wave.count { it == .2f })
    }

    @Test fun shortWaveIsStretched() {
        assertEquals(listOf(.1f, .1f, .5f, .5f), Wave.fit(listOf(.1f, .5f), 4))
        assertEquals(emptyList(), Wave.fit(emptyList(), 10))
    }

    @Test fun shownWaveSurvivesForeignValues() {
        assertEquals(listOf(.5f, 1f), Wave.shown(listOf(512f, 1024f), 2))
        assertEquals(listOf(0f, 0f, 0f), Wave.shown(emptyList(), 3))
        assertEquals(listOf(0f, 0f), Wave.shown(listOf(0f, 0f), 2))
        assertEquals(listOf(0f, 0f, 1f), Wave.shown(listOf(Float.NaN, -4f, 2f), 3))
        assertEquals(emptyList(), Wave.shown(listOf(1f), 0))
    }
}
