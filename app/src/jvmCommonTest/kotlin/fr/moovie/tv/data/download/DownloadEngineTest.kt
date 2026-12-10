package fr.moovie.tv.data.download

import fr.moovie.tv.core.sources.model.PlayableStream
import fr.moovie.tv.core.sources.model.StreamFormat
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import okio.FileSystem
import okio.Path
import okio.Path.Companion.toOkioPath
import java.io.File
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Le moteur, éprouvé **sans réseau ni hébergeur**.
 *
 * Deux mécaniques ne peuvent pas se vérifier à la main : la reprise après
 * coupure, et la re-résolution quand l'URL expire en cours de route. Toutes deux
 * ne se déclenchent qu'au bout de plusieurs gigaoctets ou de deux heures.
 */
class DownloadEngineTest {

    private val root = File(System.getProperty("java.io.tmpdir"), "moovie-dl-test-${System.nanoTime()}")

    @AfterTest
    fun clean() {
        root.deleteRecursively()
    }

    private val playlist = """
        #EXTM3U
        #EXTINF:10.0,
        seg0.ts
        #EXTINF:10.0,
        seg1.ts
        #EXT-X-ENDLIST
    """.trimIndent()

    /** Écrit un contenu fabriqué, et retient ce qu'on lui a demandé. */
    private class FakeFetcher(
        private val bodies: Map<String, String>,
        private val failOn: Set<String> = emptySet(),
    ) : ByteFetcher {
        val calls = mutableListOf<String>()
        val headersSeen = mutableListOf<Map<String, String>>()
        var failuresLeft = failOn.size

        override suspend fun fetch(
            url: String,
            headers: Map<String, String>,
            target: Path,
            onProgress: suspend (recus: Long, total: Long) -> Unit,
        ): Long {
            calls += url
            headersSeen += headers
            if (url in failOn && failuresLeft > 0) {
                failuresLeft--
                throw java.io.IOException("HTTP 403 sur $url")
            }
            val body = bodies[url] ?: "octets-de-$url"
            target.parent?.let(FileSystem.SYSTEM::createDirectories)
            FileSystem.SYSTEM.write(target) { writeUtf8(body) }
            val taille = FileSystem.SYSTEM.metadataOrNull(target)?.size ?: 0L
            // Un vrai transfert rend compte pendant qu'il coule, pas seulement
            // à la fin : c'est ce que le moteur doit relayer.
            onProgress(taille / 2, taille)
            onProgress(taille, taille)
            return taille
        }
    }

    private fun engine(
        fetcher: ByteFetcher,
        resolver: StreamResolver = StreamResolver { _, _ -> null },
        seen: MutableList<Download> = mutableListOf(),
    ) = engineWith(fetcher, resolver, seen)

    private fun engineWith(
        fetcher: ByteFetcher,
        resolver: StreamResolver,
        seen: MutableList<Download>,
        /** Octets libres annoncés par le volume. Par défaut : de la place. */
        freeSpace: (Path) -> Long = { Long.MAX_VALUE },
    ) = DownloadEngine(
        fetcher = fetcher,
        progress = { seen += it },
        resolver = resolver,
        dirFor = { root.toOkioPath() / safeName(it) },
        freeSpace = freeSpace,
        // Pas d'affiche en test : la version de production écrirait dans le
        // dossier réel des téléchargements et interrogerait TMDB.
        posterFetcher = { _, _, _, _ -> null },
    )

    /** Aucun temporaire de playlist ne doit survivre au téléchargement. */
    private fun assertNoTempPlaylist() {
        // Le dossier du titre *et* la racine : un temporaire écrit à la racine
        // (l'ancien emplacement, dans les données réelles) doit aussi être vu.
        val restants = (File(root, safeName(download.key)).listFiles().orEmpty().toList() + root.listFiles().orEmpty().toList())
            .map { it.name }
            ?.filter { it.startsWith("playlist-") && it.endsWith(".m3u8") }
            .orEmpty()
        assertTrue(restants.isEmpty(), "temporaires de playlist restés sur le disque : $restants")
    }

    private val stream = PlayableStream(
        url = "https://cdn.example.com/v/stream.m3u8",
        format = StreamFormat.HLS,
        headers = mapOf("Referer" to "https://hote.example.com/"),
    )

    private val download = Download(key = "tv:1:s1e1", title = "Série", language = "VF")

