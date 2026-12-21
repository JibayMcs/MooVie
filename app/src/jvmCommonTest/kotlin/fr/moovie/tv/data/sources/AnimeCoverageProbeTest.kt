package fr.moovie.tv.data.sources

import fr.moovie.tv.core.sources.model.EmbedLink
import fr.moovie.tv.core.sources.model.MediaRef
import fr.moovie.tv.data.settings.StreamLanguage
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.test.Test
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

/**
 * Sonde de diagnostic - PAS un test unitaire.
 *
 * Mesure la couverture **des animés**, que les sondes générales ne disent pas :
 * leur panier stratifié tire dans le catalogue TMDB entier, où l'animé est
 * noyé, et un seul titre japonais sur quarante ne prouve rien.
 *
 * Le sujet mérite sa mesure parce que la chaîne y est différente : des
 * catalogues spécialisés qui n'interviennent nulle part ailleurs, et des
 * saisons qui ne suivent pas la numérotation TMDB (One Piece numérote ses
 * épisodes en absolu *à l'intérieur* de saisons par arc, Jujutsu Kaisen range
 * sa deuxième saison dans la première). Un titre peut donc échouer pour des
 * raisons qui n'existent nulle part ailleurs.
 *
 * ### Trois langues, mesurées séparément
 *
 * Il n'y a **pas** de préférence propre à l'animé (une version précédente de ce
 * commentaire affirmait une « préférence VOSTFR » : c'était faux). Le code dit
 * ceci :
 *
 * - un seul réglage global, `StreamLanguage` (`VF`, `VOSTFR`, `VO`), lu par
 *   `SettingsRepository.streamLanguage` et **VF par défaut**, quel que soit le
 *   titre ;
 * - `DetailsViewModel` passe ce réglage tel quel à la cascade, et
 *   `orderedLinksFor` filtre sur `language == preferred` **sans substitution** :
 *   un VOSTFR n'est jamais joué à qui a demandé la VO, ni l'inverse.
 *
 * Conséquence pour la mesure : une couverture « toutes langues confondues » ne
 * correspond à aucun utilisateur réel. Le spectateur qui a choisi la VOSTFR ne
 * voit que les liens VOSTFR ; s'il n'y en a aucun de jouable, le titre est
 * vide pour lui, même avec dix liens VF. Chaque langue est donc comptée à
 * part, dans l'ordre du réglage (`StreamLanguage.entries`), et une langue
 * ajoutée à l'enum entre dans la sonde sans la toucher.
 *
 * ### Ce qui est compté
 *
 * Pour chaque épisode et chaque langue :
 *
 * 1. les liens **jouables** : résolus par [ExtractorRegistry] **puis** validés
 *    par [isStreamPlayable] avec la durée attendue d'un épisode, comme le fait
 *    `DetailsViewModel.resolvePlayable` - une bande-annonce ou un leurre de
 *    vingt secondes n'est pas un épisode ;
 * 2. le nombre de **catalogues distincts** qui en fournissent au moins un.
 *    C'est le chiffre qui dit la redondance : trois liens chez un seul
 *    catalogue tombent ensemble le jour où ce catalogue se tait.
 *
 * La synthèse rapporte la couverture par langue, les titres à zéro ou un seul
 * catalogue jouable, puis pour chaque catalogue de [ProviderRegistry.all] le
 * nombre de titres où il fournit un lien jouable, par langue. Le registre est
 * parcouru en entier : un catalogue nouvellement inscrit entre dans la mesure
 * sans retoucher ce fichier, et un catalogue muet y apparaît avec ses zéros au
 * lieu de disparaître du tableau.
 *
 * ### Budget
 *
 * Tous les liens de toutes les langues sont essayés, pas seulement le premier :
 * c'est plusieurs centaines de résolutions. Le parallélisme est borné par un
 * [Semaphore], chaque requête a son délai, et un budget global (15 minutes
 * par défaut, `MOOVIE_PROBE_BUDGET_MIN=30` dans l'environnement pour
 * l'élargir) arrête les essais restants. Variable d'environnement et non
 * propriété : `build.gradle.kts` ne relaie à la JVM de test que les
 * propriétés qu'il énumère.
 * Ce qui n'a pas pu être mesuré est compté à part (« hors budget », « délai »)
 * et jamais confondu avec un échec du lien.
 *
 * Lancer avec `-Dmoovie.probe=1` (la propriété suffit à interdire à Gradle
 * de répondre UP-TO-DATE, voir `build.gradle.kts`). Sans elle, rien n'est fait.
 */
