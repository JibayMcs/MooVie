package fr.moovie.tv.data.sources

import fr.moovie.tv.core.sources.model.MediaRef
import fr.moovie.tv.core.sources.port.SourceProvider
import fr.moovie.tv.data.settings.SettingsRepository
import fr.moovie.tv.data.tmdb.TmdbRepository
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlin.test.Test

/**
 * Santé **par catalogue**, toutes langues confondues.
 *
 * ```
 * ./gradlew :app:desktopTest --tests '*ProviderHealthProbeTest' -Dmoovie.probe=1
 * ```
 *
 * ## Le faux mort qu'elle corrige
 *
 * [QuickCoverageProbeTest] ne compte que les liens **VF** : c'est le bon filtre
 * pour la question qu'elle pose — une application francophone est-elle encore
 * regardable — et c'est exactement ce qui la rend aveugle ici.
 *
 * `vidapi` ne produit que de la version originale, par construction : il a été
 * ajouté pour ça, parce qu'aucun autre catalogue ne sert de VO. Il affichait
 * donc `PROVIDER vidapi 0` depuis toujours, et le tableau de bord l'annonçait
 * mort. Il ne l'était pas : il était **invisible à la mesure**.
 *
 * C'est le même piège que celui des catalogues muets, retourné : là-bas une
 * liste vide passait pour un succès, ici un catalogue sain passe pour une
 * panne. Dans les deux cas la faute est à l'instrument, et un moniteur qui crie
 * au loup ne se lit plus au bout d'une semaine.
 *
 * ## Ce qu'elle mesure
 *
 * Le nombre de liens rendus, **par langue**, sans aucun filtre. Un catalogue est
 * vivant s'il rend quoi que ce soit ; ce qu'il rend et dans quelle langue est
 * une seconde question, que la répartition permet de poser.
 *
 * ## frvideosrc et la clé TMDB
 *
 * frvideosrc s'interroge par id IMDb, obtenu de TMDB avec la clé **enregistrée
 * dans les réglages de l'application**. Une machine de surveillance qui n'a
 * jamais lancé l'application (le Raspberry Pi du tableau de bord) n'en a pas :
 * le catalogue s'y tait avant toute requête, et passait pour mort. La sonde lit
 * donc d'abord `MOOVIE_TMDB_KEY` (environnement, à préférer : une propriété
 * `-D` est visible dans la liste des processus) ou `-Dmoovie.tmdbKey`, puis
 * les réglages, et **dit** quand aucune clé n'existe au lieu de compter un zéro.
 */
class ProviderHealthProbeTest {

    private val panier = listOf(
        // La langue originale TMDB est obligatoire pour la VO : sans elle,
        // vixsrc (qui n'émet de VO que si elle est connue) paraissait muet
        // alors qu'il sert de la VO. Codes ISO 639-1 tels que TMDB les donne.
        MediaRef.Movie(550, "Fight Club", "1999", originalLanguage = "en"),
        MediaRef.Movie(77338, "Intouchables", "2011", originalLanguage = "fr"),
        MediaRef.Movie(603, "Matrix", "1999", originalLanguage = "en"),
        MediaRef.Episode(1416, "Grey's Anatomy", null, 1, 1, originalLanguage = "en"),
        MediaRef.Episode(5920, "Mentalist", null, 1, 1, originalLanguage = "en"),
        // Animés : anime-sama ne sert que ça, et sans ces titres il paraissait
        // muet alors qu'il répond. Ids TMDB des séries, saison 1 épisode 1.
        MediaRef.Episode(37854, "One Piece", null, 1, 1, originalLanguage = "ja"),
        MediaRef.Episode(46260, "Naruto", null, 1, 1, originalLanguage = "ja"),
        MediaRef.Episode(85937, "Demon Slayer", null, 1, 1, originalLanguage = "ja"),
    )

