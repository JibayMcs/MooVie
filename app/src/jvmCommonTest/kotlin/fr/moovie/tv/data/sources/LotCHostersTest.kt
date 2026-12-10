package fr.moovie.tv.data.sources

import fr.moovie.tv.core.sources.model.EmbedLink
import fr.moovie.tv.core.sources.model.PlayableStream
import fr.moovie.tv.core.sources.port.HttpGateway
import fr.moovie.tv.core.sources.port.HttpRequest
import fr.moovie.tv.core.sources.port.HttpResponse
import fr.moovie.tv.data.sources.lotC.controlesAccesLotC
import kotlinx.coroutines.test.runTest
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Lot C - contrôles d'accès, lecteur coflix et vidmoly. **Sans réseau**, sur des pages
 * figées ; les jetons sont factices (`fake…`), les pages réelles ne contiennent aucun jeton.
 *
 * Ce qui est verrouillé :
 * - bysebuho : revendiqué, rendu null **sans aucune requête** ; turboembed : non revendiqué ;
 * - emmmmbed : **non** revendiqué (CoflixProviderTest exige qu'aucun de ses liens ne
 *   soit retenu), et sa page est bien la vérification Turnstile ;
 * - lecteurs coflix (trois domaines) : l'API est interrogée sur le domaine de la page,
 *   sa cible est rendue au registre, un id périmé ou une boucle rend null ;
 * - vidmoly : le chemin canonique `.biz` est tenté d'abord, la page d'attente `.to`
 *   rend null sans suivre le contrôle JavaScript.
 */
class LotCHostersTest {

    private class Fake(val route: (HttpRequest) -> HttpResponse?) : HttpGateway {
        val demandes = mutableListOf<HttpRequest>()
        override suspend fun fetch(request: HttpRequest): HttpResponse? {
            demandes += request
            return route(request)
        }
    }

    private fun fixture(chemin: String): String = File("src/jvmCommonTest/resources/$chemin").readText()

    private fun lotC(hoster: String) = controlesAccesLotC().first { it.hoster == hoster }

    // ── contrôles d'accès ───────────────────────────────────────────────────

    private val coquilleBysebuho = fixture("bysebuho/coquille_spa.html")
    private val coquilleTurbo = fixture("turboembed/coquille_aci1.html")
    private val turnstileEmmmmbed = fixture("emmmmbed/verification_turnstile.html")

    @Test
    fun `les fixtures tiennent ce qu'on dit d'elles`() {
        assertTrue("video-embed-mode" in coquilleBysebuho)
        assertFalse("m3u8" in coquilleBysebuho)
        assertTrue("tvp-boot" in coquilleTurbo)
        assertTrue("Vérification de sécurité" in turnstileEmmmmbed)
        assertTrue("challenges.cloudflare.com/turnstile" in turnstileEmmmmbed)
    }

    @Test
    fun `bysebuho est revendique et rend null sans requete`() = runTest {
        val gw = Fake { null }
        val lien = EmbedLink("https://bysebuho.com/e/fakecode01", "bysebuho", null)
        assertTrue(lotC("bysebuho").canHandle(lien.url))
        assertNull(lotC("bysebuho").extract(lien))
        assertTrue(gw.demandes.isEmpty())
    }

    @Test
    fun `turboembed n'est revendique par aucun extracteur, non tranche au 09-12-2026`() {
        // Pas de contrôle d'accès prouvé : aucune présomption ne bloque le lien.
        val lien = "https://turboembed.com/fakeslug"
        assertNull(ExtractorRegistry.extractorFor(lien)?.hoster)
        assertFalse(controlesAccesLotC().any { it.canHandle(lien) })
    }

    @Test
    fun `emmmmbed n'est revendique par aucun extracteur`() {
        assertFalse(ExtractorRegistry.canResolve("https://emmmmbed.com/embed/fakecode01"))
    }

    // ── lecteur coflix (coflix.upn.one, neocine, mhd) ───────────────────────

    private fun lecteurRepond(corps: String, sur: String = "") = Fake { r ->
        if (sur.isEmpty() || sur in r.url) HttpResponse(200, r.url, body = corps) else null
    }

    @Test
    fun `neocine interroge son API sur son propre domaine et rend la cible au registre`() = runTest {
        var recu: String? = null
        val gw = lecteurRepond("""{"ok":true,"url":"https://turboembed.com/fake1","host1":"seek","file1":"fake1"}""")
        val extracteur = CoflixPlayerExtractor(gw) { link -> recu = link.url; null }
        assertNull(extracteur.extract(EmbedLink("https://neocine.embedseek.com/#fake1", "coflix", "VF")))
        assertEquals("https://turboembed.com/fake1", recu)
        assertEquals("https://neocine.embedseek.com/api/public/resolve?file1=fake1&host=neocine.embedseek.com", gw.demandes.single().url)
        assertEquals("neocine.embedseek.com", gw.demandes.single().headers["X-Forwarded-Host"])
    }

