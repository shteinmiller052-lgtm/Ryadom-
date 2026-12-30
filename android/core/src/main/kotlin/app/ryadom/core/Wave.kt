package app.ryadom.core

import kotlin.math.log10

/** Волна голосового сообщения: громкость от 0 до 1 через равные промежутки. */
object Wave {
    /** Столько значений уходит вместе с сообщением. */
    const val SIZE = 100
    private const val QUIET = 50f

    /** Громкость по самому сильному отсчёту микрофона (0…32767). Слух меряет громкость в децибелах, поэтому и шкала такая. */
    fun level(amplitude: Int): Float = if (amplitude <= 0) 0f else (1f + 20f * log10(amplitude / 32767f) / QUIET).coerceIn(0f, 1f)

    /** Приводит волну к нужному числу столбиков. Лишнее сжимается по самому громкому месту, короткая волна растягивается. */
    fun fit(levels: List<Float>, count: Int): List<Float> = if (levels.isEmpty() || count <= 0) emptyList() else List(count) { i ->
        val from = (i.toLong() * levels.size / count).toInt()
        val to = ((i + 1L) * levels.size / count).toInt().coerceAtLeast(from + 1)
        levels.subList(from, to).max()
    }

    /** Волна для показа: самое громкое место всегда во всю высоту. Чужие значения бывают в любой шкале. */
    fun shown(levels: List<Float>, count: Int): List<Float> {
        val clean = levels.map { if (it.isFinite() && it > 0f) it else 0f }
        val top = clean.maxOrNull() ?: 0f
        return if (top <= 0f) List(count.coerceAtLeast(0)) { 0f } else fit(clean, count).map { it / top }
    }
}