    @Test
    fun probeProviders() = runBlocking {
        if (System.getProperty("moovie.probe") != "1") {
            println("[sonde catalogues] ignorée (relancer avec -Dmoovie.probe=1)")
            return@runBlocking
        }

        val cleTmdb = (System.getenv("MOOVIE_TMDB_KEY") ?: System.getProperty("moovie.tmdbKey"))
            ?.trim()?.takeIf { it.isNotEmpty() }
        val sansCle = cleTmdb == null &&
            runCatching { SettingsRepository().tmdbApiKey.first() }.getOrDefault("").isBlank()
        // Chaque catalogue est rebâti sur son propre enregistreur d'échecs : la
        // passerelle est transparente (même requête, même réponse), elle ne compte
        // que les réponses non réussies, par hôte et par statut.
        val constructeurs = constructeursParNom()
        val catalogues: List<Pair<SourceProvider, EnregistreurHttp?>> = ProviderRegistry.all.map { p ->
            val enregistreur = EnregistreurHttp(ExtractorRegistry.gateway)
            val rebati: SourceProvider? = if (p is FrVideoSrcProvider && cleTmdb != null) {
                FrVideoSrcProvider(enregistreur) { m ->
                    TmdbRepository().imdbId(cleTmdb, m is MediaRef.Episode, m.tmdbId)
                }
            } else {
                constructeurs[p.name]?.invoke(enregistreur)
            }
            if (rebati == null) {
                println("NON MESURE échecs ${p.name} : catalogue absent de CONSTRUCTEURS_CATALOGUES")
            }
            (rebati ?: p) to rebati?.let { enregistreur }
        }

        val porte = Semaphore(6)
        val lignes = catalogues.map { (provider, enregistreur) ->
            async {
                porte.withPermit {
                    var liens = 0
                    var titres = 0
                    val langues = sortedMapOf<String, Int>()
                    for (media in panier) {
                        val r = runCatching { provider.sourcesFor(media) }.getOrDefault(emptyList())
                        if (r.isNotEmpty()) titres++
                        liens += r.size
                        r.forEach { l ->
                            val cle = l.language?.takeIf { it.isNotBlank() } ?: "?"
                            langues[cle] = (langues[cle] ?: 0) + 1
                        }
                    }
                    // Sans enregistreur, les échecs n'ont pas été mesurés : null, pas une table vide.
                    Ligne(provider.name, titres, liens, langues, enregistreur?.resume())
                }
            }
        }.awaitAll()

        println("\n════════ SANTE PAR CATALOGUE ════════")
        println("%-14s %7s %7s  %s".format("catalogue", "titres", "liens", "langues"))
        lignes.sortedBy { it.nom }.forEach { l ->
            println(
                "%-14s %7d %7d  %s".format(
                    l.nom, l.titres, l.liens,
                    l.langues.entries.joinToString(" ") { "${it.key}:${it.value}" }
                        .ifEmpty { "⛔ AUCUN LIEN" },
                ),
            )
        }
        val vivants = lignes.count { it.liens > 0 }
        println("\nCATALOGUES VIVANTS $vivants/${lignes.size}")
        lignes.filter { it.liens == 0 }.forEach { println("MUET ${it.nom}") }
        if (sansCle) {
            println(
                "NON MESURE frvideosrc : aucune clé TMDB (MOOVIE_TMDB_KEY, -Dmoovie.tmdbKey " +
                    "ou réglages), son zéro ne dit rien du catalogue",
            )
        }

        if (ProbeReport.demande) {
            ProbeReport.ecris(
                "providers",
                buildString {
                    append("""{"providers":[""")
                    lignes.sortedBy { it.nom }.forEachIndexed { i, l ->
                        if (i > 0) append(',')
                        append("""{"name":${ProbeReport.texte(l.nom)},"titles":${l.titres},""")
                        append(""""links":${l.liens},"alive":${l.liens > 0},"languages":{""")
                        l.langues.entries.forEachIndexed { j, (k, v) ->
                            if (j > 0) append(',')
                            append("""${ProbeReport.texte(k)}:$v""")
                        }
                        append("""},"echecs":${l.echecs?.let(::echecsVersJson) ?: "null"}}""")
                    }
                    append("""],"alive":$vivants,"total":${lignes.size}}""")
                },
            )
        }
    }

    private data class Ligne(
        val nom: String,
        val titres: Int,
        val liens: Int,
        val langues: Map<String, Int>,
        /**
         * hôte -> statut -> nombre de réponses non réussies ; vide si rien n'a échoué,
         * null si non mesuré (catalogue absent de CONSTRUCTEURS_CATALOGUES).
         */
        val echecs: Map<String, Map<String, Int>>?,
    )
}