    @Test
    fun `mhd interroge son API sur son propre domaine`() = runTest {
        val gw = lecteurRepond("""{"ok":true,"url":"https://turboembed.com/fake2"}""")
        val extracteur = CoflixPlayerExtractor(gw) { null }
        extracteur.extract(EmbedLink("https://mhd.seekplayer.me/#fake2", "coflix", "VF"))
        assertEquals("https://mhd.seekplayer.me/api/public/resolve?file1=fake2&host=mhd.seekplayer.me", gw.demandes.single().url)
    }

    @Test
    fun `les trois domaines sont revendiques, pas un domaine qui ne fait que les contenir`() {
        val e = CoflixPlayerExtractor(Fake { null }) { null }
        assertTrue(e.canHandle("https://coflix.upn.one/#abc123"))
        assertTrue(e.canHandle("https://neocine.embedseek.com/#abc123"))
        assertTrue(e.canHandle("https://mhd.seekplayer.me/#abc123"))
        assertFalse(e.canHandle("https://seekplayer.me/#abc123"))
        assertFalse(e.canHandle("https://mhd.seekplayer.me.evil.example/#abc123"))
    }

    @Test
    fun `un id perime, que l'API ne connait plus, rend null sans appeler le registre`() = runTest {
        var appele = false
        val gw = lecteurRepond("""{"ok":false,"error":"not found"}""")
        val extracteur = CoflixPlayerExtractor(gw) { appele = true; null }
        assertNull(extracteur.extract(EmbedLink("https://mhd.seekplayer.me/#vpily", "coflix", "VF")))
        assertFalse(appele)
    }

    @Test
    fun `une cible qui est elle-meme un lecteur ne boucle pas`() = runTest {
        var appele = false
        val gw = lecteurRepond("""{"ok":true,"url":"https://mhd.seekplayer.me/#autre"}""")
        val extracteur = CoflixPlayerExtractor(gw) { appele = true; null }
        assertNull(extracteur.extract(EmbedLink("https://neocine.embedseek.com/#fake3", "coflix", "VF")))
        assertFalse(appele)
    }

    @Test
    fun `un identifiant hors forme n'envoie aucune requete`() = runTest {
        val gw = lecteurRepond("""{"ok":true,"url":"https://turboembed.com/x"}""")
        val extracteur = CoflixPlayerExtractor(gw) { null }
        assertNull(extracteur.extract(EmbedLink("https://neocine.embedseek.com/#../etc", "coflix", "VF")))
        assertNull(extracteur.extract(EmbedLink("https://neocine.embedseek.com/", "coflix", "VF")))
        assertTrue(gw.demandes.isEmpty())
    }

    // ── vidmoly ─────────────────────────────────────────────────────────────

    private val pageSources = fixture("vidmoly/embed.html")
    private val pageAttente = fixture("vidmoly/alias_to_attente.html")
    private val idAncien = "2mp7gnh5e36n"

    @Test
    fun `l'alias me d'un ancien identifiant est lu par le chemin canonique biz`() = runTest {
        val gw = Fake { r -> if ("vidmoly.biz/embed-$idAncien.html" in r.url) HttpResponse(200, r.url, body = pageSources) else HttpResponse(302, r.url) }
        val s: PlayableStream = VidmolyExtractor(gw).extract(EmbedLink("http://vidmoly.me/embed-$idAncien.html", "vidmoly", "VF"))!!
        assertTrue(s.url.startsWith("https://prx-1331-ant-q.vmpx.online/") && "master.m3u8" in s.url, s.url)
        assertEquals("https://vidmoly.biz/", s.headers["Referer"])
        assertEquals("https://vidmoly.biz/embed-$idAncien.html", gw.demandes.first().url)
    }

    @Test
    fun `un alias me sans chemin canonique vivant rend null, sans suivre la chaine cassee`() = runTest {
        val gw = Fake { r -> HttpResponse(if ("vidmoly.biz" in r.url) 404 else 302, r.url) }
        assertNull(VidmolyExtractor(gw).extract(EmbedLink("https://vidmoly.me/embed-w8s2g7xpcedq.html", "vidmoly", "VF")))
        assertTrue(gw.demandes.none { "/embed-embed" in it.url })
    }

    @Test
    fun `la page d'attente de vidmoly to rend null et ne suit pas le controle JavaScript`() = runTest {
        val gw = Fake { r -> if ("vidmoly.to" in r.url) HttpResponse(200, r.url, body = pageAttente) else HttpResponse(404, r.url) }
        assertNull(VidmolyExtractor(gw).extract(EmbedLink("https://vidmoly.to/embed-$idAncien.html", "vidmoly", "VF")))
        assertTrue(gw.demandes.none { "/e/" in it.url })
    }
}
