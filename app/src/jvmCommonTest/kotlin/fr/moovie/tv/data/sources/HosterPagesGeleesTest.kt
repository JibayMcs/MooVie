package fr.moovie.tv.data.sources

import fr.moovie.tv.core.sources.model.EmbedLink
import fr.moovie.tv.core.sources.model.PlayableStream
import fr.moovie.tv.core.sources.model.StreamFormat
import fr.moovie.tv.core.sources.port.HttpGateway
import fr.moovie.tv.core.sources.port.HttpRequest
import fr.moovie.tv.core.sources.port.HttpResponse
import kotlinx.coroutines.test.runTest
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Pages figées dans `resources/uqload`, `resources/vidmoly` et `resources/coflix`.
 * Sans réseau.
 *
 * Réelles (relevées le 08/12/2026, jetons neutralisés) : les pages uqload, la page
 * vidmoly vivante (`embed_biz_live.html`), `embed.html`, ainsi que les pages
 * coflix `*_full.html`, `embed_*`, `search_*` et `film_*`/`episode_*`.
 * Synthétiques : `vidmoly/alias_to_attente.html` (jetons factices),
 * `coflix/lecteur_upn.html` (page reconstruite) et les réponses JSON de l'API
 * coflix (« not found », `url`), inventées dans les tests. Ils prouvent la logique de
 * lecture, pas le format réel de cette API.
 *
 * - `uqload.vc` vivant : la page porte le HLS dans un script empaqueté, lu par
 *   l'extracteur uqload (et non plus par le repli de reniflage) ;
 * - `uqload.cx` : 301 vers `uqload.vc`, puis « File is no longer available » : lien mort ;
 * - `vidmoly.to` : page d'attente JavaScript, pas de source ; `vidmoly.biz` vivant ;
 * - `coflix.upn.one/#id` : lecteur intermédiaire, résolu par son API publique.
 */
class HosterPagesGeleesTest {

    private class Fake(val route: (HttpRequest) -> HttpResponse?) : HttpGateway {
        val visites = mutableListOf<String>()
        override suspend fun fetch(request: HttpRequest): HttpResponse? {
            visites += request.url
            return route(request)
        }
    }

    private fun page(dossier: String, nom: String) = File("src/jvmCommonTest/resources/$dossier/$nom").readText()

    // ── uqload ──────────────────────────────────────────────────────────────

    @Test
    fun `uqload vc vivant se lit par l'extracteur uqload, flux HLS avec le Referer du domaine`() = runTest {
        val embed = "https://uqload.vc/embed-2we7tbfqtp10.html"
        val gw = Fake { r -> HttpResponse(200, r.url, body = page("uqload", "embed_vc_live.html")) }

        val s = UqloadExtractor(gw).extract(EmbedLink(embed, "uqload", "VF"))

        assertNotNull(s)
        assertEquals(StreamFormat.HLS, s.format)
        assertTrue(s.url.startsWith("https://strm8.uqload.vc/"), s.url)
        assertTrue(s.url.contains(".m3u8"), s.url)
        assertEquals("https://uqload.vc/", s.headers["Referer"])
        assertEquals("VF", s.language)
    }

    @Test
    fun `uqload cx sur une page de fichier supprime rend null sans chercher de media`() = runTest {
        val embed = "https://uqload.cx/embed-25fhl2jfp9tg.html"
        val gw = Fake { r -> HttpResponse(200, r.url, body = page("uqload", "embed_cx_supprime.html")) }

        assertNull(UqloadExtractor(gw).extract(EmbedLink(embed, "uqload")))
        // Un seul appel : la page supprimée n'ouvre pas de seconde tentative.
        assertEquals(1, gw.visites.size)
    }

    // ── vidmoly ─────────────────────────────────────────────────────────────

    @Test
    fun `vidmoly to en page d'attente JavaScript rend null, sans source dans la page`() = runTest {
        val embed = "https://vidmoly.to/embed-2mp7gnh5e36n.html"
        val gw = Fake { r -> HttpResponse(200, r.url, body = page("vidmoly", "alias_to_attente.html")) }

        assertNull(VidmolyExtractor(gw).extract(EmbedLink(embed, "vidmoly")))
    }

