package fr.moovie.tv.data.sources

import fr.moovie.tv.core.sources.model.EmbedLink
import fr.moovie.tv.core.sources.model.PlayableStream
import fr.moovie.tv.core.sources.model.StreamFormat
import fr.moovie.tv.core.sources.port.HttpGateway
import fr.moovie.tv.core.sources.port.HttpMethod
import fr.moovie.tv.core.sources.port.HttpRequest
import fr.moovie.tv.core.sources.port.HttpResponse
import fr.moovie.tv.data.trailer.DashManifestStore
import fr.moovie.tv.data.trailer.YoutubeTrailerExtractor
import java.nio.file.Files
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread
import kotlin.coroutines.resume
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import okio.FileSystem
import okio.ForwardingFileSystem
import okio.Path
import okio.Path.Companion.toOkioPath

/**
 * La résolution et la sonde ne travaillent jamais sur le fil de l'appelant.
 *
 * Mesuré sur la box émulée (22/12/2026) : à l'ouverture d'un panneau de 28 sources,
 * le fil principal consommait 7,2 s de processeur en 40 s. OkHttp est asynchrone,
 * donc la coroutine reprenait sur Main et toute l'analyse des pages y tournait.
 *
 * L'appelant est ici un dispatcher à un seul fil, comme Main. La fausse passerelle
 * répond depuis un **autre** fil, comme OkHttp : c'est la reprise après réponse,
 * donc l'analyse de ce qui vient d'arriver, que la requête suivante trahit. D'où des
 * scénarios à deux requêtes au moins.
 */
class MainSafetySourcesTest {

    private val executeur: ExecutorService = Executors.newSingleThreadExecutor { Thread(it, "faux-main") }
    private val fauxMain = executeur.asCoroutineDispatcher()

    /** Rend la passerelle d'origine : elle est partagée par tous les tests de la JVM. */
    private val passerelleOrigine = PasserelleExtracteurs.suivante

    @AfterTest
    fun range() {
        PasserelleExtracteurs.suivante = passerelleOrigine
        fauxMain.close()
    }

    /** Note le fil de chaque appel, puis répond depuis un fil étranger. */
    private class PasserelleEspion(private val repond: (HttpRequest) -> HttpResponse?) : HttpGateway {
        val fils = ConcurrentLinkedQueue<Thread>()
        val requetes = ConcurrentLinkedQueue<HttpRequest>()

        override suspend fun fetch(request: HttpRequest): HttpResponse? {
            fils += Thread.currentThread()
            requetes += request
            return suspendCancellableCoroutine { cont ->
                thread(name = "faux-okhttp") { cont.resume(repond(request)) }
            }
        }
    }

    /**
     * Lance [travail] depuis le faux fil principal et vérifie qu'aucune requête n'en
     * est partie, puis que l'appelant, lui, y est bien revenu : c'est ce retour qui
     * laisse les ViewModel modifier leur état sans verrou.
     */
    private fun <T> depuisFauxMain(
        espion: PasserelleEspion,
        requetesAttendues: Int,
        travail: suspend () -> T,
    ): T = runBlocking(fauxMain) {
        val filAppelant = Thread.currentThread()
        val resultat = travail()
        assertSame(filAppelant, Thread.currentThread(), "l'appelant doit reprendre sur son propre fil")
        assertEquals(requetesAttendues, espion.fils.size, "le scénario n'a pas joué toutes ses requêtes")
        espion.fils.zip(espion.requetes).forEach { (fil, requete) ->
            assertFalse(fil === filAppelant, "${requete.method} ${requete.url} traité sur le fil de l'appelant")
        }
        resultat
    }

    private val hls = PlayableStream(url = "https://cdn.example/v/master.m3u8", format = StreamFormat.HLS)
    private val mp4 = PlayableStream(url = "https://cdn.example/v/film.mp4", format = StreamFormat.MP4)

    private fun reponse(requete: HttpRequest, corps: String? = null, statut: Int = 200) = HttpResponse(
        status = statut,
        url = requete.url,
        headers = mapOf("Content-Type" to "application/vnd.apple.mpegurl"),
        body = corps,
    )

