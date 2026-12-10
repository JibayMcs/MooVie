package fr.moovie.tv.data.sources

import fr.moovie.tv.core.sources.model.EmbedLink
import fr.moovie.tv.core.sources.port.HttpGateway
import fr.moovie.tv.core.sources.port.HttpRequest
import fr.moovie.tv.core.sources.port.HttpResponse
import kotlinx.coroutines.test.runTest
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * Veev : la langue épinglée doit accompagner l'extraction **et** la lecture.
 *
 * Le CDN lie le jeton du flux à l'`Accept-Language` de la requête qui l'a obtenu
 * (même valeur que les autres extracteurs). Sans elle des deux côtés, le flux rendu
 * était refusé alors que l'URL était la bonne.
 */
class VeevHeadersTest {

    private fun res(name: String) = File("src/jvmCommonTest/resources/$name").readText()

    private class Fake(val route: (HttpRequest) -> HttpResponse?) : HttpGateway {
        val requests = mutableListOf<HttpRequest>()
        override suspend fun fetch(request: HttpRequest): HttpResponse? {
            requests += request
            return route(request)
        }
    }

    private val langue = "fr-FR,fr;q=0.9,en-US;q=0.8,en;q=0.7"

    @Test
    fun `veev epingle la langue sur la page, sur le dl et sur le flux rendu`() = runTest {
        val gw = Fake { r ->
            if ("/dl?" in r.url) HttpResponse(200, r.url, body = res("veev/dl.json"))
            else HttpResponse(200, r.url, body = res("veev/embed.html"))
        }
        val s = VeevExtractor(gw).extract(EmbedLink("https://veev.to/e/y4yg7fm57fyt", "veev", "VF"))!!

        assertEquals(langue, gw.requests.first { "/dl?" in it.url }.headers["Accept-Language"])
        assertEquals(langue, gw.requests.first { "/e/" in it.url }.headers["Accept-Language"])
        assertEquals(langue, s.headers["Accept-Language"])
    }

    @Test
    fun `veev rend au flux l'origine fixe de la lecture`() = runTest {
        val gw = Fake { r ->
            if ("/dl?" in r.url) HttpResponse(200, r.url, body = res("veev/dl.json"))
            else HttpResponse(200, r.url, body = res("veev/embed.html"))
        }
        // Un lien doods ou poophq est joué avec l'origine veev.to, celle du CDN partagé.
        val s = VeevExtractor(gw).extract(EmbedLink("https://doods.to/e/y4yg7fm57fyt", "veev", "VF"))!!

        assertEquals("https://veev.to/", s.headers["Referer"])
        assertEquals("https://veev.to", s.headers["Origin"])
    }
}
