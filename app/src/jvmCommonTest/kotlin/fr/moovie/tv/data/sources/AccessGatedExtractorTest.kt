package fr.moovie.tv.data.sources

import fr.moovie.tv.core.sources.model.EmbedLink
import fr.moovie.tv.core.sources.port.HttpGateway
import fr.moovie.tv.core.sources.port.HttpRequest
import fr.moovie.tv.core.sources.port.HttpResponse
import kotlinx.coroutines.test.runTest
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Hébergeurs à contrôle d'accès (filemoon, wishonly) - **sans réseau**, sur des
 * pages figées le 08/12/2026.
 *
 * Ce qui est verrouillé ici : ces pages ne doivent jamais produire un flux, ni par
 * l'extracteur dédié (qui ne demande rien), ni par le renifleur `packed` (qui
 * demande la page et doit rendre null). Un flux leurre ou illisible rendu à leur
 * place se lirait comme une source qui marche, d'où ces tests.
 */
class AccessGatedExtractorTest {

    private class Fake(val route: (HttpRequest) -> HttpResponse?) : HttpGateway {
        override suspend fun fetch(request: HttpRequest): HttpResponse? = route(request)
    }

    private fun fixture(chemin: String): String = File("src/jvmCommonTest/resources/$chemin").readText()

    private val coquilleFilemoon = fixture("filemoon/embed_coquille_spa.html")
    private val restreintWishonly = fixture("wishonly/embed_restreint.html")
    private val expireWishonly = fixture("wishonly/embed_expire.html")

    private val urlFilemoon = "https://filemoon.sx/e/0qx52c6jonaq"
    private val urlWishonly = "https://wishonly.site/e/eq4ua26o5c0c"

    @Test
    fun `les fixtures tiennent ce qu'on dit d'elles`() {
        // Garde-fou : si une fixture ne contient plus ce qui la caractérise, le test
        // suivant ne prouve plus rien.
        assertFalse("m3u8" in coquilleFilemoon, "la coquille filemoon ne doit contenir aucune URL HLS")
        assertTrue("Video embed restricted for this domain" in restreintWishonly)
        assertTrue("File is no longer available" in expireWishonly)
    }

    @Test
    fun `revendique filemoon et wishonly, y compris les miroirs de TLD`() {
        assertTrue(AccessGatedExtractor.FILEMOON.canHandle(urlFilemoon))
        assertTrue(AccessGatedExtractor.FILEMOON.canHandle("https://filemoon.to/e/abc"))
        assertTrue(AccessGatedExtractor.WISHONLY.canHandle(urlWishonly))
    }

    @Test
    fun `ne revendique pas un domaine qui ne fait que contenir le nom`() {
        assertFalse(AccessGatedExtractor.FILEMOON.canHandle("https://notfilemoon.sx/e/abc"))
        assertFalse(AccessGatedExtractor.FILEMOON.canHandle("https://filemoon.sx.example.com/e/abc"))
        assertFalse(AccessGatedExtractor.WISHONLY.canHandle("https://voe.sx/e/abc"))
    }

    @Test
    fun `l'extracteur dedie rend null, sans passerelle reseau a interroger`() = runTest {
        // Aucune passerelle injectée : la classe ne peut pas demander de page.
        assertNull(AccessGatedExtractor.FILEMOON.extract(EmbedLink(urlFilemoon, "filemoon", "VF")))
        assertNull(AccessGatedExtractor.WISHONLY.extract(EmbedLink(urlWishonly, "wishonly", "VF")))
    }

    @Test
    fun `le renifleur packed ne tire aucun flux de la coquille filemoon`() = runTest {
        val gw = Fake { r -> HttpResponse(200, r.url, body = coquilleFilemoon) }

        assertNull(PackedJs.findM3u8(coquilleFilemoon, urlFilemoon))
        assertNull(PackedM3u8Extractor(gw).extract(EmbedLink(urlFilemoon, "filemoon", "VF")))
    }

    @Test
    fun `le renifleur packed ne tire aucun flux des pages wishonly restreinte ou expiree`() = runTest {
        for (page in listOf(restreintWishonly, expireWishonly)) {
            val gw = Fake { r -> HttpResponse(200, r.url, body = page) }
            assertNull(PackedJs.findM3u8(page, urlWishonly))
            assertNull(PackedM3u8Extractor(gw).extract(EmbedLink(urlWishonly, "wishonly", "VF")))
        }
    }

    @Test
    fun `la registry route filemoon et wishonly vers leur extracteur dedie`() {
        assertEquals("filemoon", ExtractorRegistry.extractorFor(urlFilemoon)?.hoster)
        assertEquals("wishonly", ExtractorRegistry.extractorFor(urlWishonly)?.hoster)
    }
}
