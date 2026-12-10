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
 * Famille DoodStream. Pages relevées en réel le 01/12/2026 : tous les miroirs
 * (doodstream.com, doply.net, dooodster.com…) redirigent vers `playmogo.com`,
 * dont le lecteur est servi au client de l'app (403 à curl, défi Cloudflare).
 */
class DoodStreamExtractorTest {

    private fun res(name: String) = File("src/jvmCommonTest/resources/dood/$name").readText()

    /** Réécrit l'hôte d'embed vers [served], comme une redirection, et trace les requêtes. */
    private class Fake(
        private val served: String,
        private val page: String,
        private val pass: String = "",
    ) : HttpGateway {
        val requests = mutableListOf<HttpRequest>()
        override suspend fun fetch(request: HttpRequest): HttpResponse? {
            requests += request
            val path = request.url.substringAfter("://").substringAfter('/')
            val url = "https://$served/$path"
            return if ("pass_md5" in path) HttpResponse(200, url, body = pass)
            else HttpResponse(200, url, body = page)
        }
    }

    @Test
    fun `chaque miroir resout via le domaine reellement servi`() = runTest {
        val hosts = listOf("playmogo.com", "doodstream.com", "doply.net", "dooodster.com", "d0000d.com", "ds2play.com", "dsvplay.com")
        for (h in hosts) {
            val gw = Fake("playmogo.com", res("embed_playmogo.html"), res("pass_md5_playmogo.txt"))
            val s = DoodStreamExtractor(gw).extract(EmbedLink("https://$h/e/abc", "dood", "VF"))!!
            val base = res("pass_md5_playmogo.txt").trim()
            assertTrue(s.url.startsWith(base), "$h ${s.url}")
            assertTrue("?token=faketokenfaketokenfaketo&expiry=" in s.url, s.url)
            assertEquals("https://playmogo.com/", s.headers["Referer"], h)
            assertEquals("VF", s.language)
            // pass_md5 demandé sur le domaine servi, Referer = page du lecteur.
            val pass = gw.requests.last()
            assertTrue(pass.url.startsWith("https://playmogo.com/pass_md5/"), pass.url)
            assertEquals("https://playmogo.com/e/abc", pass.headers["Referer"])
        }
    }

    @Test
    fun `le jeton de makePlay prime sur le segment du chemin`() = runTest {
        val gw = Fake("doply.net", res("embed_makeplay.html"), "https://cdn.example/v/")
        val s = DoodStreamExtractor(gw).extract(EmbedLink("https://doply.net/e/z", "dood", "VO"))!!
        assertTrue(s.url.startsWith("https://cdn.example/v/"))
        assertTrue("?token=tok_A1b2&expiry=" in s.url, s.url)
        // 10 caractères aléatoires entre la base et le jeton
        assertEquals(10, s.url.substringAfter("https://cdn.example/v/").substringBefore("?").length)
    }

    @Test
    fun `une url R2 deja signee n est pas retouchee`() = runTest {
        val signed = "https://x.r2.cloudflarestorage.com/v.mp4?X-Amz-Signature=abc"
        val gw = Fake("playmogo.com", res("embed_playmogo.html"), signed)
        val s = DoodStreamExtractor(gw).extract(EmbedLink("https://playmogo.com/e/a", "dood", "VF"))!!
        assertEquals(signed, s.url)
    }

    @Test
    fun `une coquille d d suit l iframe vers le lecteur`() = runTest {
        val shell = """<html><iframe src="/e/real"></iframe></html>"""
        val gw = object : HttpGateway {
            val urls = mutableListOf<String>()
            override suspend fun fetch(request: HttpRequest): HttpResponse? {
                urls += request.url
                return when {
                    "pass_md5" in request.url -> HttpResponse(200, request.url, body = "https://cdn.example/b/")
                    "/e/real" in request.url -> HttpResponse(200, request.url, body = res("embed_makeplay.html"))
                    else -> HttpResponse(200, request.url, body = shell)
                }
            }
        }
        val s = DoodStreamExtractor(gw).extract(EmbedLink("https://doodstream.com/d/real", "dood", "VF"))
        assertTrue(s!!.url.startsWith("https://cdn.example/b/"))
        assertTrue(gw.urls.contains("https://doodstream.com/e/real"))
    }

    @Test
    fun `une video supprimee rend null`() = runTest {
        val gw = Fake("playmogo.com", res("embed_notfound.html"))
        assertNull(DoodStreamExtractor(gw).extract(EmbedLink("https://playmogo.com/e/gone", "dood", "VF")))
    }

    @Test
    fun `404 ou charge inattendue rendent null`() = runTest {
        val dead = HttpGateway { HttpResponse(404, it.url, body = "") }
        assertNull(DoodStreamExtractor(dead).extract(EmbedLink("https://playmogo.com/e/x", "dood", "VF")))
        val odd = Fake("playmogo.com", res("embed_playmogo.html"), "RELOAD")
        assertNull(DoodStreamExtractor(odd).extract(EmbedLink("https://playmogo.com/e/x", "dood", "VF")))
    }

    @Test
    fun `domaines revendiques et veev exclu`() {
        val x = DoodStreamExtractor { null }
        for (h in listOf(
            "playmogo.com", "doply.net", "dooodster.com", "doodstream.com", "dood.wf", "d0000d.com", "d000d.com",
            "ds2play.com", "dsvplay.com", "ds2video.com", "myvidplay.com", "vide0.net", "all3do.com", "do7go.com", "d-s.io",
        )) assertTrue(x.canHandle("https://$h/e/abc"), h)
        for (h in listOf("veev.to", "poophq.com", "doods.to", "voe.sx", "vidzy.org", "lulustream.com"))
            assertFalse(x.canHandle("https://$h/e/abc"), h)
    }

    @Test
    fun `l hote est ancre sur le nom complet`() {
        val x = DoodStreamExtractor { null }
        for (h in listOf("playmogo.com", "doply.net", "dooodster.com", "d0000d.com", "www.doodstream.com"))
            assertTrue(x.canHandle("https://$h/e/abc"), h)
        for (h in listOf("doooood.example.org", "exemple-doooood.org", "mondoooodsite.fr", "notd0000d.evil.io"))
            assertFalse(x.canHandle("https://$h/e/abc"), h)
    }

    @Test
    fun `les hotes etrangers a deux d ne sont pas revendiques`() {
        val x = DoodStreamExtractor { null }
        for (h in listOf("dd.com", "dds.net", "dd.to", "dods.com"))
            assertFalse(x.canHandle("https://$h/e/abc"), h)
        for (h in listOf("dood.to", "doods.pro", "d0o0d.com", "do0od.com", "dooood.com", "ds2play.com", "dsvplay.com", "playmogo.com", "doply.net"))
            assertTrue(x.canHandle("https://$h/e/abc"), h)
    }
}
