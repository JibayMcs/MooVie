package fr.moovie.tv.data.sources

import fr.moovie.tv.core.sources.model.EmbedLink
import fr.moovie.tv.core.sources.model.MediaRef
import fr.moovie.tv.core.sources.port.HttpGateway
import fr.moovie.tv.core.sources.port.HttpRequest
import fr.moovie.tv.core.sources.port.HttpResponse
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * vixsrc - **sans réseau**. Les fixtures reprennent la forme mesurée au curl le
 * 01/12/2026 (API `/api/movie/{tmdb}`, page d'embed avec `window.masterPlaylist`,
 * master à pistes `ita` + `eng`).
 */
class VixsrcProviderTest {

    private val page = """
        window.masterPlaylist = {
            params: {
                'token': 'abc123',
                'expires': '1801268711',
                'asn': '',
            },
            url: 'https://vixsrc.to/playlist/170060',
        }
    """.trimIndent()

    private val master = """
        #EXTM3U
        #EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="audio",NAME="Italian",DEFAULT=NO,LANGUAGE="ita",URI="a"
        #EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="audio",NAME="English",DEFAULT=YES,LANGUAGE="eng",URI="b"
        #EXT-X-MEDIA:TYPE=SUBTITLES,GROUP-ID="subs",NAME="French",LANGUAGE="fre",URI="c"
    """.trimIndent()

    private class Fake(private val routes: List<Pair<String, String>>) : HttpGateway {
        override suspend fun fetch(request: HttpRequest): HttpResponse? {
            val body = routes.firstOrNull { request.url.contains(it.first) }?.second
                ?: return HttpResponse(404, request.url)
            return HttpResponse(200, request.url, body = body)
        }
    }

    private fun gateway(masterBody: String = master) = Fake(
        listOf(
            "/api/movie/550" to """{"src":"\/embed\/170060?token=x&expires=1"}""",
            "/api/tv/1396/1/2" to """{"src":"\/embed\/170060?token=x&expires=1"}""",
            "/embed/170060" to page,
            "/playlist/170060" to masterBody,
        ),
    )

    @Test
    fun `un film anglophone rend un lien VO sur la piste anglaise`() = runTest {
        val links = VixsrcProvider(gateway())
            .sourcesFor(MediaRef.Movie(550, "Fight Club", "1999", originalLanguage = "en"))

        assertEquals(1, links.size)
        assertEquals("VO", links[0].language)
        assertEquals("vixsrc", links[0].hoster)
        assertEquals("https://vixsrc.to/playlist/170060?token=abc123&expires=1801268711#audio=en", links[0].url)
    }

    @Test
    fun `un episode passe par la route tv`() = runTest {
        val links = VixsrcProvider(gateway())
            .sourcesFor(MediaRef.Episode(1396, "Breaking Bad", "2008", 1, 2, originalLanguage = "en"))
        assertEquals(listOf("VO"), links.map { it.language })
    }

    @Test
    fun `l'anglais d'un film coreen n'est pas la VO`() = runTest {
        val links = VixsrcProvider(gateway())
            .sourcesFor(MediaRef.Movie(550, "Parasite", originalLanguage = "ko"))
        assertTrue(links.isEmpty())
    }

    @Test
    fun `langue originale inconnue - rien n'est emis`() = runTest {
        assertTrue(VixsrcProvider(gateway()).sourcesFor(MediaRef.Movie(550, "X")).isEmpty())
    }

    @Test
    fun `catalogue muet - liste vide`() = runTest {
        val links = VixsrcProvider(Fake(emptyList()))
            .sourcesFor(MediaRef.Movie(550, "X", originalLanguage = "en"))
        assertTrue(links.isEmpty())
    }

    @Test
    fun `l'extracteur retire le fragment et transmet la piste`() = runTest {
        val link = EmbedLink(
            url = "https://vixsrc.to/playlist/170060?token=abc&expires=1#audio=en",
            hoster = "vixsrc",
            language = "VO",
        )
        val extractor = VixsrcExtractor()
        assertTrue(extractor.canHandle(link.url))
        val stream = assertNotNull(extractor.extract(link))
        assertEquals("https://vixsrc.to/playlist/170060?token=abc&expires=1", stream.url)
        assertEquals("en", stream.audioLanguage)
    }

    @Test
    fun `codes de langue ISO 639-2 ramenes a 639-1`() {
        assertEquals(listOf("it", "en"), VixsrcProvider.audioLanguagesOf(master))
        assertEquals("ja", VixsrcProvider.iso1("jpn"))
    }

    @Test
    fun `variantes B et T ISO 639-2 ramenees a 639-1`() {
        val attendu = mapOf(
            "fre" to "fr", "fra" to "fr",
            "ger" to "de", "deu" to "de",
            "dut" to "nl", "nld" to "nl",
            "chi" to "zh", "zho" to "zh",
            "cze" to "cs", "ces" to "cs",
            "gre" to "el", "ell" to "el",
            "per" to "fa", "fas" to "fa",
            "rum" to "ro", "ron" to "ro",
            "slo" to "sk", "slk" to "sk",
            "alb" to "sq", "sqi" to "sq",
            "arm" to "hy", "hye" to "hy",
            "baq" to "eu", "eus" to "eu",
            "bur" to "my", "mya" to "my",
            "geo" to "ka", "kat" to "ka",
            "ice" to "is", "isl" to "is",
            "mac" to "mk", "mkd" to "mk",
            "mao" to "mi", "mri" to "mi",
            "may" to "ms", "msa" to "ms",
            "wel" to "cy", "cym" to "cy",
            "tib" to "bo", "bod" to "bo",
        )
        for ((codeB, lang) in attendu) {
            assertEquals(lang, VixsrcProvider.iso1(codeB), codeB)
        }
    }

    @Test
    fun `langue ISO 639-2 inconnue non etiquetee`() {
        // Aucune troncature : `pol` ne doit pas devenir `po`, ni `dut` `du`.
        assertNull(VixsrcProvider.iso1("xyz"))
        assertNull(VixsrcProvider.iso1("tlh"))
        assertEquals(listOf("it"), VixsrcProvider.audioLanguagesOf(
            """
            #EXTM3U
            #EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="a",LANGUAGE="ita",NAME="ita"
            #EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="a",LANGUAGE="xyz",NAME="xyz"
            """.trimIndent(),
        ))
    }

    @Test
    fun `PurStream reste en tete du registre et vidapi en est absent`() {
        assertEquals("purstream", ProviderRegistry.all.first().name)
        assertTrue(ProviderRegistry.all.none { it.name == "vidapi" })
        assertTrue(ProviderRegistry.all.any { it.name == "vixsrc" })
    }

    @Test
    fun `jeton et expiration hors jeu de caracteres d URL rendent null`() {
        fun page(token: String, expires: String) =
            "window.masterPlaylist = { params: { 'token': '$token', 'expires': '$expires' }, url: 'https://vixsrc.to/playlist/1' }"
        assertEquals(
            "https://vixsrc.to/playlist/1?token=ab-C_1.2~x&expires=1700000000",
            VixsrcProvider.masterUrlOf(page("ab-C_1.2~x", "1700000000")),
        )
        assertNull(VixsrcProvider.masterUrlOf(page("a&b=c", "1700000000")))
        assertNull(VixsrcProvider.masterUrlOf(page("abc", "17 00")))
    }
}
