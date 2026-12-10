package fr.moovie.tv.data.sources

import fr.moovie.tv.core.sources.model.EmbedLink
import kotlinx.coroutines.test.runTest
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Hébergeurs que l'application ne lit pas, et qui doivent le rester sans bruit.
 *
 * - listeamed : revendiqué par un contrôle d'accès, qui rend null sans requête ;
 * - vidoza, darkibox, mivalyo, vidhide : **aucun** extracteur ne les revendique. C'est
 *   la décision documentée dans ExtractorRegistry ; ce test la rend vérifiable. Si
 *   l'un d'eux reçoit un extracteur, il faut retirer sa ligne d'ici en même temps.
 *
 * Sans réseau.
 */
class HosterNonLusTest {

    private fun fixture(chemin: String): String = File("src/jvmCommonTest/resources/$chemin").readText()

    private val defiListeamed = fixture("listeamed/defi_redirection.html")
    private val urlListeamed = "https://listeamed.net/e/b4ZJx2ma6aA52P3"

    @Test
    fun `la fixture listeamed est bien la page de redirection vers le defi`() {
        assertTrue("window.location.replace" in defiListeamed)
        assertTrue("js=" in defiListeamed)
    }

    @Test
    fun `listeamed est revendique par son controle d'acces, qui rend null sans requete`() = runTest {
        assertEquals("listeamed", ExtractorRegistry.extractorFor(urlListeamed)?.hoster)
        assertNull(AccessGatedExtractor.LISTEAMED.extract(EmbedLink(urlListeamed, "listeamed", "VF")))
    }

    @Test
    fun `le renifleur packed ne tire aucun flux de la page de defi listeamed`() {
        assertNull(PackedJs.findM3u8(defiListeamed, urlListeamed))
    }

    @Test
    fun `vidoza, darkibox, mivalyo et vidhide ne sont revendiques par aucun extracteur`() {
        val nonLus = mapOf(
            "vidoza" to "https://vidoza.net/embed-oeqs34dq3z2p.html",
            "darkibox" to "https://darkibox.com/embed-jubgi5zuvj9b.html",
            "mivalyo" to "https://mivalyo.com/embed/dzchd8anta93",
            "vidhide" to "https://vidhide.com/e/abc123",
            "vidhideplus" to "https://vidhideplus.com/e/abc123",
        )
        for ((nom, url) in nonLus) {
            val revendique = ExtractorRegistry.extractorFor(url)?.hoster
            assertNull(revendique, "$nom ne doit être revendiqué par aucun extracteur (trouvé : $revendique)")
            assertFalse(ExtractorRegistry.canResolve(url), nom)
        }
    }
}