    @Test
    fun `un flux hls produit un dossier lisible hors ligne`() = runTest {
        val fetcher = FakeFetcher(mapOf(stream.url to playlist))

        val outcome = engine(fetcher).run(download, stream)

        assertTrue(outcome is DownloadOutcome.Done)
        val dir = File(root, safeName(download.key))
        assertTrue(File(dir, "stream.m3u8").exists())
        assertTrue(File(dir, "seg00000.ts").exists())
        assertTrue(File(dir, "seg00001.ts").exists())
        // La playlist locale ne doit plus désigner l'extérieur, sinon le dossier
        // ne se lit qu'en ligne — c'est-à-dire pas du tout.
        assertFalse("cdn.example.com" in File(dir, "stream.m3u8").readText())
        assertNoTempPlaylist()
    }

    /** Les en-têtes de la source suivent chaque segment, sinon l'hébergeur refuse. */
    @Test
    fun `les en-tetes accompagnent chaque segment`() = runTest {
        val fetcher = FakeFetcher(mapOf(stream.url to playlist))

        engine(fetcher).run(download, stream)

        assertTrue(fetcher.headersSeen.all { it["Referer"] == "https://hote.example.com/" })
    }

    /**
     * La reprise : ce qui est déjà sur le disque ne se retélécharge pas. C'est
     * ce qui fait qu'une coupure ne coûte que le segment en cours.
     */
    @Test
    fun `un segment deja present n est pas retelecharge`() = runTest {
        val dir = File(root, safeName(download.key)).also { it.mkdirs() }
        File(dir, "seg00000.ts").writeText("déjà là")
        val fetcher = FakeFetcher(mapOf(stream.url to playlist))

        engine(fetcher).run(download, stream)

        assertFalse("https://cdn.example.com/v/seg0.ts" in fetcher.calls)
        assertTrue("https://cdn.example.com/v/seg1.ts" in fetcher.calls)
        assertEquals("déjà là", File(dir, "seg00000.ts").readText())
    }

    /**
     * L'expiration en cours de route. Un refus veut presque toujours dire que le
     * jeton a expiré : redemander une source coûte une requête, ne pas le faire
     * coûte tout ce qui a déjà été téléchargé.
     */
    @Test
    fun `un refus declenche une re-resolution`() = runTest {
        val segment = "https://cdn.example.com/v/seg1.ts"
        val fetcher = FakeFetcher(mapOf(stream.url to playlist), failOn = setOf(segment))
        var resolved = 0
        val resolver = StreamResolver { _, _ ->
            resolved++
            stream.copy(headers = mapOf("Referer" to "https://frais.example.com/"))
        }

        val outcome = engine(fetcher, resolver).run(download, stream)

        assertTrue(outcome is DownloadOutcome.Done)
        assertEquals(1, resolved)
        assertTrue(fetcher.headersSeen.last()["Referer"] == "https://frais.example.com/")
    }

    @Test
    fun `une playlist refusee echoue sans laisser de temporaire`() = runTest {
        val fetcher = FakeFetcher(mapOf(stream.url to playlist), failOn = setOf(stream.url))

        val outcome = engine(fetcher).run(download, stream)

        assertTrue(outcome is DownloadOutcome.Failed)
        assertNoTempPlaylist()
    }

    @Test
    fun `un temporaire orphelin est retire a la reprise`() = runTest {
        val dir = File(root, safeName(download.key)).also { it.mkdirs() }
        val orphelin = File(dir, "playlist-abc123.m3u8").also { it.writeText("reste") }
        val fetcher = FakeFetcher(mapOf(stream.url to playlist))

        val outcome = engine(fetcher).run(download, stream)

        assertTrue(outcome is DownloadOutcome.Done)
        assertFalse(orphelin.exists())
        assertNoTempPlaylist()
    }

    /** Sans source de repli, l'échec est rendu au lieu d'être avalé. */
    @Test
    fun `un refus sans re-resolution possible echoue proprement`() = runTest {
        val fetcher = FakeFetcher(
            mapOf(stream.url to playlist),
            failOn = setOf("https://cdn.example.com/v/seg0.ts"),
        )

        val outcome = engine(fetcher).run(download, stream)

        assertTrue(outcome is DownloadOutcome.Failed)
    }

