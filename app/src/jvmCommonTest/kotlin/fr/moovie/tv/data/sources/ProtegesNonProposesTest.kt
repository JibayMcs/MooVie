package fr.moovie.tv.data.sources

import fr.moovie.tv.core.sources.model.EmbedLink
import fr.moovie.tv.core.sources.usecase.keepSupportedHosters
import java.util.Base64
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * Hébergeurs protégés par un contrôle d'accès : **revendiqués pour la sonde** (qui les
 * classe en « échec documenté »), mais **jamais proposés** à l'utilisateur, parce qu'ils
 * échoueraient à coup sûr. Sans réseau.
 */
class ProtegesNonProposesTest {

    private val proteges = listOf(
        "filemoon" to "https://filemoon.sx/e/fakecode01",
        "wishonly" to "https://wishonly.site/e/fakecode01",
        "listeamed" to "https://listeamed.net/e/fakecode01",
        "bysebuho" to "https://bysebuho.com/e/fakecode01",
        "kaydendown" to "https://kaydendown.lol/e/fakecode01",
    )

    @Test
    fun `un hebergeur protege reste classe par la sonde mais n'est ni resolvable ni propose`() {
        for ((nom, url) in proteges) {
            assertNotNull(ExtractorRegistry.extractorFor(url), "$nom doit rester revendiqué pour la sonde")
            assertFalse(ExtractorRegistry.canResolve(url), "$nom ne doit pas être résolvable")
            assertTrue(
                keepSupportedHosters(listOf(EmbedLink(url, nom, "VF"))).isEmpty(),
                "$nom ne doit pas être proposé",
            )
        }
    }

    @Test
    fun `turboembed n'est pas propose, faute de revendication`() {
        val url = "https://turboembed.com/fakeslug"
        assertFalse(ExtractorRegistry.canResolve(url))
    }

    @Test
    fun `un lecteur coflix classe par la sonde n'est pas retenu par le catalogue`() {
        // Tous les ids vivants relevés aboutissent à turboembed : le lecteur n'est pas proposé.
        val lecteur = "https://mhd.seekplayer.me/#abc123"
        assertEquals("coflix", ExtractorRegistry.extractorFor(lecteur)?.hoster)
        assertFalse(ExtractorRegistry.canResolve(lecteur))
        assertTrue(CoflixProvider.linksOf(pageAvec(lecteur)).isEmpty())
    }

    @Test
    fun `un lien protege servi par coflix n'est pas retenu`() {
        for ((_, url) in proteges) {
            assertTrue(CoflixProvider.linksOf(pageAvec(url)).isEmpty(), url)
        }
    }

    @Test
    fun `controle positif un hebergeur lisible traverse le meme chemin`() {
        // Sans ce témoin, les tests ci-dessus pourraient passer si la page n'était jamais lue.
        val voe = "https://voe.sx/e/o8wbdtbxzp2g"
        assertTrue(ExtractorRegistry.canResolve(voe))
        assertEquals(1, CoflixProvider.linksOf(pageAvec(voe)).size)
    }

    /** Une fiche coflix minimale : un seul élément de visionnage, dont l'URL est en base64. */
    private fun pageAvec(url: String): String {
        val b64 = Base64.getEncoder().encodeToString(url.toByteArray())
        return """<li onclick="showVideo('$b64', '2')"><span>x</span><p>French - Server</p></li>"""
    }
}
