package fr.moovie.tv.data.tmdb

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertSame

class RelativeEpisodeNumbersTest {
    private fun saison(n: Int, vararg eps: Int) =
        SeasonDetails(seasonNumber = n, episodes = eps.map { Episode(episodeNumber = it) })

    @Test
    fun `une saison numerotee en absolu repart a 1`() {
        val r = relativeEpisodeNumbers(saison(2, 62, 63, 64))
        assertEquals(listOf(1, 2, 3), r.episodes.map { it.episodeNumber })
    }

    @Test
    fun `un trou dans la saison est conserve`() {
        val r = relativeEpisodeNumbers(saison(2, 62, 64))
        assertEquals(listOf(1, 3), r.episodes.map { it.episodeNumber })
    }

    @Test
    fun `une saison deja relative ne bouge pas`() {
        val s = saison(1, 1, 2, 3)
        assertSame(s, relativeEpisodeNumbers(s))
    }

    @Test
    fun `les speciaux ne bougent pas`() {
        val s = saison(0, 5, 6)
        assertSame(s, relativeEpisodeNumbers(s))
    }
}