    @Test
    fun `resolve ne travaille pas sur le fil de l'appelant`() {
        // Hôte inconnu : les renifleurs lisent la page. Elle redirige, il y a donc
        // une analyse entre la première et la seconde requête.
        val espion = PasserelleEspion { requete ->
            if ("/e/depart" in requete.url) {
                HttpResponse(302, requete.url, mapOf("Location" to "https://hote-inconnu.example/e/arrivee"))
            } else {
                reponse(requete, """<script>jwplayer("v").setup({sources:[{file:"x"}]})</script>""")
            }
        }
        PasserelleExtracteurs.suivante = espion

        depuisFauxMain(espion, requetesAttendues = 3) {
            ExtractorRegistry.resolve(EmbedLink("https://hote-inconnu.example/e/depart", hoster = ""))
        }
    }

    @Test
    fun `isStreamPlayable ne travaille pas sur le fil de l'appelant`() {
        val espion = PasserelleEspion { requete ->
            when {
                requete.method == HttpMethod.HEAD -> reponse(requete, statut = 403)
                requete.binary -> reponse(requete, statut = 206)
                requete.url == hls.url -> reponse(requete, "#EXTM3U\n#EXT-X-STREAM-INF:BANDWIDTH=1\nv.m3u8")
                else -> reponse(requete, "#EXTM3U\n#EXTINF:6000.0,\ns.ts\n#EXT-X-ENDLIST")
            }
        }

        // HEAD, GET borné, master, variante.
        val jouable = depuisFauxMain(espion, requetesAttendues = 4) {
            isStreamPlayable(hls, expectedMinutes = 100, http = espion)
        }
        assertTrue(jouable)
    }

    @Test
    fun `verifierFlux ne travaille pas sur le fil de l'appelant`() {
        val espion = PasserelleEspion { requete ->
            reponse(requete, statut = if (requete.method == HttpMethod.HEAD) 405 else 206)
        }

        val verdict = depuisFauxMain(espion, requetesAttendues = 2) { verifierFlux(hls, espion) }
        assertEquals(VerdictFlux.Jouable, verdict)
    }

    @Test
    fun `streamHeights ne travaille pas sur le fil de l'appelant`() {
        // MP4 sans `moov` en tête : l'en-tête est analysé, puis la queue demandée.
        val mp4Muet = PasserelleEspion { HttpResponse(206, it.url, bytes = ByteArray(64)) }
        depuisFauxMain(mp4Muet, requetesAttendues = 2) { streamHeights(mp4, mp4Muet) }

        val master = PasserelleEspion { reponse(it, MASTER) }
        val hauteurs = depuisFauxMain(master, requetesAttendues = 1) { streamHeights(hls, master) }
        assertEquals(listOf(1080, 720), hauteurs)
    }

    @Test
    fun `streamQuality ne travaille pas sur le fil de l'appelant`() {
        val master = PasserelleEspion { reponse(it, MASTER) }
        assertNotNull(depuisFauxMain(master, requetesAttendues = 1) { streamQuality(hls, master) })
    }

    /**
     * Aucun client ne donne de flux entier : les quatre réponses sont décodées, puis le
     * manifeste est fabriqué et écrit. Le magasin compte aussi, sa construction demande
     * le dossier de cache à la plateforme.
     */
    @Test
    fun `la bande-annonce ne travaille pas sur le fil de l'appelant`() {
        val dossier = Files.createTempDirectory("moovie-bande-annonce").toFile()
        try {
            val espion = PasserelleEspion { reponse(it, PISTES_SEPAREES) }
            val filsDisque = ConcurrentLinkedQueue<Thread>()
            val fs = object : ForwardingFileSystem(FileSystem.SYSTEM) {
                override fun onPathParameter(path: Path, functionName: String, parameterName: String): Path {
                    filsDisque += Thread.currentThread()
                    return path
                }
            }
            val filsMagasin = ConcurrentLinkedQueue<Thread>()

            val (filAppelant, resolution) = depuisFauxMain(espion, requetesAttendues = 4) {
                val extracteur = YoutubeTrailerExtractor(espion) {
                    filsMagasin += Thread.currentThread()
                    DashManifestStore(dossier.toOkioPath(), fs)
                }
                Thread.currentThread() to extracteur.resolveDetailed("abcdefghijk")
            }

            assertEquals(StreamFormat.DASH, assertNotNull(resolution).stream.format)
            assertEquals(1, filsMagasin.size)
            assertFalse(filAppelant in filsMagasin, "magasin construit sur le fil de l'appelant")
            assertTrue(filsDisque.isNotEmpty(), "le manifeste n'a pas été écrit")
            assertFalse(filAppelant in filsDisque, "accès disque sur le fil de l'appelant")
        } finally {
            dossier.deleteRecursively()
        }
    }

