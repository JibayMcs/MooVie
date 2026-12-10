package fr.moovie.tv.data.sources

import fr.moovie.tv.core.sources.model.EmbedLink
import fr.moovie.tv.core.sources.port.HttpGateway
import fr.moovie.tv.core.sources.port.HttpRequest
import fr.moovie.tv.core.sources.port.HttpResponse
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Domaines uqload acceptés : une liste fermée d'alias observés, pas n'importe quel TLD.
 *
 * Sans réseau. Un domaine accepté déclenche une requête ; un domaine refusé n'en
 * déclenche aucune, et c'est ce qui est vérifié ici.
 */
class UqloadDomainesTest {

    private class Fake : HttpGateway {
        val visites = mutableListOf<String>()
        override suspend fun fetch(request: HttpRequest): HttpResponse? {
            visites += request.url
            return HttpResponse(200, request.url, body = "")
        }
    }

    @Test
    fun `les alias uqload observes sont lus`() = runTest {
        for (tld in listOf("vc", "is", "bz", "cx", "com", "net", "org", "to", "io", "co")) {
            val gw = Fake()
            UqloadExtractor(gw).extract(EmbedLink("https://uqload.$tld/embed-abc123.html", "uqload"))
            assertTrue(gw.visites.isNotEmpty(), "uqload.$tld doit être lu : ${gw.visites}")
        }
    }

    @Test
    fun `un sous-domaine d'un alias connu est lu, comme strm8 sous uqload vc`() = runTest {
        val gw = Fake()
        UqloadExtractor(gw).extract(EmbedLink("https://strm8.uqload.vc/embed-abc123.html", "uqload"))
        assertTrue(gw.visites.isNotEmpty())
    }

    @Test
    fun `un TLD ou un hote etranger sont refuses sans aucune requete`() = runTest {
        val refuses = listOf(
            "https://uqload.evil/embed-abc123.html",
            "https://evil-uqload.vc/embed-abc123.html",
            "https://uqload.evil.com/embed-abc123.html",
        )
        for (url in refuses) {
            val gw = Fake()
            assertNull(UqloadExtractor(gw).extract(EmbedLink(url, "uqload")), url)
            assertTrue(gw.visites.isEmpty(), "$url ne doit déclencher aucune requête : ${gw.visites}")
        }
    }
}
