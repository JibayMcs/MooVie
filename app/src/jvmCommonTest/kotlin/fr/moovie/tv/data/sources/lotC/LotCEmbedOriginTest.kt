package fr.moovie.tv.data.sources.lotC

import fr.moovie.tv.core.sources.model.EmbedLink
import fr.moovie.tv.core.sources.model.StreamFormat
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
 * EmbedOriginExtractor - **sans réseau**, sur des pages figées avec des jetons factices.
 *
 * Ce qui est verrouillé : le flux n'est lu que dans le JSON `so-play`, le jeton `ad`
 * est rejoué une seule fois comme le fait le clic sur Play, et rien d'autre n'est
 * suivi (annonces, pages étrangères). Un leurre ou une absence de flux rend null.
 */
class LotCEmbedOriginTest {

    private class Fake(val route: (HttpRequest) -> HttpResponse?) : HttpGateway {
        val demandes = mutableListOf<HttpRequest>()
        override suspend fun fetch(request: HttpRequest): HttpResponse? {
            demandes += request
            return route(request)
        }
    }

    private fun fixture(chemin: String): String = File("src/jvmCommonTest/resources/$chemin").readText()

    private val pageJeton = fixture("embedorigin/gate_jeton_factice.html")
    private val pageFlux = fixture("embedorigin/flux_apres_jeton.html")
    private val url = "https://embedorigin.cc/e/fakecode01"
    private val lien = EmbedLink(url = url, hoster = "embedorigin", language = "VF")

    /** Une page qui porte le JSON `so-play` avec les champs donnés, et rien d'autre de notable. */
    private fun page(donnees: String) =
        """<html><body><script id="so-play" type="application/json">{"data":$donnees}</script></body></html>"""

    @Test
    fun `la fixture de jeton tient ce qu'elle dit d'elle`() {
        assertTrue("\"hls\":\"\"" in pageJeton)
        assertTrue("\"ad\":\"FAKE.AD-TOKEN.0001\"" in pageJeton)
        assertTrue("\"hls\":\"https://cdn.embedorigin.example/" in pageFlux)
    }

    @Test
    fun `le clic rejoue la page avec le jeton ad et lit le flux de la seconde page`() = runTest {
        val gw = Fake { r -> HttpResponse(200, r.url, body = if ("?ad=" in r.url) pageFlux else pageJeton) }
        val s = EmbedOriginExtractor(gw).extract(lien)!!
        assertEquals("https://cdn.embedorigin.example/hls/fake/master.m3u8?t=FAKE", s.url)
        assertEquals(StreamFormat.HLS, s.format)
        assertEquals("https://embedorigin.cc/", s.headers["Referer"])
        assertEquals("VF", s.language)
        // Exactement deux requêtes : la page, puis le même lien avec le jeton de la page.
        assertEquals(2, gw.demandes.size)
        assertEquals("https://embedorigin.cc/e/fakecode01?ad=FAKE.AD-TOKEN.0001", gw.demandes[1].url)
    }

    @Test
    fun `le jeton n'est pas rejoue vers un autre domaine apres une redirection`() = runTest {
        val gw = Fake { r ->
            // La page d'origine est servie depuis un autre domaine (redirection).
            HttpResponse(200, "https://autre.example/e/fakecode01", body = pageJeton)
        }
        assertNull(EmbedOriginExtractor(gw).extract(lien))
        assertEquals(1, gw.demandes.size)
    }

    @Test
    fun `un flux donne directement dans so-play n'appelle pas le jeton`() = runTest {
        val direct = page(
            """{"ad":"FAKE.AD-TOKEN.0001","file_code":"fakecode01","hls":"https://cdn.embedorigin.example/hls/x/master.m3u8?t=FAKE","mp4":""}""",
        )
        val gw = Fake { r -> HttpResponse(200, r.url, body = direct) }
        val s = EmbedOriginExtractor(gw).extract(lien)!!
        assertEquals(1, gw.demandes.size)
        assertEquals(StreamFormat.HLS, s.format)
    }

    @Test
    fun `un mp4 direct est rendu au format MP4`() = runTest {
        val mp4 = page("""{"ad":"","file_code":"fakecode01","hls":"","mp4":"https://cdn.embedorigin.example/v/fake.mp4?t=FAKE"}""")
        val gw = Fake { r -> HttpResponse(200, r.url, body = mp4) }
        assertEquals(StreamFormat.MP4, EmbedOriginExtractor(gw).extract(lien)!!.format)
    }

    @Test
    fun `sans jeton ni flux, rend null sans seconde requete`() = runTest {
        val vide = page("""{"ad":"","file_code":"fakecode01","hls":"","mp4":""}""")
        val gw = Fake { r -> HttpResponse(200, r.url, body = vide) }
        assertNull(EmbedOriginExtractor(gw).extract(lien))
        assertEquals(1, gw.demandes.size)
    }

    @Test
    fun `un m3u8 qui traine hors du JSON so-play n'est jamais une source`() = runTest {
        // La fixture de jeton contient un leurre dans un script à part. Sans jeton ni flux
        // dans so-play, il ne doit rien rendre.
        val sansJeton = pageJeton
            .replace("\"ad\":\"FAKE.AD-TOKEN.0001\"", "\"ad\":\"\"")
        val gw = Fake { r -> HttpResponse(200, r.url, body = sansJeton) }
        assertNull(EmbedOriginExtractor(gw).extract(lien))
        assertEquals(1, gw.demandes.size)
    }

    @Test
    fun `le leurre troll est ecarte, meme dans so-play`() = runTest {
        val leurre = page("""{"ad":"","file_code":"fakecode01","hls":"https://troll.example/master.m3u8","mp4":""}""")
        val gw = Fake { r -> HttpResponse(200, r.url, body = leurre) }
        assertNull(EmbedOriginExtractor(gw).extract(lien))
    }

    @Test
    fun `un flux en http clair n'est pas accepte`() = runTest {
        val clair = page("""{"ad":"","file_code":"fakecode01","hls":"http://cdn.embedorigin.example/x.m3u8","mp4":""}""")
        val gw = Fake { r -> HttpResponse(200, r.url, body = clair) }
        assertNull(EmbedOriginExtractor(gw).extract(lien))
    }

    @Test
    fun `une page sans so-play ou en erreur rend null`() = runTest {
        val sansJson = Fake { r -> HttpResponse(200, r.url, body = "<html><body>rien</body></html>") }
        assertNull(EmbedOriginExtractor(sansJson).extract(lien))
        val absente = Fake { r -> HttpResponse(404, r.url, body = "") }
        assertNull(EmbedOriginExtractor(absente).extract(lien))
    }

    @Test
    fun `un code de fichier ou un jeton hors forme attendue n'est pas rejoue`() = runTest {
        val tordu = page("""{"ad":"jeton avec espaces","file_code":"../etc","hls":"","mp4":""}""")
        val gw = Fake { r -> HttpResponse(200, r.url, body = tordu) }
        assertNull(EmbedOriginExtractor(gw).extract(lien))
        assertEquals(1, gw.demandes.size)
    }

    @Test
    fun `revendique embedorigin et ses TLD, pas un domaine qui ne fait que le contenir`() {
        val extracteur = EmbedOriginExtractor(Fake { null })
        assertTrue(extracteur.canHandle("https://embedorigin.cc/e/abc123"))
        assertTrue(extracteur.canHandle("https://embedorigin.example/e/abc123"))
        assertFalse(extracteur.canHandle("https://notembedorigin.cc/e/abc123"))
    }
}