class AnimeCoverageProbeTest {

    /**
     * @param nom le nom **fr-FR de TMDB**, celui que `DetailsViewModel` envoie
     *   aux catalogues (`catalogTitle`) : un nom raccourci à la main (« Demon
     *   Slayer ») mesurerait une recherche que l'application ne fait jamais.
     * @param annee année de première diffusion TMDB, transmise comme le fait
     *   l'application.
     * @param minutes durée attendue de l'épisode, pour [isStreamPlayable].
     */
    private data class Anime(
        val id: Int,
        val nom: String,
        val annee: String,
        val saison: Int,
        val episode: Int,
        val minutes: Int = 24,
    ) {
        val etiquette get() = "$nom S${saison}E$episode"
    }

    private val langues: List<String> = StreamLanguage.entries.map { it.name }

    /**
     * Ids, noms, années et numéros d'épisode vérifiés contre l'API TMDB
     * (fr-FR) le 21/12/2026 ; chaque épisode retenu y a une date de diffusion
     * passée. Toutes les œuvres sont de langue originale `ja`.
     *
     * Le panier d'origine (douze titres très connus, presque tous en S1E1)
     * mesurait le meilleur cas : un pilote de succès mondial est ce que tout
     * catalogue indexe en premier. Il est gardé tel quel, et complété par ce
     * qui casse autrement :
     *
     * - des épisodes **au-delà du premier**, milieu de saison et saisons 2+,
     *   dont ceux où la numérotation TMDB s'écarte de celle des sites ;
     * - des œuvres **plus anciennes ou moins populaires**, qu'un catalogue
     *   orienté vers le récent n'a pas ;
     * - des titres **récents** (2025), peut-être pas encore doublés : c'est là
     *   que VF et VOSTFR doivent diverger.
     */
    private val panier = listOf(
        // ── Panier d'origine : succès mondiaux, pilotes ──
        Anime(1429, "L'Attaque des Titans", "2013", 1, 1),
        Anime(1429, "L'Attaque des Titans", "2013", 3, 5),
        Anime(37854, "One Piece", "1999", 1, 1),
        Anime(46260, "Naruto", "2002", 1, 1),
        Anime(31910, "Naruto Shippuden", "2007", 1, 1),
        Anime(85937, "Demon Slayer : Kimetsu no Yaiba", "2019", 1, 1),
        Anime(95479, "Jujutsu Kaisen", "2020", 1, 1),
        Anime(65930, "My Hero Academia", "2016", 1, 1),
        Anime(30984, "Bleach", "2004", 1, 1),
        Anime(31911, "Fullmetal Alchemist : Brotherhood", "2009", 1, 1),
        Anime(209867, "Frieren", "2023", 1, 1),
        Anime(240411, "DAN DA DAN", "2024", 1, 1),

        // ── Au-delà du pilote ──
        // TMDB numérote One Piece en absolu dans des saisons par arc : la
        // saison 9 commence à l'épisode 264, et S9E303 est ce que l'application
        // demande réellement pour l'épisode 303 (diffusé en 2007).
        Anime(37854, "One Piece", "1999", 9, 303),
        // TMDB range la deuxième saison japonaise dans sa saison 1 (59
        // épisodes) : S1E30 est le 6e épisode de la saison 2 des sites.
        Anime(95479, "Jujutsu Kaisen", "2020", 1, 30),
        // Même dérive, plus récente : la saison 2 (2026) est rangée en S1 par
        // TMDB, S1E33 est son 5e épisode.
        Anime(209867, "Frieren", "2023", 1, 33),
        // Saison 3 TMDB (le quartier des plaisirs), milieu de saison.
        Anime(85937, "Demon Slayer : Kimetsu no Yaiba", "2019", 3, 5),
        // Saison 5, milieu de saison : une longue série où un catalogue peut
        // s'arrêter aux premières saisons.
        Anime(65930, "My Hero Academia", "2016", 5, 12),
        // Saison 2 d'une série dont la première a eu bien plus d'audience.
        Anime(88803, "Vinland Saga", "2019", 2, 1),

        // ── Plus anciens ou moins populaires ──
        Anime(30991, "Cowboy Bebop", "1998", 1, 5),
        Anime(43017, "Great Teacher Onizuka", "1999", 1, 10),
        Anime(26867, "Mushishi", "2005", 1, 3),
        Anime(116727, "ODDTAXI", "2021", 1, 1),

        // ── Récents (2025) ──
        Anime(207332, "Sakamoto Days", "2025", 1, 1),
        Anime(256721, "Gachiakuta", "2025", 1, 10),
    )

