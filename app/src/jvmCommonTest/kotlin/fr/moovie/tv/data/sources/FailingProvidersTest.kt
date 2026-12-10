package fr.moovie.tv.data.sources

import fr.moovie.tv.core.sources.usecase.PROVIDER_FAILURE_TTL_MS
import kotlin.test.Test
import kotlin.test.assertEquals

class FailingProvidersTest {

    @Test
    fun `seuls les catalogues en echec repete et recent sont en panne`() {
        val now = PROVIDER_FAILURE_TTL_MS + 10
        val counts = mapOf("mort" to 3, "hoquet" to 1, "ancien" to 4)
        val stamps = mapOf("mort" to now - 5, "hoquet" to now - 5, "ancien" to 0L)
        assertEquals(setOf("mort"), failingProviders(counts, stamps, now))
    }

    @Test
    fun `un compteur sans date n'est pas tenu pour une panne recente`() {
        val now = PROVIDER_FAILURE_TTL_MS * 2
        assertEquals(emptySet(), failingProviders(mapOf("x" to 5), emptyMap(), now))
    }
}