    @Test
    fun `vidmoly biz vivant rend la source de la configuration du lecteur`() = runTest {
        val embed = "https://vidmoly.biz/embed-2mp7gnh5e36n.html"
        val gw = Fake { r -> HttpResponse(200, r.url, body = page("vidmoly", "embed_biz_live.html")) }

        val s = VidmolyExtractor(gw).extract(EmbedLink(embed, "vidmoly", "VF"))

        assertNotNull(s)
        assertEquals(StreamFormat.HLS, s.format)
        assertTrue(s.url.startsWith("https://prx-1566-ant-r.vmpx.online/"), s.url)
        assertTrue(s.url.substringBefore('?').endsWith("master.m3u8"), s.url)
    }

    // ── coflix ──────────────────────────────────────────────────────────────

    /** La forme de la page lecteur ne doit pas glisser sans qu'un test le voie. */
    @Test
    fun `la page lecteur de coflix appelle l'API publique que lit l'extracteur`() {
        val lecteur = page("coflix", "lecteur_upn.html")
        assertTrue("/api/public/resolve?" in lecteur)
        assertTrue("location.replace(result.url)" in lecteur)
    }

    /**
     * L'extracteur envoie `host=` et `X-Forwarded-Host` parce que le script de la page
     * les envoie lui-même. Si la page cesse de le faire, l'extracteur doit cesser aussi.
     */
    @Test
    fun `la page lecteur de coflix envoie elle-meme host et X-Forwarded-Host`() {
        val lecteur = page("coflix", "lecteur_upn.html")
        assertTrue("qs.set('host', hostname)" in lecteur)
        assertTrue("headers['X-Forwarded-Host'] = hostname" in lecteur)
        assertTrue("fetch('/api/public/resolve?' + qs.toString(), { headers })" in lecteur)
    }

    @Test
    fun `coflix revendique son lecteur et seulement lui`() {
        val ext = CoflixPlayerExtractor(Fake { null }) { null }
        assertTrue(ext.canHandle("https://coflix.upn.one/#huwekm"))
        assertFalse(ext.canHandle("https://coflix.esq/film/matrix/"))
        assertFalse(ext.canHandle("https://uqload.vc/embed-2we7tbfqtp10.html"))
    }

    @Test
    fun `coflix sans identifiant rend null sans aucune requete`() = runTest {
        val gw = Fake { null }
        assertNull(CoflixPlayerExtractor(gw) { null }.extract(EmbedLink("https://coflix.upn.one/", "coflix")))
        assertTrue(gw.visites.isEmpty())
    }

    @Test
    fun `coflix sur une reponse not found rend null sans seconde resolution`() = runTest {
        val gw = Fake { r -> HttpResponse(200, r.url, body = """{"ok":false,"error":"not found"}""") }
        var resolutions = 0

        val s = CoflixPlayerExtractor(gw) { resolutions++; null }
            .extract(EmbedLink("https://coflix.upn.one/#huwekm", "coflix"))

        assertNull(s)
        assertEquals(0, resolutions)
        assertEquals(1, gw.visites.size)
    }

    @Test
    fun `coflix transmet le lien de l'hebergeur au resolveur et garde la langue du lien`() = runTest {
        val gw = Fake { r ->
            HttpResponse(200, r.url, body = """{"ok":true,"url":"https://embedorigin.example/e/abc"}""")
        }
        var recu: EmbedLink? = null
        val attendu = PlayableStream("https://cdn.example/master.m3u8", StreamFormat.HLS)

        val s = CoflixPlayerExtractor(gw) { link -> recu = link; attendu }
            .extract(EmbedLink("https://coflix.upn.one/#huwekm", "coflix", "VF"))

        assertEquals("https://embedorigin.example/e/abc", recu?.url)
        assertEquals("VF", s?.language)
        assertEquals("https://cdn.example/master.m3u8", s?.url)
        assertTrue(gw.visites.single().startsWith("https://coflix.upn.one/api/public/resolve?file1=huwekm"))
    }

    @Test
    fun `coflix ne relance jamais un lien coflix`() = runTest {
        val gw = Fake { r ->
            HttpResponse(200, r.url, body = """{"ok":true,"url":"https://coflix.upn.one/#autre"}""")
        }
        var resolutions = 0

        assertNull(CoflixPlayerExtractor(gw) { resolutions++; null }
            .extract(EmbedLink("https://coflix.upn.one/#huwekm", "coflix")))
        assertEquals(0, resolutions)
    }
}
