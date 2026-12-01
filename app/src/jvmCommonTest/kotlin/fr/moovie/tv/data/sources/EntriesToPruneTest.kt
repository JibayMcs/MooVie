package fr.moovie.tv.data.sources

import kotlin.test.Test
import kotlin.test.assertEquals

class EntriesToPruneTest {

    @Test
    fun `sous le plafond rien n'est retire`() {
        assertEquals(emptyList(), entriesToPrune(mapOf("a" to 1L, "b" to 2L), 2))
    }

    @Test
    fun `les plus anciennes partent d'abord`() {
        val out = entriesToPrune(mapOf("a" to 30L, "b" to 10L, "c" to 20L, "d" to 40L), 2)
        assertEquals(listOf("b", "c"), out)
    }

    @Test
    fun `une entree sans date compte pour zero et part la premiere`() {
        val out = entriesToPrune(mapOf("vieille" to 0L, "a" to 5L, "b" to 6L), 2)
        assertEquals(listOf("vieille"), out)
    }
}
