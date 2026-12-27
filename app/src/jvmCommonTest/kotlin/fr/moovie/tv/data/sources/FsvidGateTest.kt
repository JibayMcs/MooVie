package fr.moovie.tv.data.sources

import fr.moovie.tv.core.sources.model.EmbedLink
import fr.moovie.tv.core.sources.port.HttpGateway
import fr.moovie.tv.core.sources.port.HttpRequest
import fr.moovie.tv.core.sources.port.HttpResponse
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.seconds

/** Clé de passage fsvid / vidzy, hors réseau : réponses de la porte relevées le 01/12/2026. */
class FsvidGateTest {

    private val key = "8zCsBS4eRtbtBuNgIuIf7L2rf7p75aOKad0Jpfid9PA.1796083383.86400"
    private val master = "https://r1.fsvid.lol/hls2/02/00020/x_o/master.m3u8?t=abc&s=1&e=86400&f=2&i=0.0&sp=0"

    @BeforeTest
    fun repart() = FsvidGate.reset()

    @Test
    fun `parseKey lit la cle et refuse ok 0`() {
        assertEquals(key, FsvidGate.parseKey("""{"ok":1,"gk":"$key"}"""))
        assertNull(FsvidGate.parseKey("""{"ok":0}"""))
        assertNull(FsvidGate.parseKey("""{"ok":1,"gk":"court"}"""))
        assertNull(FsvidGate.parseKey("""{"ok":1,"gk":"a b c d e f g h i j k l m n o p"}"""))
        assertNull(FsvidGate.parseKey(null))
    }

    @Test
    fun `withKey ajoute gk au master sans doubler une cle presente`() {
        assertEquals("$master&gk=$key", FsvidGate.withKey(master, key))
        assertEquals("https://h/m.m3u8?gk=$key", FsvidGate.withKey("https://h/m.m3u8", key))
        val deja = "$master&gk=autre"
        assertEquals(deja, FsvidGate.withKey(deja, key))
        assertEquals(master, FsvidGate.withKey(master, null))
    }

    @Test
    fun `la cle vit la moitie de sa duree sans depasser six heures`() {
        assertEquals(6.hours, FsvidGate.lifetime(key))
        assertEquals(30.seconds, FsvidGate.lifetime("abcdefghijklmnop.1796083383.60"))
        assertEquals(6.hours, FsvidGate.lifetime("abcdefghijklmnop"))
    }

    @Test
    fun `la porte annoncee par la page passe en premier si son hote est connu`() {
        val page = """fetch('https://v9.vidzy.org/gate.php?v=p1')"""
        assertEquals("https://v9.vidzy.org/gate.php", FsvidGate.gateUrls(page, true).first())
        val pirate = """fetch('https://evil.example/gate.php?v=p1')"""
        assertFalse(FsvidGate.gateUrls(pirate, true).any { "evil" in it })
        assertEquals("https://fsvid.lol/gk", FsvidGate.gateUrls("", false).first())
    }

    private class Porte(val reponses: Map<String, String>) : HttpGateway {
        val appels = mutableListOf<HttpRequest>()
        override suspend fun fetch(request: HttpRequest): HttpResponse? {
            appels += request
            val body = reponses.entries.firstOrNull { request.url.startsWith(it.key) }?.value
                ?: return HttpResponse(status = 404, url = request.url)
            return HttpResponse(status = 200, url = request.url, body = body)
        }
    }

    private val page = """<script>var _fsvHls="https://s1.fsvid.lol/troll/master.m3u8";
        videojs('v',{sources:[{src:"$master",type:"application/x-mpegURL"}]});</script>"""

    @Test
    fun `fsvid rend le master avec gk, jamais le leurre, et envoie Accept-Language`() = runBlocking {
        val http = Porte(mapOf("https://fsvid.lol/embed" to page, "https://fsvid.lol/gk" to """{"ok":1,"gk":"$key"}"""))
        val s = assertNotNull(FsvidExtractor(http).extract(EmbedLink(url = "https://fsvid.lol/embed-x.html", hoster = "fsvid")))
        assertEquals("$master&gk=$key", s.url)
        assertFalse("troll" in s.url)
        assertTrue(s.headers.containsKey("Accept-Language"))
        assertTrue(http.appels.first { "/gk" in it.url }.url.contains("cw=159.56"))
    }

    @Test
    fun `porte injoignable - le master sort sans cle et la panne est memorisee une minute`() = runBlocking {
        val http = Porte(mapOf("https://vidzy.org/embed" to page))
        val link = EmbedLink(url = "https://vidzy.org/embed-x.html", hoster = "vidzy")
        val s = assertNotNull(VidzyExtractor(http).extract(link))
        assertEquals(master, s.url)
        assertEquals(3, http.appels.size) // la page, puis les deux portes
        VidzyExtractor(http).extract(link)
        assertEquals(4, http.appels.size) // la page seule : l'échec est mémorisé
    }

