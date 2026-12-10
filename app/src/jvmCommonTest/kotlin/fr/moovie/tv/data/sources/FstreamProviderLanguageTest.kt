package fr.moovie.tv.data.sources

import fr.moovie.tv.core.sources.model.MediaRef
import fr.moovie.tv.core.sources.port.HttpGateway
import fr.moovie.tv.core.sources.port.HttpRequest
import fr.moovie.tv.core.sources.port.HttpResponse
import fr.moovie.tv.data.store.useFileStores
import fr.moovie.tv.data.store.useInMemoryStores
import kotlinx.coroutines.test.runTest
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/**
 * Étiquette de langue de french-stream - **sans réseau**, sur des réponses à la
 * forme relevée le 09/12/2026 (identifiants d'embed factices).
 *
 * Les films sont rangés sous `default`, `vff`, `vfq` ; les épisodes sous `vf`,
 * `vostfr`, `vo`. `voeng` est l'anglais : il n'est la VO que d'un titre
 * d'origine anglaise. Une clé inconnue ne doit plus inventer de langue.
 */
class FstreamProviderLanguageTest {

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

    private val recherche = """
        <div class="search-item" onclick="location.href='/9841-film-factice-film-streaming-complet-vf.html'">
          <div class="search-title">Film factice (1999)</div>
        </div>
        <div class="search-item" onclick="location.href='/7777-serie-factice-saison-1.html'">
          <div class="search-title">Série factice - Saison 1</div>
        </div>
    """.trimIndent()

    private val film = """
        {"players":{
          "vidzy":{"default":"https://vidzy.org/embed-aaaaaaaaaaaa.html","vff":"https://vidzy.org/embed-bbbbbbbbbbbb.html",
                   "vfq":"https://vidzy.org/embed-cccccccccccc.html"},
          "voe":{"voeng":"https://voe.sx/e/dddddddddddd","multi":"https://voe.sx/e/eeeeeeeeeeee",
                 "vostfr_hd":"https://voe.sx/e/ffffffffffff"}},
         "meta":{},"cast":[]}
    """.trimIndent()

    private val episodes = """
        {"vf":{"1":{"vidzy":"https://vidzy.org/embed-gggggggggggg.html"}},
         "vostfr":{"1":{"vidzy":"https://vidzy.org/embed-hhhhhhhhhhhh.html"}},
         "vo":{"1":{"vidzy":"https://vidzy.org/embed-iiiiiiiiiiii.html"}}}
    """.trimIndent()

    private class Fake(private val routes: Map<String, String>) : HttpGateway {
        override suspend fun fetch(request: HttpRequest): HttpResponse? {
            val body = routes.entries.firstOrNull { it.key in request.url }?.value
                ?: return HttpResponse(404, request.url)
            return HttpResponse(200, request.url, body = body)
        }
    }

    private fun provider() = FstreamProvider(
        Fake(
            mapOf(
                "/engine/ajax/search.php" to recherche,
                "/engine/ajax/film_api.php?id=9841" to film,
                "/engine/ajax/episodes_p.php?id=7777" to episodes,
            ),
        ),
    )

    private fun List<fr.moovie.tv.core.sources.model.EmbedLink>.langues() =
        associate { it.url.substringAfterLast('/').removePrefix("embed-").take(12) to it.language }

    @Test
    fun `film d origine anglaise - voeng est la VO, une cle inconnue n a pas de langue`() = runTest {
        val langues = provider().sourcesFor(MediaRef.Movie(1, "Film factice", "1999", "en")).langues()
        assertEquals("VF", langues["aaaaaaaaaaaa"])
        assertEquals("VF", langues["bbbbbbbbbbbb"])
        assertEquals("VF", langues["cccccccccccc"])
        assertEquals("VO", langues["dddddddddddd"])
        assertNull(langues["eeeeeeeeeeee"])
        assertEquals("VOSTFR", langues["ffffffffffff"])
    }

    @Test
    fun `film francais - l anglais est un doublage, pas la VO`() = runTest {
        val langues = provider().sourcesFor(MediaRef.Movie(1, "Film factice", "1999", "fr")).langues()
        assertNull(langues["dddddddddddd"])
        assertEquals("VF", langues["aaaaaaaaaaaa"])
    }

    @Test
    fun `episode - les trois rayons du site gardent leur langue`() = runTest {
        val langues = provider()
            .sourcesFor(MediaRef.Episode(2, "Série factice", null, 1, 1, "ja")).langues()
        assertEquals(
            mapOf("gggggggggggg" to "VF", "hhhhhhhhhhhh" to "VOSTFR", "iiiiiiiiiiii" to "VO"),
            langues,
        )
    }

    @Test
    fun `cles de version - table complete`() {
        assertEquals("VF", FstreamProvider.mapLanguage("DEFAULT", null))
        assertEquals("VF", FstreamProvider.mapLanguage("premium", null))
        assertEquals("VOSTFR", FstreamProvider.mapLanguage("vostfr_hd", null))
        assertEquals("VO", FstreamProvider.mapLanguage("vo", null))
        assertNull(FstreamProvider.mapLanguage("voeng", null))
        assertEquals("VO", FstreamProvider.mapLanguage("voeng", "EN"))
        assertNull(FstreamProvider.mapLanguage("multi", "en"))
        assertNull(FstreamProvider.mapLanguage("", "en"))
    }
}
