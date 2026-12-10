package fr.moovie.tv.data.sources

import fr.moovie.tv.core.sources.model.EmbedLink
import kotlinx.coroutines.test.runTest
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Lot B : verdicts des hébergeurs vidoza, darkibox, mivalyo, dsvplay, minochinos et
 * kaydendown, relevés le 09/12/2026 (détail dans [HostersLotB]).
 *
 * Pages et réponses DNS figées dans `jvmCommonTest/resources/<hébergeur>/`. Aucun jeton
 * réel : le défi kaydendown est réécrit avec des valeurs factices. Sans réseau.
 */
class LotBHostersTest {

    private fun fixture(chemin: String): String = File("src/jvmCommonTest/resources/$chemin").readText()

    /** Pages mortes ou verrouillées : le renifleur générique ne doit trouver aucun flux dans aucune. */
    private val pages = mapOf(
        "vidoza/embed_404.html" to "https://vidoza.net/embed-oeqs34dq3z2p.html",
        "vidoza/racine_fermee.html" to "https://vidoza.net/",
        "darkibox/embed_301.html" to "https://darkibox.com/embed-jubgi5zuvj9b.html",
        "darkibox/hydracker_410.html" to "https://hydracker.com/",
        "minochinos/embed_301.html" to "https://minochinos.com/embed/d17vwufsd9ec",
        "callistanise/embed_expire.html" to "https://callistanise.com/embed/d17vwufsd9ec",
        "kaydendown/embed_coquille.html" to "https://kaydendown.lol/e/0wyn7ns6353m",
    )

    @Test
    fun `aucune page morte ou verrouillee ne laisse le renifleur trouver un flux`() {
        for ((chemin, url) in pages) {
            assertNull(PackedJs.findM3u8(fixture(chemin), url), "flux leurre trouve dans $chemin")
        }
    }

    @Test
    fun `vidoza, darkibox, mivalyo et minochinos ne sont revendiques par aucun extracteur`() {
        val liens = listOf(
            "https://vidoza.net/embed-oeqs34dq3z2p.html",
            "https://darkibox.com/embed-jubgi5zuvj9b.html",
            "https://mivalyo.com/embed/dzchd8anta93",
            "https://minochinos.com/embed/d17vwufsd9ec",
        )
        for (url in liens) {
            assertNull(ExtractorRegistry.extractorFor(url)?.hoster, url)
            assertFalse(ExtractorRegistry.canResolve(url), url)
        }
    }

    @Test
    fun `vidoza repond 404 a un embed et affiche la fermeture a la racine`() {
        assertTrue("404 Not Found" in fixture("vidoza/embed_404.html"))
        assertTrue("not currently open to visitors" in fixture("vidoza/racine_fermee.html"))
    }

    @Test
    fun `darkibox redirige vers un site ferme, qui repond 410`() {
        assertTrue("301 Moved Permanently" in fixture("darkibox/embed_301.html"))
        assertTrue("Fermeture définitive" in fixture("darkibox/hydracker_410.html"))
    }

    @Test
    fun `mivalyo n a pas de domaine - le DNS repond NXDOMAIN`() {
        assertTrue("\"Status\":3" in fixture("mivalyo/dns_nxdomain.json"))
    }

    @Test
    fun `minochinos redirige vers un fichier expire ou supprime`() {
        assertTrue("301" in fixture("minochinos/embed_301.html"))
        assertTrue("File is no longer available" in fixture("callistanise/embed_expire.html"))
    }

    @Test
    fun `dsvplay est un alias dood, et son domaine ne repond plus au DNS`() {
        assertEquals("dood", ExtractorRegistry.extractorFor("https://dsvplay.com/e/dsgza9kyjbin")?.hoster)
        assertTrue("\"Status\":2" in fixture("dsvplay/dns_servfail.json"))
    }

    @Test
    fun `kaydendown est un controle d'acces - revendique, et rend null sans requete`() = runTest {
        val url = "https://kaydendown.lol/e/0wyn7ns6353m"
        val extracteur = assertNotNull(ExtractorRegistry.extractorFor(url))
        assertEquals("kaydendown", extracteur.hoster)
        assertNull(extracteur.extract(EmbedLink(url, "kaydendown", "VF")))
        assertEquals("kaydendown", ExtractorRegistry.extractorFor("https://kaydendown.com/e/abc")?.hoster)
    }

    @Test
    fun `kaydendown exige une preuve de travail, et ses codes du relevé sont supprimes`() {
        val defi = fixture("kaydendown/captcha_pow.json")
        assertTrue("pow_difficulty" in defi)
        assertTrue("jeton-factice" in defi, "la fixture ne doit contenir aucun jeton réel")
        assertTrue("video record missing" in fixture("kaydendown/settings_introuvable.json"))
    }
}
