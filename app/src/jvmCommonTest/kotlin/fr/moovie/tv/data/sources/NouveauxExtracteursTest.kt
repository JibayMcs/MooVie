package fr.moovie.tv.data.sources

import fr.moovie.tv.core.sources.model.EmbedLink
import fr.moovie.tv.core.sources.port.HttpGateway
import fr.moovie.tv.core.sources.port.HttpMethod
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
 * Veev, vidara, vidmoly : pages et réponses relevées en réel le 01/12/2026
 * (liens frais de api.movix.men), rejouées sans réseau.
 */
class NouveauxExtracteursTest {

    private fun res(name: String) = File("src/jvmCommonTest/resources/$name").readText()

    private class Fake(val route: (HttpRequest) -> HttpResponse?) : HttpGateway {
        val requests = mutableListOf<HttpRequest>()
        override suspend fun fetch(request: HttpRequest): HttpResponse? {
            requests += request
            return route(request)
        }
    }

    // --- veev ---------------------------------------------------------------

    @Test
    fun `veev decode le defi puis l'url de la reponse dl`() = runTest {
        val gw = Fake { r ->
            if ("/dl?" in r.url) HttpResponse(200, r.url, body = res("veev/dl.json"))
            else HttpResponse(200, r.url, body = res("veev/embed.html"))
        }
        val s = VeevExtractor(gw).extract(EmbedLink("https://veev.to/e/y4yg7fm57fyt", "veev", "VF"))!!
        assertTrue(s.url.startsWith("http"), s.url)
        assertEquals("VF", s.language)
        assertEquals("https://veev.to/", s.headers["Referer"])
        val dl = gw.requests.first { "/dl?" in it.url }
        assertTrue("file_code=y4yg7fm57fyt" in dl.url && "op=player_api" in dl.url, dl.url)
    }

    @Test
    fun `veev rend null sur un fichier supprime`() = runTest {
        val gw = Fake { r ->
            if ("/dl?" in r.url) HttpResponse(200, r.url, body = """{"status":"success","file":{"file_status":"ERROR"}}""")
            else HttpResponse(200, r.url, body = res("veev/embed.html"))
        }
        assertNull(VeevExtractor(gw).extract(EmbedLink("https://veev.to/e/y4yg7fm57fyt", "veev")))
    }

    @Test
    fun `veev rend null sans defi dans la page`() = runTest {
        val gw = Fake { r -> HttpResponse(200, r.url, body = "<html>rien</html>") }
        assertNull(VeevExtractor(gw).extract(EmbedLink("https://veev.to/e/abc", "veev")))
    }

    @Test
    fun `veev passe avant dood et doods to ne va plus a dood`() {
        val veev = VeevExtractor { null }
        for (h in listOf("veev.to", "poophq.com", "doods.to", "doods.pro")) {
            assertTrue(veev.canHandle("https://$h/e/abc"), h)
        }
        assertFalse(veev.canHandle("https://playmogo.com/e/abc"))
        assertEquals("veev", ExtractorRegistry.extractorFor("https://doods.to/e/abc")?.hoster)
    }

    // --- vidara -------------------------------------------------------------

    @Test
    fun `vidara poste le filecode et rend le master`() = runTest {
        val gw = Fake { r -> HttpResponse(200, r.url, body = res("vidara/stream.json")) }
        val s = VidaraExtractor(gw).extract(EmbedLink("https://vidara.to/e/0VfkFU5NylwVU", "vidara", "VF"))!!
        assertTrue(s.url.startsWith("https://s7-s1001604.97bf1.com/hls/") && "master.m3u8?token=" in s.url)
        val req = gw.requests.single()
        assertEquals(HttpMethod.POST, req.method)
        assertEquals("https://vidara.to/api/stream", req.url)
        assertEquals("""{"filecode":"0VfkFU5NylwVU","device":"web"}""", req.json)
    }

    @Test
    fun `vidara rend null quand le fichier n'existe plus`() = runTest {
        val gw = Fake { r -> HttpResponse(200, r.url, body = """{"streaming_url":null}""") }
        assertNull(VidaraExtractor(gw).extract(EmbedLink("https://vidara.to/e/abc", "vidara")))
    }

    // --- vidmoly ------------------------------------------------------------

    @Test
    fun `vidmoly lit la source jwplayer et suit le domaine servi`() = runTest {
        val gw = Fake { HttpResponse(200, "https://vidmoly.org/embed-2mp7gnh5e36n.html", body = res("vidmoly/embed.html")) }
        val s = VidmolyExtractor(gw).extract(EmbedLink("https://vidmoly.me/embed-2mp7gnh5e36n.html", "vidmoly", "VF"))!!
        assertTrue(s.url.contains("/master.m3u8?t="), s.url)
        assertEquals("https://vidmoly.org/", s.headers["Referer"])
    }

    @Test
    fun `vidmoly ignore un m3u8 leurre hors de la configuration du lecteur`() = runTest {
        // Pas de `sources: [{file}]` : seul un m3u8 publicitaire traîne dans la page.
        val html = """<html><script>var pub = "https://ads.example/troll/master.m3u8?x=1";
            var autre = 'https://cdn.example/other/playlist.m3u8';</script></html>"""
        val gw = Fake { r -> HttpResponse(200, r.url, body = html) }
        assertNull(VidmolyExtractor(gw).extract(EmbedLink("https://vidmoly.net/embed-b.html", "vidmoly")))
    }

    @Test
    fun `vidmoly rend null si la configuration pointe un leurre`() = runTest {
        val gw = Fake { r ->
            HttpResponse(200, r.url, body = "sources: [{ file: 'https://s1.fsvid.lol/troll/master.m3u8' }]")
        }
        assertNull(VidmolyExtractor(gw).extract(EmbedLink("https://vidmoly.net/embed-c.html", "vidmoly")))
    }

    @Test
    fun `vidmoly ecarte une source dash`() = runTest {
        val gw = Fake { r -> HttpResponse(200, r.url, body = "sources: [{ file: 'https://x/v.mpd?a=1' }]") }
        assertNull(VidmolyExtractor(gw).extract(EmbedLink("https://vidmoly.net/embed-a.html", "vidmoly")))
    }

    // --- hébergeurs reniflés ------------------------------------------------

    @Test
    fun `les six hebergeurs renifles sont revendiques`() {
        for (h in listOf("hanerix.com", "lplaygo.com", "morencius.com", "dr0pstream.com", "superplayer.org", "younetu.com")) {
            assertTrue(ExtractorRegistry.canResolve("https://$h/e/abc"), h)
        }
        assertTrue(ExtractorRegistry.canResolve("https://vidara.to/e/abc"))
        assertTrue(ExtractorRegistry.canResolve("https://vidmoly.org/embed-a.html"))
        assertFalse(ExtractorRegistry.canResolve("https://inconnu.example/e/abc"))
    }
}