    /** Une piste audio choisie vit hors des variantes : refus explicite, rien d'écrit. */
    @Test
    fun `un flux a piste audio choisie est refuse`() = runTest {
        val fetcher = FakeFetcher(mapOf(stream.url to playlist))

        val outcome = engine(fetcher).run(download, stream.copy(audioLanguage = "en"))

        assertTrue(outcome is DownloadOutcome.Failed)
        assertTrue(fetcher.calls.isEmpty())
    }

    /**
     * Des renditions audio à `URI` propre ne prouvent pas une vidéo muette : chez
     * fsvid, l'hébergeur wiflix et PurStream (mesuré le 23/10/2026), les segments
     * vidéo portent aussi l'audio. Refuser ces masters casserait des
     * téléchargements qui marchaient.
     */
    @Test
    fun `une master a renditions audio separees reste telechargeable`() = runTest {
        val master = """
            #EXTM3U
            #EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="a",LANGUAGE="fr",URI="audio/fr.m3u8"
            #EXT-X-STREAM-INF:BANDWIDTH=5000000,AUDIO="a"
            haut/index.m3u8
        """.trimIndent()
        val fetcher = FakeFetcher(mapOf(stream.url to master))

        engine(fetcher).run(download, stream)

        assertTrue(fetcher.calls.any { it.endsWith("haut/index.m3u8") })
    }

    @Test
    fun `une master playlist redescend sur sa meilleure variante`() = runTest {
        val master = """
            #EXTM3U
            #EXT-X-STREAM-INF:BANDWIDTH=500000
            bas/index.m3u8
            #EXT-X-STREAM-INF:BANDWIDTH=5000000
            haut/index.m3u8
        """.trimIndent()
        val fetcher = FakeFetcher(
            mapOf(
                stream.url to master,
                "https://cdn.example.com/v/haut/index.m3u8" to playlist,
            ),
        )

        engine(fetcher).run(download, stream)

        assertTrue("https://cdn.example.com/v/haut/index.m3u8" in fetcher.calls)
        assertTrue("https://cdn.example.com/v/haut/seg0.ts" in fetcher.calls)
        assertNoTempPlaylist()
    }

    /** Les trois sources MP4 : un fichier, pas de playlist à réécrire. */
    @Test
    fun `un mp4 direct donne un seul fichier`() = runTest {
        val mp4 = stream.copy(url = "https://cdn.example.com/v/film.mp4", format = StreamFormat.MP4)
        val fetcher = FakeFetcher(emptyMap())

        val outcome = engine(fetcher).run(download, mp4)

        assertTrue(outcome is DownloadOutcome.Done)
        assertTrue(File(File(root, safeName(download.key)), "video.mp4").exists())
    }

    /** L'avancement se compte en segments : un flux HLS n'annonce pas sa taille. */
    @Test
    fun `l avancement va jusqu au bout`() = runTest {
        val seen = mutableListOf<Download>()
        engineWith(FakeFetcher(mapOf(stream.url to playlist)), StreamResolver { _, _ -> null }, seen)
            .run(download, stream)

        val last = seen.last()
        assertEquals(DownloadState.DONE, last.state)
        assertEquals(2, last.totalSegments)
        assertEquals(2, last.doneSegments)
        assertEquals(1f, last.progress)
    }

    /**
     * Un fichier unique doit **avancer pendant qu'il se télécharge**.
     *
     * Il ne le faisait pas : compté en segments, un MP4 en a un seul, donc 0 %
     * du début à la fin puis 100 % à la dernière seconde. Sur un film de
     * plusieurs gigaoctets, l'écran affirmait pendant une heure qu'il ne se
     * passait rien pendant que le forfait fondait — signalé comme un
     * téléchargement bloqué, ce qu'il n'était pas.
     */
    @Test
    fun `un mp4 rend compte de son avancement avant d etre fini`() = runTest {
        val mp4 = stream.copy(url = "https://cdn.example.com/v/film.mp4", format = StreamFormat.MP4)
        val seen = mutableListOf<Download>()
        engineWith(FakeFetcher(emptyMap()), StreamResolver { _, _ -> null }, seen).run(download, mp4)

        val enCours = seen.filter { it.state == DownloadState.RUNNING }
        assertTrue(
            enCours.any { it.progress > 0f && it.progress < 1f },
            "aucune progression intermédiaire : la barre resterait à zéro " +
                "jusqu'à la fin (états vus : ${seen.map { it.state to it.progress }})",
        )
        assertEquals(1f, seen.last().progress)
        assertEquals(DownloadState.DONE, seen.last().state)
    }