    /** Ce qu'un catalogue a répondu pour un épisode. */
    private sealed interface Reponse {
        data class Liens(val liens: List<EmbedLink>) : Reponse
        data class Erreur(val message: String) : Reponse
        data object Delai : Reponse
        data object HorsBudget : Reponse
    }

    /** Issue de l'essai d'un lien. Seul [JOUABLE] compte comme couverture. */
    private enum class Issue { JOUABLE, NON_RESOLU, INJOUABLE, DELAI, HORS_BUDGET }

    /**
     * Un lien distinct (langue + URL) et tous les catalogues qui le proposent :
     * deux catalogues qui listent le même embed fournissent chacun ce lien,
     * mais il ne compte qu'une fois parmi les liens jouables.
     */
    private data class Essai(
        val langue: String,
        val catalogues: Set<String>,
        val issue: Issue,
    )

    private data class Mesure(
        val anime: Anime,
        val reponses: Map<String, Reponse>,
        val essais: List<Essai>,
        /** Liens dont l'étiquette n'est ni VF, ni VOSTFR, ni VO. */
        val horsLangues: Map<String, Int>,
    ) {
        fun proposes(langue: String) = essais.count { it.langue == langue }
        fun jouables(langue: String) = essais.count { it.langue == langue && it.issue == Issue.JOUABLE }
        fun cataloguesJouables(langue: String): Set<String> =
            essais.filter { it.langue == langue && it.issue == Issue.JOUABLE }
                .flatMapTo(sortedSetOf()) { it.catalogues }
    }

    @Test
    fun probeAnimeCoverage() {
        if (System.getProperty("moovie.probe") != "1") {
            println("[sonde animés] ignorée (relancer avec -Dmoovie.probe=1)")
            return
        }

        val budget = (System.getenv("MOOVIE_PROBE_BUDGET_MIN")?.toIntOrNull() ?: 15).minutes
        val debut = TimeSource.Monotonic.markNow()
        val fin = debut + budget
        val catalogues = ProviderRegistry.all.map { it.name }

        val mesures = runBlocking {
            // Deux bornes distinctes : peu de titres à la fois, pour ne pas
            // marteler un même catalogue de vingt recherches simultanées, et
            // un plafond global de requêtes réseau en vol. Les deux sémaphores
            // ne s'imbriquent jamais l'un dans l'autre dans le même sens, donc
            // pas d'interblocage.
            val titres = Semaphore(3)
            val reseau = Semaphore(6)
            var faits = 0
            coroutineScope {
                panier.map { a ->
                    async {
                        titres.withPermit {
                            mesurer(a, reseau, fin).also {
                                faits++
                                println("[sonde animés] $faits/${panier.size} ${a.etiquette} (${debut.elapsedNow().inWholeSeconds} s)")
                            }
                        }
                    }
                }.awaitAll()
            }
        }

        tableau(mesures)
        synthese(mesures, catalogues)
        println("\ndurée : ${debut.elapsedNow().inWholeSeconds} s (budget ${budget.inWholeMinutes} min)")
    }

    private suspend fun mesurer(a: Anime, reseau: Semaphore, fin: TimeSource.Monotonic.ValueTimeMark): Mesure {
        // Même construction que DetailsViewModel : nom fr-FR, année, langue
        // originale. Sans `originalLanguage`, les catalogues qui n'interrogent
        // que les œuvres asiatiques, ou qui en tirent la piste VO, se taisent.
        val media = MediaRef.Episode(a.id, a.nom, a.annee, a.saison, a.episode, originalLanguage = "ja")

        val reponses: Map<String, Reponse> = coroutineScope {
            ProviderRegistry.all.map { p ->
                async {
                    p.name to reseau.withPermit {
                        if (fin.hasPassedNow()) return@withPermit Reponse.HorsBudget
                        try {
                            withTimeoutOrNull(DELAI_CATALOGUE) { p.sourcesFor(media) }
                                ?.let { Reponse.Liens(it) } ?: Reponse.Delai
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Throwable) {
                            Reponse.Erreur("${e::class.simpleName}: ${e.message?.take(60)}")
                        }
                    }
                }
            }.awaitAll().toMap()
        }

        // Regroupement par (langue, URL) : un embed listé par deux catalogues
        // n'est résolu qu'une fois et crédité aux deux.
        val parLien = linkedMapOf<Pair<String, String>, Pair<EmbedLink, MutableSet<String>>>()
        val horsLangues = mutableMapOf<String, Int>()
        for ((catalogue, reponse) in reponses) {
            if (reponse !is Reponse.Liens) continue
            for (lien in reponse.liens) {
                val langue = lien.language?.uppercase()
                if (langue !in langues) {
                    val cle = langue ?: "?"
                    horsLangues[cle] = (horsLangues[cle] ?: 0) + 1
                    continue
                }
                val entree = parLien.getOrPut(langue!! to cle(lien.url)) {
                    lien.copy(provider = catalogue) to sortedSetOf()
                }
                entree.second += catalogue
            }
        }

        val essais = coroutineScope {
            parLien.map { (cle, valeur) ->
                val (lien, fournisseurs) = valeur
                async {
                    Essai(cle.first, fournisseurs, essayer(lien, a.minutes, reseau, fin))
                }
            }.awaitAll()
        }

        return Mesure(a, reponses, essais, horsLangues)
    }

