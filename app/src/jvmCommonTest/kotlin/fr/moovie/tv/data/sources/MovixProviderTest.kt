package fr.moovie.tv.data.sources

import fr.moovie.tv.core.sources.model.MediaRef
import fr.moovie.tv.core.sources.port.HttpGateway
import fr.moovie.tv.core.sources.port.HttpRequest
import fr.moovie.tv.core.sources.port.HttpResponse
import fr.moovie.tv.data.store.useFileStores
import fr.moovie.tv.data.store.useInMemoryStores
import kotlinx.coroutines.test.runTest
import java.io.File
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** Movix - **sans réseau**, sur des réponses réelles relevées le 01/12/2026 (`resources/movix/`). */
class MovixProviderTest {

    @BeforeTest
    fun magasinsEnMemoire() {
        useInMemoryStores()
        DomainBook.oublie()
    }

    @AfterTest
    fun magasinsSurFichier() {
        DomainBook.oublie()
        useFileStores()
    }

    private fun fixture(name: String): String {
        val f = File("src/jvmCommonTest/resources/movix/$name")
        check(f.exists()) { "fixture $name absente (${f.absolutePath})" }
        return f.readText()
    }

    private class Fake(private val bodies: Map<String, String>) : HttpGateway {
        val requested = mutableListOf<HttpRequest>()
        override suspend fun fetch(request: HttpRequest): HttpResponse? {
            requested += request
            val hit = bodies.entries.firstOrNull { request.url.contains(it.key) } ?: return HttpResponse(404, request.url)
            return HttpResponse(200, request.url, body = hit.value)
        }
    }

    @Test
    fun `un episode fusionne les trois routes avec leur langue et leur origine`() = runTest {
        val gw = Fake(bodies = mapOf(
            "/api/cpasmal/tv/31917/7/5?episode=5" to fixture("pll_cpasmal.json"),
            "/api/links/tv/31917?season=7&episode=5" to fixture("pll_links.json"),
            "/api/tmdb/tv/31917?season=7&episode=5" to fixture("pll_tmdb.json"),
        ))
        val links = MovixProvider(gw).sourcesFor(MediaRef.Episode(31917, "Pretty Little Liars", null, 7, 5))

        val cp = links.filter { it.variant == "movix · cpasmal" }
        assertEquals(8, cp.count { it.language == "VF" })
        assertEquals(8, cp.count { it.language == "VOSTFR" })
        assertTrue(cp.any { it.hoster == "ralphysuccessfull" && it.language == "VF" })

        val communautaire = links.filter { it.variant == "movix · liens" }
        assertEquals(2, communautaire.size)
        assertTrue(communautaire.all { it.language == null })

        val multi = links.filter { it.variant == "movix · multi" }
        assertTrue(multi.isNotEmpty() && multi.all { it.language == "VF" })
        assertTrue(multi.all { it.url.startsWith("https://") }) // vidmoly http:// promu
        assertEquals(links.size, links.map { it.url }.toSet().size)
        assertFalse(gw.requested.any { it.url.contains("vodix") || it.url.contains("vip", ignoreCase = true) })
    }

    @Test
    fun `un film tolere un 404 cpasmal et garde mp4 direct et liens multi`() = runTest {
        val gw = Fake(bodies = mapOf(
            "/api/links/movie/550" to fixture("fc_links.json"),
            "/api/tmdb/movie/550" to fixture("fc_tmdb.json"),
        ))
        val links = MovixProvider(gw).sourcesFor(MediaRef.Movie(550, "Fight Club"))
        assertTrue(links.none { it.variant == "movix · cpasmal" })
        assertTrue(links.any { it.url.endsWith(".mp4") && it.variant == "movix · liens" })
        assertTrue(links.any { it.hoster == "uqload" && it.language == "VF" && it.variant == "movix · multi" })
        assertTrue(links.any { it.hoster == "bysebuho" && it.language == null })
    }

    @Test
    fun `une reponse 202 en preparation est ignoree`() = runTest {
        val gw = HttpGateway { HttpResponse(202, it.url, body = """{"pending":true}""") }
        assertTrue(MovixProvider(gw).sourcesFor(MediaRef.Movie(550, "Fight Club")).isEmpty())
    }

    @Test
    fun `les langues suivent les regles de Movix`() {
        assertEquals("VOSTFR", MovixProvider.languageOf("VOSTFR"))
        assertEquals("VF", MovixProvider.languageOf("French"))
        assertEquals("VO", MovixProvider.languageOf("English"))
        assertEquals(null, MovixProvider.languageOf("Deutsch"))
    }
}
