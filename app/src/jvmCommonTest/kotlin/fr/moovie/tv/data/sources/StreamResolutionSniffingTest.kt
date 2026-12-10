package fr.moovie.tv.data.sources

import fr.moovie.tv.core.sources.model.EmbedLink
import fr.moovie.tv.core.sources.model.PlayableStream
import fr.moovie.tv.core.sources.port.HttpGateway
import fr.moovie.tv.core.sources.port.HttpRequest
import fr.moovie.tv.core.sources.port.HttpResponse
import fr.moovie.tv.core.sources.port.SourceExtractor
import fr.moovie.tv.core.sources.usecase.StreamResolution
import fr.moovie.tv.data.sources.lotC.EmbedOriginExtractor
import kotlinx.coroutines.test.runTest
import kotlin.coroutines.cancellation.CancellationException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Résolution avec les vrais renifleurs (VOE puis packed), sans réseau.
 *
 * Trois choses verrouillées ici :
 *  - l'annulation n'est jamais avalée, ni par la résolution ni par les
 *    extracteurs qui protégeaient leur corps d'un `runCatching` ;
 *  - aucun renifleur ne passe derrière un hébergeur à accès contrôlé ;
 *  - la page d'embed n'est téléchargée qu'une fois pour tous les renifleurs.
 */
class StreamResolutionSniffingTest {

    /** Passerelle scriptée, qui note chaque URL demandée. */
    private class Gateway(private val route: (HttpRequest) -> HttpResponse?) : HttpGateway {
        val demandes = mutableListOf<String>()

        override suspend fun fetch(request: HttpRequest): HttpResponse? {
            demandes += request.url
            return route(request)
        }
    }

    private class Extracteur(
        override val hoster: String,
        private val revendique: (String) -> Boolean = { false },
        private val action: suspend () -> PlayableStream? = { null },
    ) : SourceExtractor {
        var appels = 0
            private set

        override fun canHandle(url: String) = revendique(url)

        override suspend fun extract(link: EmbedLink): PlayableStream? {
            appels++
            return action()
        }
    }

    private val flux = "https://cdn.example/hls/abc/master.m3u8"

    /** Page à la forme que reconnaît le renifleur packed, URL en clair. */
    private val pagePacked = """<html><body><script>
        jwplayer("player").setup({ sources: [{ file: "$flux" }] });
        </script></body></html>"""

    /** Seul `.m3u8` de la page : le leurre qu'un hébergeur laisse en clair. */
    private val pageLeurre = """<html><body><script>
        jwplayer("player").setup({ sources: [{ file: "https://s1.example/troll/master.m3u8" }] });
        </script></body></html>"""

    private fun page(r: HttpRequest, body: String) = HttpResponse(200, r.url, body = body)

    private fun resolution(gw: HttpGateway, vararg extracteurs: SourceExtractor): StreamResolution {
        val voe = VoeExtractor(gw)
        val packed = PackedM3u8Extractor(gw)
        return StreamResolution(extractors = listOf(*extracteurs, voe, packed), sniffers = listOf(voe, packed))
    }

    // --- Une seule lecture de la page ----------------------------------------

    @Test
    fun `un domaine inconnu n'est telecharge qu'une fois pour les deux renifleurs`() = runTest {
        val url = "https://inconnu.example/e/abc"
        val gw = Gateway { page(it, pagePacked) }

        val rendu = resolution(gw).resolve(EmbedLink(url, "inconnu"))

        assertEquals(flux, rendu?.url)
        assertEquals(listOf(url), gw.demandes, "VOE et packed doivent partager la même page")
    }

    @Test
    fun `un echec de VOE revendique laisse packed lire la meme page`() = runTest {
        val url = "https://voe.example/e/abc"
        val gw = Gateway { page(it, pagePacked) }

        val rendu = resolution(gw).resolve(EmbedLink(url, "voe"))

        assertEquals(flux, rendu?.url)
        assertEquals(listOf(url), gw.demandes)
    }

    @Test
    fun `un hote muet n'est pas redemande par le renifleur suivant`() = runTest {
        val url = "https://muet.example/e/abc"
        val gw = Gateway { null }

        assertNull(resolution(gw).resolve(EmbedLink(url, "muet")))
        assertEquals(listOf(url), gw.demandes)
    }