    private suspend fun essayer(
        lien: EmbedLink,
        minutes: Int,
        reseau: Semaphore,
        fin: TimeSource.Monotonic.ValueTimeMark,
    ): Issue = reseau.withPermit {
        if (fin.hasPassedNow()) return@withPermit Issue.HORS_BUDGET
        try {
            withTimeoutOrNull(DELAI_LIEN) {
                val flux = runCatching { ExtractorRegistry.resolve(lien) }.getOrNull()
                    ?.takeIf { it.url.isNotBlank() }
                    ?: return@withTimeoutOrNull Issue.NON_RESOLU
                if (runCatching { isStreamPlayable(flux, minutes) }.getOrDefault(false)) {
                    Issue.JOUABLE
                } else {
                    Issue.INJOUABLE
                }
            } ?: Issue.DELAI
        } catch (e: CancellationException) {
            throw e
        } catch (_: Throwable) {
            Issue.NON_RESOLU
        }
    }

    /** Clé de dédoublonnage : une même URL à la barre oblique finale près. */
    private fun cle(url: String) = url.trim().removeSuffix("/")

    // ─────────────────────────────── Rapport ───────────────────────────────

    /**
     * Une ligne par épisode. Cellule par langue : `jouables/proposés` puis le
     * nombre de catalogues distincts qui fournissent un lien jouable.
     * `—` = aucun lien proposé dans cette langue.
     */
    private fun tableau(mesures: List<Mesure>) {
        println("\n════════ PAR ÉPISODE ════════")
        println("cellule : liens jouables/proposés · catalogues distincts jouables   (— : rien de proposé)")
        println("%-44s %s".format("épisode", langues.joinToString(" ") { "%-16s".format(it) }))
        println("─".repeat(44 + 17 * langues.size))
        for (m in mesures) {
            val cellules = langues.joinToString(" ") { l ->
                val p = m.proposes(l)
                if (p == 0) return@joinToString "%-16s".format("—")
                val c = m.cataloguesJouables(l).size
                val marque = when {
                    c == 0 -> "⛔"
                    c == 1 -> "⚠️"
                    else -> "✅"
                }
                // ⛔ et ✅ tiennent en un caractère mais occupent deux colonnes
                // au terminal ; ⚠️ en compte deux (sélecteur de variante) :
                // sans cette correction les colonnes se décalent d'un cran.
                val largeur = if (marque.length == 1) 15 else 16
                "%-${largeur}s".format("$marque ${m.jouables(l)}/$p · ${c}c")
            }
            println("%-44s %s".format(m.anime.etiquette.take(44), cellules))

            // Détail : qui fournit, par langue ; puis ce qui n'a pas pu être
            // mesuré, pour ne pas lire un zéro là où il n'y a qu'un délai.
            val qui = langues.mapNotNull { l ->
                m.cataloguesJouables(l).takeIf { it.isNotEmpty() }?.let { "$l: ${it.joinToString(",")}" }
            }
            if (qui.isNotEmpty()) println("    jouable chez  ${qui.joinToString("   ")}")
            val pannes = m.reponses.mapNotNull { (c, r) ->
                when (r) {
                    is Reponse.Erreur -> "$c (erreur ${r.message})"
                    Reponse.Delai -> "$c (délai)"
                    Reponse.HorsBudget -> "$c (hors budget)"
                    is Reponse.Liens -> null
                }
            }
            if (pannes.isNotEmpty()) println("    non mesurés   ${pannes.joinToString(", ")}")
            val nonMesures = m.essais.count { it.issue == Issue.DELAI || it.issue == Issue.HORS_BUDGET }
            if (nonMesures > 0) println("    liens non mesurés (délai ou budget) : $nonMesures")
            if (m.horsLangues.isNotEmpty()) {
                println("    étiquettes hors ${langues.joinToString("/")} : " +
                    m.horsLangues.entries.joinToString(" ") { "${it.key}:${it.value}" })
            }
        }
    }

