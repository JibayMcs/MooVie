package fr.moovie.tv.data.backup

import fr.moovie.tv.data.watch.HistoryEntry
import fr.moovie.tv.data.watch.ResumeEntry
import fr.moovie.tv.data.watch.TitleMeta
import fr.moovie.tv.data.watch.WatchlistEntry
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class BackupJsonTest {

    private val full = MoovieBackup(
        exportedAt = 1_700_000_000_000,
        appVersion = "1.10.0",
        platform = "Android TV",
        resume = listOf(
            ResumeEntry(key = "tv:1396:s1e1", tmdbId = 1396, isTv = true, positionMs = 900_000),
        ),
        watchlist = listOf(WatchlistEntry(key = "movie:27205", tmdbId = 27205, isTv = false)),
        watched = listOf("movie:603", "tv:1396:s1e2"),
        history = listOf(HistoryEntry(key = "movie:603", tmdbId = 603, isTv = false, watchedAt = 42)),
        audioTracks = mapOf("tv:1396" to "French"),
        titles = mapOf("tv:1396" to TitleMeta(title = "Breaking Bad", genres = listOf("Drame"))),
        tmdbApiKey = "cle",
        introDbApiKey = "cle-introdb",
        settings = BackupSettings(
            streamLanguage = "VF",
            dohEnabled = true,
            splashAnimation = false,
            subtitleLanguages = listOf("fr", "en"),
        ),
    )

    @Test
    fun `un aller-retour ne perd rien`() {
        assertEquals(full, BackupJson.decode(BackupJson.encode(full)))
    }

    /** Le fichier doit rester relisible à l'œil dans un éditeur de texte. */
    @Test
    fun `le fichier est indente et nomme ses champs`() {
        val raw = BackupJson.encode(full)

        assertTrue(raw.contains("\n    \"version\""), raw.take(80))
        assertTrue(raw.contains("\"watchlist\""))
    }

    /** Un import qui n'est pas une sauvegarde ne doit pas passer en silence. */
    @Test
    fun `un fichier etranger est refuse`() {
        assertNull(BackupJson.decode("ceci n'est pas du json"))
        assertNull(BackupJson.decode("""{"foo": 1}""".trimIndent().let { "[$it]" }))
    }

    /**
     * Une sauvegarde d'une version future peut avoir changé le sens d'un champ :
     * on refuse plutôt que d'en importer la moitié.
     */
    @Test
    fun `un format plus recent est refuse`() {
        val future = BackupJson.encode(full)
            .replace(Regex("\"version\": \\d+"), "\"version\": 99")

        assertNull(BackupJson.decode(future))
    }

    /** Un champ ajouté par une version ultérieure ne doit pas casser la lecture. */
    @Test
    fun `un champ inconnu est ignore`() {
        val extra = BackupJson.encode(full).replaceFirst("{", """{"futurChamp": "x",""")

        assertEquals("1.10.0", BackupJson.decode(extra)?.appVersion)
    }

    /**
     * Sans les clés, le fichier ne contient rien de secret. Les **deux** doivent
     * partir : l'interrupteur d'export est unique, en oublier une reviendrait à
     * publier un secret que l'utilisateur a cru retenir.
     */
    @Test
    fun `une sauvegarde sans cle ne la mentionne pas`() {
        val raw = BackupJson.encode(full.copy(tmdbApiKey = null, introDbApiKey = null))

        assertTrue(!raw.contains("\"cle\""), raw)
        assertTrue(!raw.contains("cle-introdb"), raw)
        assertNull(BackupJson.decode(raw)?.tmdbApiKey)
        assertNull(BackupJson.decode(raw)?.introDbApiKey)
    }

    /**
     * Une sauvegarde d'une ancienne version porte encore un compte OpenSubtitles :
     * elle s'importe quand même, et seuls les réglages qui existent encore sont
     * relus. Le compte est ignoré, le format n'ayant plus de champ pour lui.
     */
    @Test
    fun `une sauvegarde d'une ancienne version avec un compte s'importe`() {
        val raw = """
            {"version":${MoovieBackup.FORMAT_VERSION},
             "settings":{"streamLanguage":"VF","subtitleLanguages":["fr"],
                         "osUsername":"jb","osRemember":true}}
        """.trimIndent()

        val backup = BackupJson.decode(raw)

        assertEquals("VF", backup?.settings?.streamLanguage)
        assertEquals(listOf("fr"), backup?.settings?.subtitleLanguages)
    }

    /**
     * Aucun mot de passe ne doit atteindre le fichier : le
     * format ne lui offre aucun champ, et c'est délibéré. Ce test échoue le jour
     * où quelqu'un en ajoute un « pour être complet ».
     */
    @Test
    fun `le format ne transporte pas de mot de passe`() {
        val fields = BackupSettings.serializer().descriptor.let { d ->
            (0 until d.elementsCount).map { d.getElementName(it) }
        }

        assertTrue(fields.none { it.contains("password", ignoreCase = true) }, "$fields")
        assertTrue(fields.none { it.contains("Token", ignoreCase = false) }, "$fields")
    }

    /** Le réglage de vidéo en TextureView voyage avec les autres réglages du lecteur. */
    @Test
    fun `le reglage de video compatible ambiance lumineuse fait l'aller-retour`() {
        val withAmbient = full.copy(
            settings = full.settings?.copy(ambientCompatibleVideo = true),
        )

        val decoded = BackupJson.decode(BackupJson.encode(withAmbient))

        assertEquals(true, decoded?.settings?.ambientCompatibleVideo)
    }

    /**
     * Une sauvegarde d'avant le réglage ne le porte pas : le champ reste nul, et
     * l'import laisse alors la valeur de l'appareil intacte (faux par défaut).
     * Le fichier ne doit donc pas forcer une valeur qu'il ignore.
     */
    @Test
    fun `une ancienne sauvegarde sans le reglage laisse la valeur nulle`() {
        val raw = """
            {"version":${MoovieBackup.FORMAT_VERSION},
             "settings":{"streamLanguage":"VF","trailerSound":false}}
        """.trimIndent()

        val backup = BackupJson.decode(raw)

        assertNull(backup?.settings?.ambientCompatibleVideo)
        assertEquals(false, backup?.settings?.trailerSound)
    }

    @Test
    fun `une sauvegarde vide se relit`() {
        val backup = BackupJson.decode(BackupJson.encode(MoovieBackup()))

        assertEquals(MoovieBackup.FORMAT_VERSION, backup?.version)
        assertEquals(0, backup?.summary()?.watched)
    }
}