    /** Sans taille annoncée, on retombe sur les segments plutôt que sur rien. */
    @Test
    fun `sans taille annoncee l avancement reste celui des segments`() {
        val muet = Download(key = "movie:1", title = "T", totalSegments = 4, doneSegments = 1)
        assertEquals(0.25f, muet.progress)
    }

    // --- Garde d'espace disque ---------------------------------------------

    @Test
    fun `un disque plein arrête avant de télécharger quoi que ce soit`() = runTest {
        val fetcher = FakeFetcher(mapOf(stream.url to playlist))

        val outcome = engineWith(
            fetcher,
            StreamResolver { _, _ -> null },
            mutableListOf(),
            freeSpace = { 10L * 1024 * 1024 },
        ).run(download, stream)

        assertTrue(outcome is DownloadOutcome.Failed)
        // Rien n'a été demandé au réseau : commencer pour s'arrêter aussitôt
        // laisserait des octets inutiles sur un disque qui manque déjà.
        assertTrue(fetcher.calls.isEmpty(), "aucune requête ne doit partir")
    }

    /**
     * La réserve est de 500 Mo. Juste au-dessus, on télécharge : refuser là
     * rendrait la fonctionnalité inutilisable sur un appareil peu rempli.
     */
    @Test
    fun `juste au-dessus de la réserve, le téléchargement se fait`() = runTest {
        val fetcher = FakeFetcher(mapOf(stream.url to playlist))

        val outcome = engineWith(
            fetcher,
            StreamResolver { _, _ -> null },
            mutableListOf(),
            freeSpace = { 501L * 1024 * 1024 },
        ).run(download, stream)

        assertTrue(outcome is DownloadOutcome.Done)
    }

    /**
     * Le disque se remplit **pendant** le téléchargement : on s'arrête, et les
     * segments déjà posés restent — c'est ce qui permet à la reprise de repartir
     * d'où elle en était une fois de la place libérée.
     */
    @Test
    fun `un disque qui se remplit en cours de route garde ce qui est déjà là`() = runTest {
        val fetcher = FakeFetcher(mapOf(stream.url to playlist))
        var probes = 0

        val outcome = engineWith(
            fetcher,
            StreamResolver { _, _ -> null },
            mutableListOf(),
            // Le premier contrôle passe (celui d'avant le départ), les suivants non.
            freeSpace = { if (probes++ == 0) Long.MAX_VALUE else 1L },
        ).run(download, stream)

        assertTrue(outcome is DownloadOutcome.Failed)
        assertTrue(fetcher.calls.isNotEmpty(), "le téléchargement doit avoir commencé")
        val dir = File(root, safeName(download.key))
        assertTrue(File(dir, PARTIAL_PLAYLIST_NAME).exists(), "la playlist partielle doit rester")
        assertFalse(File(dir, PLAYLIST_NAME).exists(), "un titre inachevé ne doit pas porter la playlist finale")
        assertEquals(null, playableFileIn(dir.toOkioPath()), "un titre inachevé ne doit pas être lisible")
    }

    // --- Téléchargement partiel ----------------------------------------------

    /**
     * Un téléchargement HLS interrompu ne doit **jamais** passer pour terminé.
     * La playlist finale était écrite avant le premier segment : un titre en
     * échec remplaçait la lecture réseau et s'arrêtait au premier trou.
     */
    @Test
    fun `un hls interrompu n est pas lisible`() = runTest {
        val fetcher = FakeFetcher(
            mapOf(stream.url to playlist),
            failOn = setOf("https://cdn.example.com/v/seg1.ts"),
        )

        val outcome = engine(fetcher).run(download, stream)

        assertTrue(outcome is DownloadOutcome.Failed)
        val dir = File(root, safeName(download.key))
        assertTrue(File(dir, "seg00000.ts").exists())
        assertFalse(File(dir, PLAYLIST_NAME).exists())
        assertEquals(null, playableFileIn(dir.toOkioPath()))
    }

