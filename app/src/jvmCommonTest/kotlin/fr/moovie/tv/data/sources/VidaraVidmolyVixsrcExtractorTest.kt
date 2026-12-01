package fr.moovie.tv.data.sources

import fr.moovie.tv.core.sources.model.EmbedLink
import fr.moovie.tv.core.sources.model.StreamFormat
import fr.moovie.tv.core.sources.port.HttpGateway
import fr.moovie.tv.core.sources.port.HttpRequest
import fr.moovie.tv.core.sources.port.HttpResponse
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Extracteurs vidara, vidmoly et vixsrc - **sans réseau**, sur des pages figées.
 *
 * Chaque test fixe ce qui doit être refusé (leurre, DASH, lien sans repère) et ce
 * qui doit passer (le master désigné, le fragment `#audio=` lu puis retiré).
 * Le leurre fsvid est la référence : une page qui n'a que lui ne donne rien.
 */
class VidaraVidmolyVixsrcExtractorTest {

    private class Fake(val route: (HttpRequest) -> HttpResponse?) : HttpGateway {
        override suspend fun fetch(request: HttpRequest): HttpResponse? = route(request)
    }

    private val leurre = "https://s1.fsvid.lol/troll/master.m3u8"

    // ── vidara ──────────────────────────────────────────────────────────────

    @Test
    fun `vidara rend le master de streaming_url, slashes echappes compris`() = runTest {
        val gw = Fake { r ->
            HttpResponse(
                200,
                r.url,
                body = """{"streaming_url":"https:\/\/cdn.vidara.example\/hls\/abc\/master.m3u8?t=1"}""",
            )
        }

        val s = VidaraExtractor(gw).extract(EmbedLink("https://vidara.to/e/AbC123", "vidara", "VF"))!!

        assertEquals("https://cdn.vidara.example/hls/abc/master.m3u8?t=1", s.url)
        assertEquals(StreamFormat.HLS, s.format)
        assertEquals("https://vidara.to/", s.headers["Referer"])
    }

    @Test
    fun `vidara refuse un fichier supprime, cle streaming_url nulle`() = runTest {
        val gw = Fake { r -> HttpResponse(200, r.url, body = """{"streaming_url":null}""") }

        assertNull(VidaraExtractor(gw).extract(EmbedLink("https://vidara.to/e/AbC123", "vidara", "VF")))
    }

    // ── vidmoly ─────────────────────────────────────────────────────────────

    private fun vidmoly(source: String) = Fake { r ->
        HttpResponse(200, r.url, body = "<script>jwplayer('p').setup({ $source });</script>")
    }

    @Test
    fun `vidmoly rend la source de la configuration du lecteur`() = runTest {
        val gw = vidmoly("sources: [{ file: 'https://cdn.vidmoly.example/hls/x/master.m3u8?t=abc' }]")

        val s = VidmolyExtractor(gw).extract(EmbedLink("https://vidmoly.net/embed-x.html", "vidmoly", "VF"))!!

        assertEquals("https://cdn.vidmoly.example/hls/x/master.m3u8?t=abc", s.url)
        assertEquals(StreamFormat.HLS, s.format)
    }

    @Test
    fun `vidmoly refuse une source DASH (mpd)`() = runTest {
        val gw = vidmoly("sources: [{ file: 'https://cdn.vidmoly.example/dash/manifest.mpd' }]")

        assertNull(VidmolyExtractor(gw).extract(EmbedLink("https://vidmoly.net/embed-x.html", "vidmoly", "VF")))
    }

    @Test
    fun `vidmoly refuse le leurre, meme derriere la configuration du lecteur`() = runTest {
        val gw = vidmoly("sources: [{ file: '$leurre' }]")

        assertNull(VidmolyExtractor(gw).extract(EmbedLink("https://vidmoly.net/embed-x.html", "vidmoly", "VF")))
    }

    @Test
    fun `vidmoly ne prend pas un m3u8 qui traine dans la page hors de la configuration`() = runTest {
        // Régie ou leurre sans configuration de lecteur : aucune source.
        val gw = Fake { r ->
            HttpResponse(200, r.url, body = "<script>var pub = 'https://ads.example/x/master.m3u8';</script>")
        }

        assertNull(VidmolyExtractor(gw).extract(EmbedLink("https://vidmoly.net/embed-x.html", "vidmoly", "VF")))
    }

    // ── vixsrc ──────────────────────────────────────────────────────────────

    private val playlist = "https://vixsrc.to/playlist/123?token=abc"

    @Test
    fun `vixsrc lit la langue du fragment et le retire de l'URL`() = runTest {
        val s = VixsrcExtractor().extract(EmbedLink("$playlist#audio=it", "vixsrc", "VO"))!!

        assertEquals(playlist, s.url)
        assertEquals("it", s.audioLanguage)
        assertEquals(StreamFormat.HLS, s.format)
    }

    @Test
    fun `vixsrc sans fragment audio ne rend rien`() = runTest {
        assertFalse(VixsrcExtractor().canHandle(playlist))
        assertNull(VixsrcExtractor().extract(EmbedLink(playlist, "vixsrc", "VO")))
    }

    @Test
    fun `vixsrc refuse une playlist DASH (mpd)`() = runTest {
        val lien = EmbedLink("https://vixsrc.to/playlist/123.mpd?token=abc#audio=it", "vixsrc", "VO")

        assertNull(VixsrcExtractor().extract(lien))
    }

    @Test
    fun `vixsrc refuse le leurre`() = runTest {
        val lien = EmbedLink("https://vixsrc.to/playlist/troll/master.m3u8#audio=it", "vixsrc", "VO")

        assertTrue(VixsrcExtractor().canHandle(lien.url))
        assertNull(VixsrcExtractor().extract(lien))
    }
}