    @Test
    fun `une redirection est suivie une fois, sans relire la page d'origine`() = runTest {
        val url = "https://alias.example/e/abc"
        val cible = "https://servi.example/e/abc"
        val gw = Gateway { r ->
            when (r.url) {
                url -> HttpResponse(302, url, headers = mapOf("Location" to cible))
                // VOE suit le saut sans suivre les redirections, packed en les suivant :
                // la même page servie aux deux, une fois chacun au plus.
                cible -> page(r, pagePacked)
                else -> null
            }
        }

        val rendu = resolution(gw).resolve(EmbedLink(url, "alias"))

        assertEquals(flux, rendu?.url)
        assertEquals(1, gw.demandes.count { it == url }, "la page d'origine ne doit être lue qu'une fois")
        assertEquals("https://servi.example/", rendu?.headers?.get("Referer"))
    }

    @Test
    fun `le leurre reste rejete sur la page partagee`() = runTest {
        val url = "https://inconnu.example/e/abc"
        val gw = Gateway { page(it, pageLeurre) }

        assertNull(resolution(gw).resolve(EmbedLink(url, "inconnu")))
        assertEquals(listOf(url), gw.demandes)
    }

    // --- Accès contrôlé : aucun reniflage ------------------------------------

    @Test
    fun `aucune requete derriere un hebergeur a acces controle revendique par domaine`() = runTest {
        val gw = Gateway { page(it, pagePacked) }
        val res = resolution(gw, AccessGatedExtractor.FILEMOON, AccessGatedExtractor.WISHONLY)

        assertNull(res.resolve(EmbedLink("https://filemoon.sx/e/0qx52c6jonaq", "")))
        assertNull(res.resolve(EmbedLink("https://wishonly.site/e/eq4ua26o5c0c", "?")))
        assertTrue(gw.demandes.isEmpty(), "rien ne doit être demandé : ${gw.demandes}")
    }

    @Test
    fun `aucune requete quand le lien nomme un hebergeur a acces controle`() = runTest {
        val gw = Gateway { page(it, pagePacked) }
        val res = resolution(gw, AccessGatedExtractor.FILEMOON)

        assertNull(res.resolve(EmbedLink("https://miroir-inconnu.example/e/abc", "filemoon")))
        assertTrue(gw.demandes.isEmpty(), "rien ne doit être demandé : ${gw.demandes}")
    }

    // --- Annulation ----------------------------------------------------------

    @Test
    fun `l'annulation d'un extracteur remonte et arrete la cascade`() = runTest {
        val annule = Extracteur("acme", revendique = { true }, action = { throw CancellationException("titre changé") })
        val renifleur = Extracteur("voe", action = { PlayableStream(flux, fr.moovie.tv.core.sources.model.StreamFormat.HLS) })

        assertFailsWith<CancellationException> {
            StreamResolution(listOf(annule), listOf(renifleur)).resolve(EmbedLink("https://acme.example/e/1", "acme"))
        }
        assertEquals(0, renifleur.appels, "aucun renifleur après une annulation")
    }

    @Test
    fun `l'annulation pendant la lecture de la page partagee remonte`() = runTest {
        val gw = Gateway { throw CancellationException("titre changé") }

        assertFailsWith<CancellationException> {
            resolution(gw).resolve(EmbedLink("https://inconnu.example/e/abc", "inconnu"))
        }
        assertEquals(1, gw.demandes.size)
    }

    @Test
    fun `une erreur ordinaire reste un echec silencieux`() = runTest {
        val gw = Gateway { error("réseau") }

        assertNull(resolution(gw).resolve(EmbedLink("https://inconnu.example/e/abc", "inconnu")))
    }

    @Test
    fun `fsvid, vidzy et embedorigin ne masquent pas l'annulation`() = runTest {
        val gw = Gateway { throw CancellationException("titre changé") }
        val cas = listOf(
            FsvidExtractor(gw) to "https://fsvid.lol/e/abc",
            VidzyExtractor(gw) to "https://vidzy.org/e/abc",
            EmbedOriginExtractor(gw) to "https://embedorigin.cc/e/abcdef12",
        )
        for ((extracteur, url) in cas) {
            assertFailsWith<CancellationException>(extracteur.hoster) {
                extracteur.extract(EmbedLink(url, extracteur.hoster))
            }
        }
    }

    @Test
    fun `fsvid, vidzy et embedorigin rendent toujours null sur une erreur ordinaire`() = runTest {
        val gw = Gateway { error("réseau") }
        assertNull(FsvidExtractor(gw).extract(EmbedLink("https://fsvid.lol/e/abc", "fsvid")))
        assertNull(VidzyExtractor(gw).extract(EmbedLink("https://vidzy.org/e/abc", "vidzy")))
        assertNull(EmbedOriginExtractor(gw).extract(EmbedLink("https://embedorigin.cc/e/abcdef12", "embedorigin")))
    }
}