    @Test
    fun `un hls termine est lisible et ne laisse pas de playlist partielle`() = runTest {
        engine(FakeFetcher(mapOf(stream.url to playlist))).run(download, stream)

        val dir = File(root, safeName(download.key))
        assertEquals(dir.toOkioPath() / PLAYLIST_NAME, playableFileIn(dir.toOkioPath()))
        assertFalse(File(dir, PARTIAL_PLAYLIST_NAME).exists())
    }

    /** Compatibilité : un dossier fini par une ancienne version reste lisible. */
    @Test
    fun `un ancien telechargement termine reste lisible`() {
        val dir = File(root, "ancien-fini").also { it.mkdirs() }
        File(dir, PLAYLIST_NAME).writeText(LOCALE)
        File(dir, "seg00000.ts").writeText("a")
        File(dir, "seg00001.ts").writeText("b")

        assertEquals(dir.toOkioPath() / PLAYLIST_NAME, playableFileIn(dir.toOkioPath()))
    }

    /**
     * Les anciennes versions laissaient `stream.m3u8` sur un téléchargement
     * inachevé : il ne doit pas être lu, et une reprise doit le retirer jusqu'à
     * ce que le dernier segment soit là.
     */
    @Test
    fun `un ancien telechargement inacheve n est pas lisible puis se reprend`() = runTest {
        val dir = File(root, safeName(download.key)).also { it.mkdirs() }
        File(dir, PLAYLIST_NAME).writeText(LOCALE)
        File(dir, "seg00000.ts").writeText("a")

        assertEquals(null, playableFileIn(dir.toOkioPath()))

        val outcome = engine(FakeFetcher(mapOf(stream.url to playlist))).run(download, stream)

        assertTrue(outcome is DownloadOutcome.Done)
        assertEquals(dir.toOkioPath() / PLAYLIST_NAME, playableFileIn(dir.toOkioPath()))
    }

    // --- Re-résolution --------------------------------------------------------

    /** Le jeton d'un MP4 est dans son URL : c'est l'URL fraîche qu'il faut demander. */
    @Test
    fun `un mp4 refuse est retente sur l url fraiche`() = runTest {
        val ancien = "https://cdn.example.com/v/film.mp4?t=vieux"
        val frais = "https://cdn.example.com/v/film.mp4?t=neuf"
        val fetcher = FakeFetcher(emptyMap(), failOn = setOf(ancien))
        val resolver = StreamResolver { _, _ ->
            PlayableStream(url = frais, format = StreamFormat.MP4, headers = mapOf("Referer" to "https://frais.example.com/"))
        }

        val outcome = engine(fetcher, resolver)
            .run(download, stream.copy(url = ancien, format = StreamFormat.MP4))

        assertTrue(outcome is DownloadOutcome.Done)
        assertEquals(listOf(ancien, frais), fetcher.calls)
        assertEquals("https://frais.example.com/", fetcher.headersSeen.last()["Referer"])
        assertTrue(File(File(root, safeName(download.key)), "video.mp4").exists())
    }

    /**
     * Segments à jeton : la playlist fraîche est rechargée, le segment retrouvé
     * par son index, et la source fraîche **gardée** pour la suite. Une seule
     * extraction, et aucun segment suivant ne repasse par l'ancien jeton.
     */
    @Test
    fun `un segment a jeton expire est repris sur la playlist fraiche`() = runTest {
        val vieux = "https://cdn.example.com/v/stream.m3u8?t=vieux"
        val neuf = "https://cdn2.example.com/w/stream.m3u8?t=neuf"
        fun media(jeton: String) = """
            #EXTM3U
            #EXTINF:10.0,
            seg0.ts?t=$jeton
            #EXTINF:10.0,
            seg1.ts?t=$jeton
            #EXTINF:10.0,
            seg2.ts?t=$jeton
            #EXT-X-ENDLIST
        """.trimIndent()
        val fetcher = FakeFetcher(
            mapOf(vieux to media("vieux"), neuf to media("neuf")),
            failOn = setOf(
                "https://cdn.example.com/v/seg1.ts?t=vieux",
                "https://cdn.example.com/v/seg2.ts?t=vieux",
            ),
        )
        var resolutions = 0
        val resolver = StreamResolver { _, _ ->
            resolutions++
            stream.copy(url = neuf)
        }

        val outcome = engine(fetcher, resolver).run(download, stream.copy(url = vieux))

        assertTrue(outcome is DownloadOutcome.Done, "résultat : $outcome")
        assertEquals(1, resolutions, "une seule extraction pour toute la suite")
        assertTrue("https://cdn2.example.com/w/seg1.ts?t=neuf" in fetcher.calls)
        assertTrue("https://cdn2.example.com/w/seg2.ts?t=neuf" in fetcher.calls)
        assertFalse("https://cdn.example.com/v/seg2.ts?t=vieux" in fetcher.calls)
        val dir = File(root, safeName(download.key))
        assertEquals("octets-de-https://cdn2.example.com/w/seg1.ts?t=neuf", File(dir, "seg00001.ts").readText())
        assertEquals(dir.toOkioPath() / PLAYLIST_NAME, playableFileIn(dir.toOkioPath()))
    }

