package fr.moovie.tv.data.sources

import fr.moovie.tv.core.sources.model.EmbedLink
import fr.moovie.tv.core.sources.port.HttpGateway
import fr.moovie.tv.core.sources.port.HttpRequest
import fr.moovie.tv.core.sources.port.HttpResponse
import kotlinx.coroutines.test.runTest
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Pages VOE réelles relevées le 01/12/2026 (fixtures dans `resources/voe`), sans réseau.
 *
 * Diagnostic : les liens « qui échouent » (`voe.sx/e/afewkkhmqf3b`, les 20 liens
 * `caseyseemavoid.com` de wiflix) répondent 404 avec une page de ~119 Ko, identique
 * pour un identifiant inventé : vidéos supprimées, pas un défi. Un lien vivant du même
 * alias (`vacygkovll5w`) se décode avec la table du bundle, sans AES (Movix n'en
 * emploie pas pour VOE).
 */
class VoeLiveFixtureTest {

    private fun res(name: String) = File("src/jvmCommonTest/resources/voe/$name").readText()

    private class Gateway(val routes: Map<String, HttpResponse>) : HttpGateway {
        val visited = mutableListOf<String>()
        override suspend fun fetch(request: HttpRequest): HttpResponse? {
            visited += request.url
            return routes[request.url]
        }
    }

    @Test
    fun `une page vivante se résout avec la table du bundle`() = runTest {
        val page = "https://alias.example/e/vacygkovll5w"
        val gw = Gateway(
            mapOf(
                page to HttpResponse(200, page, body = res("live_page.html")),
                "https://alias.example/js/loader.a40897e.js" to
                    HttpResponse(200, "https://alias.example/js/loader.a40897e.js", body = res("loader_markers.js")),
            ),
        )
        val stream = VoeExtractor(gw).extract(EmbedLink(page, "voe"))
        assertNotNull(stream)
        assertTrue(stream.url.contains(".m3u8"), stream.url)
    }

    @Test
    fun `un vrai 404 rend null immédiatement`() = runTest {
        val page = "https://caseyseemavoid.com/e/0abbSwnwGEJC"
        val gw = Gateway(mapOf(page to HttpResponse(404, page, body = res("not_found_404.html"))))
        assertNull(VoeExtractor(gw).extract(EmbedLink(page, "voe")))
        assertEquals(1, gw.visited.size)
    }

    @Test
    fun `un 404 portant un saut JS n'est pas suivi`() = runTest {
        val page = "https://caseyseemavoid.com/e/x"
        val gw = Gateway(
            mapOf(page to HttpResponse(404, page, body = "<script>window.location.href='https://ailleurs.example/e/x'</script>")),
        )
        assertNull(VoeExtractor(gw).extract(EmbedLink(page, "voe")))
        assertEquals(listOf(page), gw.visited)
    }
}
