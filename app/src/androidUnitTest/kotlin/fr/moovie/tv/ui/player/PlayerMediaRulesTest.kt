package fr.moovie.tv.ui.player

import androidx.media3.common.MimeTypes
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Les deux règles que le lecteur Android appliquait de travers : la suite d'un
 * épisode en fin de saison, et les sous-titres perdus au remontage d'un média.
 */
class PlayerMediaRulesTest {

    private val s1e10 = PlaybackId(tmdbId = 42, isTv = true, season = 1, episode = 10)

    @Test
    fun `la suite franchit la frontiere de saison`() {
        // Dernier épisode de la saison 1 : la fiche annonce S2E1, pas S1E11.
        assertEquals(PlaybackId(42, true, 2, 1), episodeSuivant(s1e10, prochaineSaison = 2, prochainEpisode = 1))
    }

    @Test
    fun `la suite dans une saison reprend ce que la fiche annonce`() {
        val s1e3 = s1e10.copy(episode = 3)
        assertEquals(s1e10.copy(episode = 4), episodeSuivant(s1e3, prochaineSaison = 1, prochainEpisode = 4))
    }

    @Test
    fun `pas de suite apres le dernier episode de la serie`() {
        assertNull(episodeSuivant(s1e10, prochaineSaison = 0, prochainEpisode = 0))
        assertNull(episodeSuivant(s1e10, prochaineSaison = 2, prochainEpisode = 0))
    }

    @Test
    fun `pas de suite pour un film ni sans identite`() {
        assertNull(episodeSuivant(PlaybackId(7, isTv = false, season = 0, episode = 0), 1, 2))
        assertNull(episodeSuivant(null, 1, 2))
    }

    @Test
    fun `le remontage garde les sous-titres du flux et le fichier externe`() {
        val annexes = sousTitresAnnexes(
            duFlux = mapOf("fr" to "https://cdn.invalid/fr.srt", "en" to "https://cdn.invalid/en.vtt"),
            fichierExterne = "/cache/subs/recale.srt",
        )
        assertEquals(3, annexes.size)
        assertEquals(
            SousTitreAnnexe("https://cdn.invalid/fr.srt", MimeTypes.APPLICATION_SUBRIP, "fr", local = false),
            annexes[0],
        )
        assertEquals(
            SousTitreAnnexe("https://cdn.invalid/en.vtt", MimeTypes.TEXT_VTT, "en", local = false),
            annexes[1],
        )
        val externe = annexes.last()
        assertTrue(externe.local)
        assertEquals("/cache/subs/recale.srt", externe.source)
        assertEquals(MimeTypes.APPLICATION_SUBRIP, externe.mimeType)
    }

    @Test
    fun `sans fichier externe ni url vide, rien de plus que le flux`() {
        val annexes = sousTitresAnnexes(mapOf("fr" to "", "es" to "https://cdn.invalid/es.vtt"), fichierExterne = null)
        assertEquals(listOf("https://cdn.invalid/es.vtt"), annexes.map { it.source })
        assertTrue(sousTitresAnnexes(emptyMap(), fichierExterne = "  ").isEmpty())
    }

    @Test
    fun `charger un fichier externe garde les sous-titres du flux`() {
        val estExterne = { s: String -> s.startsWith("ext:") }
        val monte = listOf("fr", "en", "ext:ancien")
        assertEquals(listOf("fr", "en", "ext:nouveau"), avecFichierExterne(monte, estExterne, "ext:nouveau"))
        assertEquals(listOf("fr", "en", "ext:nouveau"), avecFichierExterne(listOf("fr", "en"), estExterne, "ext:nouveau"))
    }

    @Test
    fun `retirer le fichier externe laisse ceux du flux`() {
        val estExterne = { s: String -> s.startsWith("ext:") }
        assertEquals(listOf("fr", "en"), avecFichierExterne(listOf("fr", "ext:ancien", "en"), estExterne, null))
    }
}