    @Test
    fun `la cle est partagee entre fsvid et vidzy`() = runBlocking {
        val http = Porte(mapOf(
            "https://fsvid.lol/embed" to page, "https://vidzy.org/embed" to page,
            "https://v6.vidzy.cc/gate.php" to """{"ok":1,"gk":"$key"}""",
        ))
        FsvidExtractor(http).extract(EmbedLink(url = "https://fsvid.lol/embed-x.html", hoster = "fsvid"))
        VidzyExtractor(http).extract(EmbedLink(url = "https://vidzy.org/embed-x.html", hoster = "vidzy"))
        assertEquals(1, http.appels.count { it.url.contains("gate.php") })
    }

    // Pages au format « porte » : elles désignent elles-mêmes la porte à interroger.
    private val pageVidzyAvecPorte = """<script>fetch('https://v6.vidzy.cc/gate.php?'+q).then(r=>r.json());
        videojs('v',{sources:[{src:"$master",type:"application/x-mpegURL"}]});</script>"""
    private val pageFsvidAvecPorte = """<script>fetch("/gk?"+q,{cache:"no-store"});
        videojs('v',{sources:[{src:"$master",type:"application/x-mpegURL"}]});</script>"""

    @Test
    fun `requiresKey reconnait une porte dans la page et pas l'ancien format`() {
        assertTrue(FsvidGate.requiresKey(pageVidzyAvecPorte))
        assertTrue(FsvidGate.requiresKey(pageFsvidAvecPorte))
        assertTrue(FsvidGate.requiresKey("""fetch('https://fsvid.lol/gk?v=p1')"""))
        assertFalse(FsvidGate.requiresKey(page))
    }

    @Test
    fun `page avec porte et porte muette - vidzy et fsvid rendent null`() = runBlocking {
        val http = Porte(mapOf(
            "https://vidzy.org/embed" to pageVidzyAvecPorte,
            "https://fsvid.lol/embed" to pageFsvidAvecPorte,
            "https://v6.vidzy.cc/gate.php" to """{"ok":0}""",
        ))
        assertNull(VidzyExtractor(http).extract(EmbedLink(url = "https://vidzy.org/embed-x.html", hoster = "vidzy")))
        FsvidGate.reset()
        assertNull(FsvidExtractor(http).extract(EmbedLink(url = "https://fsvid.lol/embed-x.html", hoster = "fsvid")))
    }

    @Test
    fun `page avec porte et cle obtenue - master avec gk`() = runBlocking {
        val http = Porte(mapOf(
            "https://vidzy.org/embed" to pageVidzyAvecPorte,
            "https://fsvid.lol/embed" to pageFsvidAvecPorte,
            "https://v6.vidzy.cc/gate.php" to """{"ok":1,"gk":"$key"}""",
        ))
        val v = assertNotNull(VidzyExtractor(http).extract(EmbedLink(url = "https://vidzy.org/embed-x.html", hoster = "vidzy")))
        assertEquals("$master&gk=$key", v.url)
        FsvidGate.reset()
        val f = assertNotNull(FsvidExtractor(http).extract(EmbedLink(url = "https://fsvid.lol/embed-x.html", hoster = "fsvid")))
        assertEquals("$master&gk=$key", f.url)
    }

    @Test
    fun `page sans porte et porte muette - fsvid et vidzy rendent le master inchange`() = runBlocking {
        val http = Porte(mapOf("https://vidzy.org/embed" to page, "https://fsvid.lol/embed" to page))
        val v = assertNotNull(VidzyExtractor(http).extract(EmbedLink(url = "https://vidzy.org/embed-x.html", hoster = "vidzy")))
        assertEquals(master, v.url)
        FsvidGate.reset()
        val f = assertNotNull(FsvidExtractor(http).extract(EmbedLink(url = "https://fsvid.lol/embed-x.html", hoster = "fsvid")))
        assertEquals(master, f.url)
    }

    /** Une porte qui répond, mais seulement après [attente] (temps virtuel). */
    private class PorteLente(val attente: Duration, val corps: String) : HttpGateway {
        var appels = 0
        override suspend fun fetch(request: HttpRequest): HttpResponse {
            appels++
            delay(attente)
            return HttpResponse(status = 200, url = request.url, body = corps)
        }
    }

    @Test
    fun `sans porte dans la page, une porte muette ne coute que deux secondes`() = runTest {
        val porte = PorteLente(60.seconds, "")
        assertNull(FsvidGate.key(porte, page, preferVidzy = true))
        assertEquals(FsvidGate.OPTIONAL_GATE_TIMEOUT.inWholeMilliseconds, testScheduler.currentTime)
        // Échec retenu : le lien suivant sans porte n'attend pas du tout.
        assertNull(FsvidGate.key(porte, page, preferVidzy = true))
        assertEquals(1, porte.appels)
    }

    @Test
    fun `un echec bref ne prive pas de cle la page qui l'exige`() = runTest {
        val porte = PorteLente(3.seconds, """{"ok":1,"gk":"$key"}""")
        assertNull(FsvidGate.key(porte, page, preferVidzy = true))
        assertEquals(key, FsvidGate.key(porte, pageVidzyAvecPorte, preferVidzy = true))
    }
}
