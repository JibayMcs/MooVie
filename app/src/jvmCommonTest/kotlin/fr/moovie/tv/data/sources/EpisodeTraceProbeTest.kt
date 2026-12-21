package fr.moovie.tv.data.sources

import fr.moovie.tv.core.sources.model.MediaRef
import kotlinx.coroutines.runBlocking
import kotlin.test.Test

/**
 * Sonde de diagnostic - PAS un test unitaire.
 *
 * Trace un épisode précis, catalogue par catalogue : chaque lien rendu, sa
 * langue, son hébergeur, et s'il se résout. Sert à instruire un épisode
 * « coincé » (aucune source, ou des sources d'un autre épisode).
 *
 *     ./gradlew :app:desktopTest --tests '*EpisodeTraceProbeTest*' -Dmoovie.probe=1 \
 *         -Dmoovie.tmdb=31917 -Dmoovie.season=7 -Dmoovie.episode=5
 *
 * `MOOVIE_YEAR=2013` dans l'environnement transmet l'année TMDB du titre.
 */
class EpisodeTraceProbeTest {

    @Test
    fun traceEpisode() = runBlocking {
        if (System.getProperty("moovie.probe") == null) return@runBlocking
        val tmdb = System.getProperty("moovie.tmdb")?.toIntOrNull() ?: 31917
        val saison = System.getProperty("moovie.season")?.toIntOrNull() ?: 7
        val episodes = (System.getProperty("moovie.episodes") ?: System.getProperty("moovie.episode") ?: "4,5,6")
            .split(',').mapNotNull { it.trim().toIntOrNull() }
        val titre = System.getProperty("moovie.title") ?: "Pretty Little Liars"
        // Année de première diffusion TMDB, comme l'envoie DetailsViewModel. Les
        // catalogues qui confirment un titre par son année (vostfree, adkami) ne
        // rendent rien sans elle. Variable d'environnement acceptée : la
        // propriété n'arrive à la JVM de test que si build.gradle.kts la relaie.
        val annee = System.getProperty("moovie.year") ?: System.getenv("MOOVIE_YEAR")

        // -Dmoovie.movie=1 : trace un film (tmdb, titre) au lieu d'un épisode.
        val film = System.getProperty("moovie.movie") != null
        for (episode in if (film) listOf(0) else episodes) {
            val media: MediaRef = if (film) MediaRef.Movie(tmdb, titre, annee) else MediaRef.Episode(tmdb, titre, annee, saison, episode)
            println("\n════════ TRACE $titre " + (if (film) "(film" else "S${saison}E$episode (") + "tmdb $tmdb) ════════")
            val seul = System.getProperty("moovie.provider")
            for (p in ProviderRegistry.all.filter { seul == null || it.name == seul }) {
                val r = runCatching { p.sourcesFor(media) }
                val liens = r.getOrDefault(emptyList())
                if (liens.isEmpty() && r.isSuccess) continue
                println("── ${p.name} : ${liens.size} lien(s)" + (r.exceptionOrNull()?.let { "  ERREUR ${it::class.simpleName}: ${it.message}" } ?: ""))
                for (l in liens) {
                    val s = runCatching { ExtractorRegistry.resolve(l) }.getOrNull()
                    val verdict = s?.let { "✅ ${it.format.name.lowercase()} durée=${duree(it.url, it.headers)}" + image(it.url, it.headers, "${p.name}-E$episode-${l.hoster}") } ?: "⛔ non résolu"
                    println("   [${l.language}] ${l.hoster.padEnd(12)} ${l.url.take(90)}  -> $verdict")
                }
            }
        }
    }

    /** Capture d'une image à -Dmoovie.at secondes dans -Dmoovie.frames (sinon rien). */
    private fun image(url: String, headers: Map<String, String>, nom: String): String = runCatching {
        val dossier = System.getProperty("moovie.frames") ?: return ""
        val at = System.getProperty("moovie.at") ?: "300"
        val h = headers.entries.joinToString("") { "${it.key}: ${it.value}\r\n" }
        val cmd = mutableListOf("ffmpeg", "-v", "error", "-y", "-ss", at)
        if (h.isNotEmpty()) { cmd += "-headers"; cmd += h }
        cmd += listOf("-i", url, "-frames:v", "1", "-vf", "scale=480:-1", "$dossier/$nom.jpg")
        val p = ProcessBuilder(cmd).redirectErrorStream(true).start()
        p.inputStream.bufferedReader().readText()
        p.waitFor(90, java.util.concurrent.TimeUnit.SECONDS)
        " image=$nom"
    }.getOrDefault(" image=échec")

    /** Durée en secondes mesurée par ffprobe (empreinte de l'épisode réellement servi). */
    private fun duree(url: String, headers: Map<String, String>): String = runCatching {
        val h = headers.entries.joinToString("") { "${it.key}: ${it.value}\r\n" }
        val cmd = mutableListOf("ffprobe", "-v", "error", "-show_entries", "format=duration", "-of", "csv=p=0")
        if (h.isNotEmpty()) { cmd += "-headers"; cmd += h }
        cmd += url
        val p = ProcessBuilder(cmd).redirectErrorStream(true).start()
        val out = p.inputStream.bufferedReader().readText().trim()
        if (!p.waitFor(60, java.util.concurrent.TimeUnit.SECONDS)) { p.destroy(); "délai" } else out.lines().last()
    }.getOrDefault("?")
}