    /**
     * La source re-résolue découpe le flux autrement (mêmes noms, autres durées :
     * un autre encodage). Ses URL désigneraient d'autres octets que ceux déjà
     * sur le disque : le téléchargement échoue proprement, sans rien mélanger.
     */
    @Test
    fun `une source fraiche au decoupage different echoue proprement`() = runTest {
        val vieux = "https://cdn.example.com/v/stream.m3u8?t=vieux"
        val neuf = "https://cdn2.example.com/w/stream.m3u8?t=neuf"
        fun media(jeton: String, duree: String) = """
            #EXTM3U
            #EXTINF:$duree,
            seg0.ts?t=$jeton
            #EXTINF:$duree,
            seg1.ts?t=$jeton
            #EXT-X-ENDLIST
        """.trimIndent()
        val fetcher = FakeFetcher(
            mapOf(vieux to media("vieux", "10.0"), neuf to media("neuf", "6.0")),
            failOn = setOf("https://cdn.example.com/v/seg1.ts?t=vieux"),
        )
        val resolver = StreamResolver { _, _ -> stream.copy(url = neuf) }

        val outcome = engine(fetcher, resolver).run(download, stream.copy(url = vieux))

        assertTrue(outcome is DownloadOutcome.Failed, "résultat : $outcome")
        val raison = (outcome as DownloadOutcome.Failed).reason
        assertTrue("découpage" in raison, "raison : $raison")
        assertFalse(fetcher.calls.any { "cdn2.example.com/w/seg" in it }, "aucun segment du nouvel encodage")
        assertFalse(File(File(root, safeName(download.key)), "seg00001.ts").exists())
        assertNoTempPlaylist()
    }

    private companion object {
        /** Une playlist telle que le moteur l'écrit, en noms locaux. */
        val LOCALE = """
            #EXTM3U
            #EXTINF:10.0,
            seg00000.ts
            #EXTINF:10.0,
            seg00001.ts
            #EXT-X-ENDLIST
        """.trimIndent()
    }

    /**
     * Une annulation en plein transfert n'est pas un échec : le moteur la laisse
     * remonter à la file (qui décide pause ou arrêt) et ne relance aucune
     * résolution, qui serait un appel réseau inutile pendant l'arrêt.
     */
    @Test
    fun `une annulation pendant le transfert remonte et ne re-resout pas`() = runTest {
        val mp4 = PlayableStream(url = "https://cdn.example.com/video.mp4", format = StreamFormat.MP4)
        val started = CompletableDeferred<Unit>()
        val fetcher = object : ByteFetcher {
            override suspend fun fetch(
                url: String,
                headers: Map<String, String>,
                target: Path,
                onProgress: suspend (recus: Long, total: Long) -> Unit,
            ): Long {
                started.complete(Unit)
                awaitCancellation()
            }
        }
        var resolutions = 0
        val engine = engine(fetcher, StreamResolver { _, _ -> resolutions++; null })

        var outcome: DownloadOutcome? = null
        var thrown: CancellationException? = null
        val job = launch {
            try {
                outcome = engine.run(download, mp4)
            } catch (e: CancellationException) {
                thrown = e
                throw e
            }
        }
        runCurrent()
        assertTrue(started.isCompleted, "le transfert doit avoir commencé")
        job.cancel()
        runCurrent()

        assertTrue(thrown != null, "l'annulation doit remonter au lieu d'être avalée")
        assertEquals(null, outcome, "aucun DownloadOutcome ne doit être rendu sur annulation")
        assertEquals(0, resolutions, "une annulation ne doit déclencher aucune re-résolution")
    }
}