    /**
     * Changer de dispatcher ne doit ni retenir l'annulation ni la déguiser en échec :
     * la requête en cours est coupée, et rien ne s'exécute après l'appel.
     */
    @Test
    fun `l'annulation traverse la resolution et la sonde`() {
        val appels = listOf<suspend (HttpGateway) -> Unit>(
            { ExtractorRegistry.resolve(EmbedLink("https://hote-inconnu.example/e/abc", hoster = "")) },
            { isStreamPlayable(hls, http = it) },
            { verifierFlux(hls, it) },
            { streamHeights(hls, it) },
            { streamQuality(hls, it) },
            { YoutubeTrailerExtractor(it).resolveDetailed("abcdefghijk") },
        )
        for (appel in appels) runBlocking {
            val partie = CompletableDeferred<Unit>()
            val coupee = AtomicBoolean(false)
            val suite = AtomicBoolean(false)
            val muette = HttpGateway {
                partie.complete(Unit)
                try {
                    awaitCancellation()
                } finally {
                    coupee.set(true)
                }
            }
            PasserelleExtracteurs.suivante = muette
            val tache = launch(fauxMain) {
                appel(muette)
                suite.set(true)
            }
            withTimeout(DELAI_MS) {
                partie.await()
                tache.cancelAndJoin()
            }
            assertTrue(tache.isCancelled)
            assertTrue(coupee.get(), "la requête en cours doit être coupée")
            assertFalse(suite.get(), "l'appelant annulé ne doit pas continuer")
        }
    }

    /**
     * Le lecteur coflix rappelle le registre depuis son propre extracteur. Plus de
     * résolutions imbriquées que de fils dans le pool d'E/S (64 sur la JVM) : si l'une
     * tenait un fil en attendant l'autre, rien n'aboutirait.
     */
    @Test
    fun `la resolution imbriquee ne s'interbloque pas`() {
        val espion = PasserelleEspion { requete ->
            if ("/api/public/resolve" in requete.url) {
                reponse(requete, """{"ok":true,"url":"https://hote-inconnu.example/e/abc"}""")
            } else {
                null
            }
        }
        PasserelleExtracteurs.suivante = espion

        runBlocking {
            withTimeout(DELAI_MS) {
                withContext(fauxMain) {
                    List(IMBRIQUEES) {
                        async { ExtractorRegistry.resolve(EmbedLink("https://coflix.upn.one/#abc$it", "coflix")) }
                    }.awaitAll()
                }
            }
        }
        assertEquals(
            IMBRIQUEES,
            espion.requetes.count { it.url == "https://hote-inconnu.example/e/abc" },
            "chaque lien nommé par le lecteur doit être résolu à son tour",
        )
    }

    private companion object {
        const val DELAI_MS = 20_000L
        const val IMBRIQUEES = 150

        /** Réponse sans flux entier : une piste vidéo et une piste audio à assembler. */
        const val PISTES_SEPAREES = """{"playabilityStatus":{"status":"OK"},"streamingData":{"adaptiveFormats":[
            {"itag":136,"url":"https://cdn.example/v","mimeType":"video/mp4; codecs=\"avc1.4d401f\"","height":720,
             "initRange":{"start":"0","end":"9"},"indexRange":{"start":"10","end":"19"},"approxDurationMs":"60000"},
            {"itag":140,"url":"https://cdn.example/a","mimeType":"audio/mp4; codecs=\"mp4a.40.2\"","bitrate":128000,
             "initRange":{"start":"0","end":"9"},"indexRange":{"start":"10","end":"19"},"approxDurationMs":"60000"}
            ]}}"""

        const val MASTER = "#EXTM3U\n" +
            "#EXT-X-STREAM-INF:BANDWIDTH=5000000,RESOLUTION=1920x1080\nhaut.m3u8\n" +
            "#EXT-X-STREAM-INF:BANDWIDTH=2000000,RESOLUTION=1280x720\nbas.m3u8\n"
    }
}