    private fun synthese(mesures: List<Mesure>, catalogues: List<String>) {
        val total = mesures.size
        println("\n════════ SYNTHÈSE PAR LANGUE ════════")
        println("%-8s %-12s %-14s %-14s %s".format("langue", "couverts", "0 catalogue", "1 catalogue", "≥2 catalogues"))
        for (l in langues) {
            val n = mesures.map { it.cataloguesJouables(l).size }
            println(
                "%-8s %-12s %-14s %-14s %s".format(
                    l, "${n.count { it > 0 }} / $total", n.count { it == 0 }, n.count { it == 1 }, n.count { it >= 2 },
                ),
            )
        }

        // Les titres fragiles, nommés : un taux ne dit pas lesquels réparer.
        for (l in langues) {
            val zero = mesures.filter { it.cataloguesJouables(l).isEmpty() }
            val un = mesures.filter { it.cataloguesJouables(l).size == 1 }
            println("\n$l - aucun catalogue jouable (${zero.size}) :")
            zero.forEach { m ->
                val p = m.proposes(l)
                println("   ⛔ %-44s %s".format(
                    m.anime.etiquette.take(44),
                    if (p == 0) "rien de proposé" else "$p lien(s) proposé(s), aucun jouable",
                ))
            }
            println("$l - un seul catalogue jouable (${un.size}) :")
            un.forEach { m ->
                println("   ⚠️ %-44s %s".format(m.anime.etiquette.take(44), m.cataloguesJouables(l).single()))
            }
        }

        // Par catalogue : tout le registre, y compris ceux qui ne rendent rien.
        // `proposé` = titres où il liste au moins un lien dans la langue ;
        // l'écart avec `jouable` désigne un extracteur ou un hébergeur en
        // panne, un double zéro un catalogue muet.
        println("\n════════ SYNTHÈSE PAR CATALOGUE ════════")
        println("titres où le catalogue fournit un lien jouable / en propose un, par langue (sur $total)")
        println("%-14s %s %s".format("catalogue", langues.joinToString(" ") { "%-12s".format(it) }, "pannes"))
        for (c in catalogues) {
            val cellules = langues.joinToString(" ") { l ->
                val jouable = mesures.count { c in it.cataloguesJouables(l) }
                val propose = mesures.count { m -> m.essais.any { it.langue == l && c in it.catalogues } }
                "%-12s".format("$jouable / $propose")
            }
            val erreurs = mesures.count { it.reponses[c] is Reponse.Erreur }
            val delais = mesures.count { it.reponses[c] == Reponse.Delai }
            val hors = mesures.count { it.reponses[c] == Reponse.HorsBudget }
            val muet = mesures.none { m -> (m.reponses[c] as? Reponse.Liens)?.liens?.isNotEmpty() == true }
            val pannes = listOfNotNull(
                "muet".takeIf { muet },
                "erreur×$erreurs".takeIf { erreurs > 0 },
                "délai×$delais".takeIf { delais > 0 },
                "hors budget×$hors".takeIf { hors > 0 },
            ).joinToString(" ").ifEmpty { "-" }
            println("%-14s %s %s".format(c.take(14), cellules, pannes))
        }

        val essais = mesures.flatMap { it.essais }
        println("\nliens essayés : ${essais.size}  " +
            Issue.entries.joinToString("  ") { i -> "${i.name.lowercase()} ${essais.count { it.issue == i }}" })
        val incomplets = mesures.count { m ->
            m.essais.any { it.issue == Issue.DELAI || it.issue == Issue.HORS_BUDGET } ||
                m.reponses.values.any { it == Reponse.Delai || it == Reponse.HorsBudget }
        }
        if (incomplets > 0) {
            println("⚠️ $incomplets épisode(s) mesurés partiellement (délai ou budget) : leurs zéros sont des minorants.")
        }
    }

    private companion object {
        /**
         * Plus large que les 12 s de `DetailsViewModel` : la sonde charge le
         * réseau bien plus que l'application, et un délai dû à la sonde ne doit
         * pas passer pour un catalogue lent. Les délais restent comptés à part.
         */
        val DELAI_CATALOGUE = 25.seconds

        /** Résolution + contrôle de jouabilité (9 s dans l'application). */
        val DELAI_LIEN = 25.seconds
    }
}
