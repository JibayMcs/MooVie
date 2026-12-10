package fr.moovie.tv.data.sources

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
 * Répond à : **par titre et par langue (VF, VO, VOSTFR), combien de catalogues
 * *indépendants* rendent un lien JOUABLE ?** Pas « listé » : chaque lien est
 * résolu par tous les extracteurs actuels puis sondé ([isStreamPlayable]).
 * Un catalogue compte une fois, quel que soit le nombre de ses liens.
 *
 * Les [MediaRef] portent la langue originale TMDB : sans elle PurStream et
 * vixsrc n'émettent jamais de VO et la sonde mentirait par omission, ce que
 * faisait [VoRedundancyProbeTest].
 *
 * Écrit `redundancy.json` dans `-Dmoovie.report=<dossier>` si demandé ; se lance
 * avec `-Dmoovie.probe=1`.
 */
class RedundancyReportProbeTest {

    private data class Cible(val categorie: String, val libelle: String, val media: MediaRef)

    private val panier = listOf(
        Cible("film ancien", "Fight Club (1999)", MediaRef.Movie(550, "Fight Club", "1999", "en")),
        Cible("film ancien", "Le Parrain (1972)", MediaRef.Movie(238, "Le Parrain", "1972", "en")),
        Cible("film récent", "Dune (2021)", MediaRef.Movie(438631, "Dune", "2021", "en")),
        Cible("film récent", "Oppenheimer (2023)", MediaRef.Movie(872585, "Oppenheimer", "2023", "en")),
        Cible("film étranger", "Parasite (2019)", MediaRef.Movie(496243, "Parasite", "2019", "ko")),
        Cible("film français", "Intouchables (2011)", MediaRef.Movie(77338, "Intouchables", "2011", "fr")),
        Cible("série US", "Breaking Bad S1E1", MediaRef.Episode(1396, "Breaking Bad", "2008", 1, 1, "en")),
        Cible("série US", "Breaking Bad S5E14", MediaRef.Episode(1396, "Breaking Bad", "2008", 5, 14, "en")),
        Cible("série US", "Severance S1E1", MediaRef.Episode(95396, "Severance", "2022", 1, 1, "en")),
        Cible("animé", "L'Attaque des Titans S1E1", MediaRef.Episode(1429, "L'Attaque des Titans", "2013", 1, 1, "ja")),
        Cible("animé", "One Piece S1E40", MediaRef.Episode(37854, "One Piece", "1999", 1, 40, "ja")),
        Cible("série française", "Le Bureau des légendes S1E1", MediaRef.Episode(62688, "Le Bureau des légendes", "2015", 1, 1, "fr")),
        // Un drama asiatique : le VOSTFR y repose sur des catalogues dédiés, que
        // le reste du panier ne ferait jamais apparaître.
        Cible("drama asiatique", "Goblin S1E1", MediaRef.Episode(67915, "Goblin", "2016", 1, 1, "ko")),
    )

    private val langues = listOf("VF", "VO", "VOSTFR")

    @Test
    fun probeRedundancyReport() = runBlocking {
        if (System.getProperty("moovie.probe") == null) {
            println("[sonde redondance] ignorée (relancer avec -Dmoovie.probe=1)")
            return@runBlocking
        }

        val slots = Semaphore(6)
        val lignes = mutableListOf<Pair<Cible, Map<String, Set<String>>>>()

        for (cible in panier) {
            val parCatalogue = coroutineScope {
                ProviderRegistry.all.map { p ->
                    async {
                        p.name to (withTimeoutOrNull(25_000) {
                            runCatching { p.sourcesFor(cible.media) }.getOrNull()
                        }.orEmpty())
                    }
                }.awaitAll()
            }

            // Un lien jouable par (catalogue, langue) suffit : on s'arrête au premier.
            val jouables = coroutineScope {
                parCatalogue.flatMap { (catalogue, liens) ->
                    langues.map { langue ->
                        async {
                            val candidats = liens.filter { it.language == langue }
                            var ok = false
                            for (lien in candidats.take(6)) {
                                ok = slots.withPermit {
                                    val flux = withTimeoutOrNull(30_000) {
                                        runCatching { ExtractorRegistry.resolve(lien) }.getOrNull()
                                    }
                                    flux != null && runCatching { isStreamPlayable(flux) }.getOrDefault(false)
                                }
                                if (ok) break
                            }
                            if (ok) langue to catalogue else null
                        }
                    }
                }.awaitAll().filterNotNull()
            }

            val parLangue = langues.associateWith { l -> jouables.filter { it.first == l }.map { it.second }.toSet() }
            lignes += cible to parLangue
            println(
                "%-30s %s".format(
                    cible.libelle.take(29),
                    langues.joinToString("  ") { l -> "$l=${parLangue.getValue(l).size}${parLangue.getValue(l).sorted()}" },
                ),
            )
        }

        println()
        for (l in langues) {
            val n = lignes.map { it.second.getValue(l).size }
            println("[redondance] $l : catalogues jouables par titre ${n.joinToString(",")} ; ≤1 catalogue : ${n.count { it <= 1 }}/${n.size}")
        }

        ProbeReport.ecris("redundancy", json(lignes))
    }

    private fun json(lignes: List<Pair<Cible, Map<String, Set<String>>>>): String = buildString {
        append("{\n  \"generatedAt\": ${ProbeReport.texte(java.time.Instant.now().toString())},\n")
        append("  \"catalogues\": [${ProviderRegistry.all.joinToString(",") { ProbeReport.texte(it.name) }}],\n")
        append("  \"titles\": [\n")
        lignes.forEachIndexed { i, (cible, parLangue) ->
            append("    {\"title\": ${ProbeReport.texte(cible.libelle)}, \"category\": ${ProbeReport.texte(cible.categorie)}, \"tmdbId\": ${cible.media.tmdbId}, \"languages\": {")
            append(
                langues.joinToString(", ") { l ->
                    val c = parLangue.getValue(l).sorted()
                    "${ProbeReport.texte(l)}: {\"playableCatalogues\": ${c.size}, \"catalogues\": [${c.joinToString(",") { ProbeReport.texte(it) }}]}"
                },
            )
            append("}}")
            append(if (i < lignes.lastIndex) ",\n" else "\n")
        }
        append("  ],\n  \"summary\": {")
        append(
            langues.joinToString(", ") { l ->
                val n = lignes.map { it.second.getValue(l).size }
                "${ProbeReport.texte(l)}: {\"titles\": ${n.size}, \"zero\": ${n.count { it == 0 }}, \"single\": ${n.count { it == 1 }}, \"redundant\": ${n.count { it >= 2 }}}"
            },
        )
        append("}\n}\n")
    }
}
