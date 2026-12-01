package fr.moovie.tv.data.sources

import fr.moovie.tv.core.sources.model.EmbedLink
import fr.moovie.tv.core.sources.port.HttpGateway
import fr.moovie.tv.core.sources.port.HttpRequest
import fr.moovie.tv.core.sources.port.HttpResponse
import kotlinx.coroutines.test.runTest
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * LuluStream après la mort de `luluvdo.com` (NXDOMAIN au 19/11/2026) : les
 * catalogues servent toujours l'ancien domaine, le chemin `/e/<id>` vit sur
 * `lulustream.com` (301 vers `lplaygo.com`). Page relevée en réel, réduite à son
 * script empaqueté.
 */
class LuluExtractorTest {

    private val page = File("src/jvmCommonTest/resources/lulu/embed_lplaygo.html").readText()

    /** Seuls les hôtes de [alive] répondent ; les autres échouent comme un NXDOMAIN. */
    private class Fake(private val alive: Map<String, String>) : HttpGateway {
        val requested = mutableListOf<String>()
        override suspend fun fetch(request: HttpRequest): HttpResponse? {
            requested += request.url
            val body = alive.entries.firstOrNull { request.url.startsWith(it.key) }?.value ?: return null
            return HttpResponse(200, "https://lplaygo.com/e/vbw0yjo7001s", body = body)
        }
    }

    @Test
    fun `un lien luluvdo mort est resolu par le miroir`() = runTest {
        val gw = Fake(mapOf("https://lulustream.com" to page))
        val s = LuluExtractor(gw).extract(EmbedLink("https://luluvdo.com/e/vbw0yjo7001s", "luluvdo", "VF"))
        assertTrue(s!!.url.startsWith("https://dej02es2pfpm.tnmr.org/hls2/02/03013/vbw0yjo7001s_h/master.m3u8?t="), s.url)
        assertEquals("https://lulustream.com/e/vbw0yjo7001s", gw.requested.first())
        assertEquals("VF", s.language)
    }

    @Test
    fun `aucun miroir ne repond rend null`() = runTest {
        assertNull(LuluExtractor(Fake(emptyMap())).extract(EmbedLink("https://luluvdo.com/e/x", "luluvdo", "VF")))
    }

    @Test
    fun `l ordre des candidats`() {
        assertEquals(
            listOf("https://lulustream.com/e/a", "https://lplaygo.com/e/a", "https://luluvdo.com/e/a"),
            LuluExtractor.candidates("https://luluvdo.com/e/a"),
        )
        assertEquals(
            listOf("https://lulustream.com/e/a", "https://lplaygo.com/e/a"),
            LuluExtractor.candidates("https://lulustream.com/e/a"),
        )
    }
}
