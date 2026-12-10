package fr.moovie.tv.data.sources

import fr.moovie.tv.core.sources.model.EmbedLink
import fr.moovie.tv.core.sources.model.MediaRef
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.test.Test

/**
 * Sonde de diagnostic - PAS un test unitaire.
 *
 * Passe des URL d'embed dans nos extracteurs : quel hébergeur sait-on lire,
 * lequel n'a pas d'extracteur, lequel en a un qui échoue. Deux sources d'URL :
 *
 * - `-Dmoovie.stream=/chemin/urls.txt` (une URL par ligne) : lecture à l'œil ;
 * - sinon, avec `-Dmoovie.report=<dossier>` : les liens que **les catalogues de
 *   l'app** ([ProviderRegistry]) rendent pour un panier de titres, ce qui montre
 *   les hébergeurs servis qu'on ne sait pas lire. Écrit alors
 *   `hostercoverage.json`, lu par le tableau de bord. Pour sonder d'autres
 *   liens (une liste relevée ailleurs), passer le fichier par `moovie.stream`.
 *
 * Verdict par lien : `claimed` (domaine revendiqué, flux obtenu), `sniffed`
 * (aucun domaine revendiqué mais le reniflage générique réussit), `none`
 * (aucun extracteur), `failed` (extracteur revendiqué qui échoue).
 *
 *     ./gradlew :app:desktopTest --tests '*HosterUrlsProbeTest*' -Dmoovie.probe=1 \
 *         -Dmoovie.stream=/chemin/urls.txt
 */
class HosterUrlsProbeTest {

    private val panier = listOf(
        MediaRef.Movie(550, "Fight Club", "1999", "en"),
        MediaRef.Movie(438631, "Dune", "2021", "en"),
        MediaRef.Movie(77338, "Intouchables", "2011", "fr"),
        MediaRef.Episode(1396, "Breaking Bad", "2008", 1, 1, "en"),
        MediaRef.Episode(1416, "Grey's Anatomy", null, 1, 1, "en"),
        MediaRef.Episode(1429, "L'Attaque des Titans", "2013", 1, 1, "ja"),
    )

    private fun hote(url: String): String =
        url.substringAfter("://").substringBefore('/').substringBefore(':').lowercase().removePrefix("www.")

    private suspend fun verdict(url: String): String {
        val lien = EmbedLink(url = url, hoster = hote(url))
        val flux = withTimeoutOrNull(30_000) { runCatching { ExtractorRegistry.resolve(lien) } }
        return if (!ExtractorRegistry.canResolve(url)) {
            if (flux?.getOrNull() != null) "sniffed" else "none"
        } else {
            if (flux?.getOrNull() != null) "claimed" else "failed"
        }
    }

    /**
     * Ce que le lecteur obtiendrait pour ce lien : le flux résolu et son verdict
     * de lisibilité ([verifierFlux], mêmes en-têtes que le lecteur). Un lien
     * « revendiqué » sans flux jouable est un leurre ou un flux mort, pas un succès.
     */
    private suspend fun lisibilite(url: String): String {
        val flux = withTimeoutOrNull(30_000) { runCatching { ExtractorRegistry.resolve(EmbedLink(url, hote(url))) } }
            ?.getOrNull() ?: return "aucun flux"
        val verdict = verifierFlux(flux)
        return "${hote(flux.url)} [${flux.format}] -> $verdict"
    }

    @Test
    fun probeUrls() = runBlocking {
        if (System.getProperty("moovie.probe") == null) return@runBlocking
        val fichier = System.getProperty("moovie.stream")
        if (fichier != null) {
            val urls = java.io.File(fichier).readLines().map { it.trim() }.filter { it.startsWith("http") }
            println("\n════════ HÉBERGEURS (${urls.size} liens) ════════")
            for (url in urls) {
                val v = when (verdict(url)) {
                    "claimed" -> "✅ revendiqué"
                    "sniffed" -> "~ reniflé"
                    "none" -> "∅ aucun extracteur"
                    else -> "⛔ échec"
                }
                println("%-26s %-22s %s".format(hote(url), v, url.take(80)))
                println("%-26s   lisibilité : %s".format("", lisibilite(url)))
            }
        } else if (ProbeReport.demande) {
            couvertureCatalogues()
        }
    }

    /** Les liens des catalogues de l'app pour le panier, un verdict par lien, agrégé par hébergeur. */
    private suspend fun couvertureCatalogues() {
        val urls = coroutineScope {
            panier.flatMap { m ->
                ProviderRegistry.all.map { p ->
                    async {
                        withTimeoutOrNull(60_000) { runCatching { p.sourcesFor(m) }.getOrNull() }.orEmpty()
                    }
                }
            }.awaitAll()
        }.flatten().map { it.url }.distinct()

        val slots = Semaphore(6)
        val verdicts = coroutineScope {
            urls.map { u -> async { u to slots.withPermit { verdict(u) } } }.awaitAll()
        }
        val parHote = verdicts.groupBy { hote(it.first) }.toSortedMap()
        println("\n════════ COUVERTURE DES HÉBERGEURS DES CATALOGUES (${urls.size} liens) ════════")
        parHote.forEach { (h, v) ->
            val c = v.groupingBy { it.second }.eachCount()
            println("%-26s revendiqué=%d reniflé=%d aucun=%d échec=%d".format(
                h, c["claimed"] ?: 0, c["sniffed"] ?: 0, c["none"] ?: 0, c["failed"] ?: 0))
        }
        ProbeReport.ecris("hostercoverage", buildString {
            append("{\n  \"generatedAt\": ${ProbeReport.texte(java.time.Instant.now().toString())},\n")
            append("  \"links\": ${urls.size},\n  \"hosters\": [\n")
            val lignes = parHote.entries.toList()
            lignes.forEachIndexed { i, (h, v) ->
                val c = v.groupingBy { it.second }.eachCount()
                append("    {\"name\": ${ProbeReport.texte(h)}, \"links\": ${v.size}, ")
                append("\"claimed\": ${c["claimed"] ?: 0}, \"sniffed\": ${c["sniffed"] ?: 0}, ")
                append("\"none\": ${c["none"] ?: 0}, \"failed\": ${c["failed"] ?: 0}}")
                append(if (i < lignes.lastIndex) ",\n" else "\n")
            }
            append("  ]\n}\n")
        })
    }
}
