package fr.moovie.tv.data.sources

import fr.moovie.tv.core.sources.model.EmbedLink
import fr.moovie.tv.core.sources.model.MediaRef
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import okhttp3.Request
import java.util.concurrent.TimeUnit
import kotlin.test.Test

/**
 * Santé **par hébergeur**, et non par titre.
 *
 * ```
 * ./gradlew :app:desktopTest --tests '*HosterHealthProbeTest' -Dmoovie.probe=1
 * ```
 *
 * ## Ce que les autres sondes ne voient pas
 *
 * [QuickCoverageProbeTest] s'arrête au **premier** lien jouable, comme la
 * cascade : c'est la bonne mesure pour « le titre est-il regardable », et c'est
 * exactement pourquoi elle masque ce qu'on cherche ici. Tant qu'un hébergeur
 * tient, les neuf autres peuvent être morts sans que le chiffre bouge.
 *
 * Or c'est ce que l'utilisateur voit : un panneau de vingt sources dont dix-neuf
 * affichent « Ne répond pas ». Le titre est lisible, et l'application a pourtant
 * l'air cassée — parce qu'elle l'est, pour dix-neuf lignes sur vingt.
 *
 * ## Trois colonnes, trois pannes différentes
 *
 * - **résolus < liens** : personne ne sait extraire cet hébergeur, ou son
 *   extracteur ne reconnaît plus ses domaines ;
 * - **jouables < résolus** : l'URL est produite mais le CDN la refuse —
 *   en-tête manquant, jeton périmé, hébergeur mort ;
 * - **liens à zéro** : l'hébergeur a disparu des catalogues, ce qui n'est pas
 *   un défaut de notre côté.
 */
class HosterHealthProbeTest {

    private val panier = listOf(
        // Langue originale TMDB : sans elle, les providers qui n'émettent de VO
        // que si elle est connue (vixsrc) restent muets dans cette sonde.
        MediaRef.Movie(550, "Fight Club", "1999", originalLanguage = "en"),
        MediaRef.Movie(77338, "Intouchables", "2011", originalLanguage = "fr"),
        MediaRef.Movie(603, "Matrix", "1999", originalLanguage = "en"),
        MediaRef.Episode(1416, "Grey's Anatomy", null, 1, 1, originalLanguage = "en"),
        MediaRef.Episode(5920, "Mentalist", null, 1, 1, originalLanguage = "en"),
    )

    @Test
    fun probeHosters() = runBlocking {
        if (System.getProperty("moovie.probe") != "1") {
            println("[sonde hébergeurs] ignorée (relancer avec -Dmoovie.probe=1)")
            return@runBlocking
        }

        // Tous les liens de tous les catalogues, groupés par hébergeur.
        val porte = Semaphore(6)
        val parHoster = HashMap<String, MutableList<EmbedLink>>()
        panier.map { media ->
            async {
                porte.withPermit {
                    ProviderRegistry.all.flatMap { p ->
                        runCatching { p.sourcesFor(media) }.getOrDefault(emptyList())
                    }
                }
            }
        }.awaitAll().flatten().distinctBy { it.url }.forEach { lien ->
            parHoster.getOrPut(lien.hoster.lowercase()) { mutableListOf() } += lien
        }

        println("\n════════ SANTE PAR HEBERGEUR ════════")
        println(
            "%-18s %6s %8s %8s  %-6s %-6s  %s".format(
                "hébergeur", "liens", "résolus", "jouables", "prise", "protégé", "verdict",
            ),
        )

        val resultats = parHoster.entries.sortedBy { it.key }.map { (hoster, liens) ->
            async {
                porte.withPermit {
                    var resolus = 0
                    var jouables = 0
                    var injoignables = 0
                    var pagesEnPanne = 0
                    var defis = 0
                    var supprimes = 0
                    val echantillon = liens.take(ECHANTILLON)
                    for (lien in echantillon) {
                        // La résolution tourne sous un enregistreur : ce qu'elle reçoit dit
                        // ensuite pourquoi elle a échoué, sans requête de plus.
                        val enregistreur = EnregistreurHttp(passerelleSources)
                        val flux = resoudreEnregistree(lien, enregistreur)
                        if (flux == null) {
                            // Non résolu : un défi Cloudflare (contrôle d'accès) est marqué
                            // à part ; un 5xx (dont le 522 de Cloudflare, origine injoignable)
                            // est une panne chez l'hébergeur, pas un extracteur cassé.
                            val etat = etatDepuisResolution(enregistreur, lien.url) ?: etatPage(lien.url)
                            when (etat) {
                                EtatPage.DEFI -> defis++
                                EtatPage.PANNE_SERVEUR -> pagesEnPanne++
                                EtatPage.SUPPRIME -> supprimes++
                                EtatPage.AUTRE -> Unit
                            }
                            continue
                        }
                        resolus++
                        // Une exception de la passerelle n'a jamais reçu de réponse : injoignable.
                        when (runCatching { verifierFlux(flux) }.getOrDefault(VerdictFlux.Injoignable)) {
                            VerdictFlux.Jouable -> jouables++
                            VerdictFlux.Injoignable -> injoignables++
                            else -> Unit
                        }
                    }
                    // Lu sur tous les liens, sans réseau : c'est l'extracteur qui le revendique, pas son résultat.
                    val revendiques = liens.map { ExtractorRegistry.extractorFor(it.url) }
                    val prisEnCharge = revendiques.any { it != null && it !is AccessGatedExtractor }
                    Ligne(
                        hoster = hoster,
                        testes = echantillon.size,
                        resolus = resolus,
                        jouables = jouables,
                        injoignables = injoignables,
                        pagesEnPanne = pagesEnPanne,
                        total = liens.size,
                        supported = prisEnCharge,
                        // Exclusifs : un hébergeur déjà revendiqué par un vrai extracteur n'est jamais « protégé ».
                        gated = !prisEnCharge && revendiques.any { it is AccessGatedExtractor },
                        defis = defis,
                        supprimes = supprimes,
                    )
                }
            }
        }.awaitAll()

        resultats.forEach { l ->
            println(
                "%-18s %6d %8d %8d  %-6s %-6s  %s".format(
                    l.hoster, l.testes, l.resolus, l.jouables,
                    if (l.supported) "oui" else "non",
                    if (l.gated) "oui" else "non",
                    verdictHebergeur(
                        l.resolus, l.jouables, l.injoignables, protege = l.gated,
                        pagesEnPanne = l.pagesEnPanne, testes = l.testes, defis = l.defis,
                        supprimes = l.supprimes,
                    ),
                ),
            )
        }

        val vivants = resultats.count { it.jouables > 0 }
        println("\nHEBERGEURS VIVANTS $vivants/${resultats.size}")
        println("PRIS EN CHARGE ${resultats.count { it.supported }}/${resultats.size}")
        println("LIENS TESTES ${resultats.sumOf { it.testes }} sur ${resultats.sumOf { it.total }}")
        // Un hébergeur dont toutes les pages sont sous défi Cloudflare n'est pas mort : il est protégé.
        resultats.filter { it.jouables == 0 && !it.gated && !it.defiSeul && !it.supprimeSeul }
            .forEach { println("MORT ${it.hoster}") }
        resultats.filter { it.defiSeul }
            .forEach { println("DEFI CLOUDFLARE ${it.hoster}") }
        resultats.filter { it.supprimeSeul }
            .forEach { println("FICHIER SUPPRIME ${it.hoster}") }
        resultats.filter { it.gated }
            .forEach { println("PROTEGE ${it.hoster}") }

        // Le même relevé, pour le tableau de bord. Voir ProbeReport : c'est la
        // comparaison de deux relevés qui dit qu'un hébergeur *est tombé*, ce
        // qu'aucune lecture isolée ne peut établir. `supported` et `gated` disent
        // ce qu'on en attend : un hébergeur non pris en charge ne « tombe » pas.
        if (ProbeReport.demande) {
            ProbeReport.ecris(
                "hosters",
                buildString {
                    append("""{"hosters":[""")
                    resultats.forEachIndexed { i, l ->
                        if (i > 0) append(',')
                        append("""{"name":${ProbeReport.texte(l.hoster)},""")
                        append(""""tested":${l.testes},"resolved":${l.resolus},""")
                        append(""""playable":${l.jouables},"links":${l.total},""")
                        // Toujours présent, même à 0 : le tableau de bord lit la forme
                        // d'un relevé sur les clés de sa première entrée.
                        append(""""pageDown":${l.pagesEnPanne},""")
                        // Pages sous défi Cloudflare (contrôle d'accès), comptées à part des pannes.
                        append(""""challenged":${l.defis},""")
                        // Pages dont le lien répond « fichier supprimé » : un lien mort, classé à part.
                        append(""""deleted":${l.supprimes},""")
                        append(""""supported":${l.supported},"gated":${l.gated},""")
                        append(""""alive":${l.jouables > 0}}""")
                    }
                    append("""],"alive":$vivants,"total":${resultats.size}}""")
                },
            )
        }
    }

    /**
     * Ce que répond la page d'un lien non résolu, **seulement** quand la
     * résolution n'en a reçu aucune réponse (voir [etatDepuisResolution]) :
     * - aucune requête vers l'hôte du lien (aucun extracteur ne le réclame, ou la
     *   résolution a échoué avant d'en faire une) : c'est alors la **première et
     *   unique** tentative vers ce lien ;
     * - seulement des échecs réseau (timeout), sans aucune réponse HTTP du
     *   domaine : seule exception à « une tentative par lien ».
     *
     * Requête à **longue lecture** (35 s / 40 s) parce que le 522 de Cloudflare
     * arrive vers 20 s, au-delà des 15 s de la passerelle, qui n'a vu qu'un
     * silence. Mesuré sur vidzy le 10/12/2026.
     *
     * Le User-Agent est [Ua.BROWSER], celui que toute l'application envoie : il
     * n'est pas ajouté pour franchir un défi, et rien d'autre n'est imité. Un
     * défi n'est que constaté dans la réponse ([CloudflareChallenge.classeReponse]).
     */
    private suspend fun etatPage(url: String): EtatPage = withContext(Dispatchers.IO) {
        runCatching {
            clientPanne.newCall(
                Request.Builder().url(url).header("User-Agent", Ua.BROWSER).build(),
            ).execute().use { CloudflareChallenge.classeReponse(it) }
        }.getOrDefault(EtatPage.AUTRE)
    }

    private val clientPanne by lazy {
        ClientExtraction.http.newBuilder()
            .readTimeout(35, TimeUnit.SECONDS)
            .callTimeout(40, TimeUnit.SECONDS)
            .build()
    }

    private data class Ligne(
        val hoster: String,
        val testes: Int,
        val resolus: Int,
        val jouables: Int,
        val injoignables: Int,
        val pagesEnPanne: Int,
        val total: Int,
        /** Un extracteur réel revendique au moins un lien de cet hébergeur. */
        val supported: Boolean,
        /** Seul un [AccessGatedExtractor] le revendique : refus volontaire, pas une panne. */
        val gated: Boolean,
        /** Pages non résolues dont la résolution a reçu un défi Cloudflare. */
        val defis: Int = 0,
        /** Pages non résolues dont la requête du lien rend « fichier supprimé ». */
        val supprimes: Int = 0,
    ) {
        /** Toutes les pages testées sont sous défi, rien ne se résout : protégé, pas mort. */
        val defiSeul: Boolean get() = jouables == 0 && defis > 0 && defis == testes

        /** Toutes les pages testées sont supprimées (ou supprimées + défi) : lien mort chez l'hébergeur, ni panne ni protection. */
        val supprimeSeul: Boolean get() = jouables == 0 && supprimes > 0 && supprimes + defis == testes
    }

    internal companion object {
        /** Assez pour trancher, pas assez pour y passer la nuit. */
        const val ECHANTILLON = 3

        /**
         * L'état de la page d'un lien non résolu, lu dans ce que **la résolution**
         * a reçu de l'hôte du lien (ou de son domaine, [recuDe]) : un défi, puis un
         * 5xx, puis toute autre réponse HTTP ([aReponseDe] : 2xx, 3xx, 4xx...), même
         * si d'autres requêtes vers ce domaine ont échoué côté réseau. Dès qu'une
         * réponse existe, la page est classée d'après elle, sans nouvelle requête.
         *
         * `null` seulement quand le domaine n'a rendu **aucune** réponse HTTP :
         * - seulement des échecs réseau : la sonde refait une requête, plus
         *   patiente ([etatPage]), pour voir arriver un 522 lent ;
         * - **aucune requête** vers ce domaine : la page n'a jamais été
         *   interrogée, rien ne dit qu'elle répond ; [etatPage] fait alors la
         *   première et unique tentative vers ce lien.
         */
        internal fun etatDepuisResolution(enregistreur: EnregistreurHttp, url: String): EtatPage? = when {
            enregistreur.recuDe("defi", url) -> EtatPage.DEFI
            // La requête du lien elle-même a rendu « fichier introuvable » : lien mort, pas une panne.
            enregistreur.pageSupprimeeDe(url) -> EtatPage.SUPPRIME
            enregistreur.recuDe("5xx", url) -> EtatPage.PANNE_SERVEUR
            enregistreur.aReponseDe(url) -> EtatPage.AUTRE
            else -> null
        }

        /** 5xx : le serveur de l'hébergeur (ou son origine derrière Cloudflare) est en panne. */
        internal fun estPanneServeur(status: Int): Boolean = status in 500..599

        /**
         * Le verdict d'un hébergeur à partir de ses trois compteurs.
         *
         * « Refusé » n'est écrit que si l'hébergeur a **répondu** : un lien résolu
         * sans aucune réponse (réseau, CDN injoignable) est dit injoignable, pas refusé.
         * `protege` : seul un [AccessGatedExtractor] le revendique. Ce n'est pas une panne.
         */
        internal fun verdictHebergeur(
            resolus: Int,
            jouables: Int,
            injoignables: Int,
            protege: Boolean = false,
            pagesEnPanne: Int = 0,
            testes: Int = 0,
            defis: Int = 0,
            supprimes: Int = 0,
        ): String = when {
            jouables > 0 -> "✅"
            protege -> "🔒 protégé - contrôle d'accès documenté, refus volontaire"
            // Toutes les pages testées répondent un défi Cloudflare : un contrôle d'accès, pas une panne.
            testes > 0 && defis == testes -> "🔒 protégé - défi Cloudflare (contrôle d'accès), rien à corriger"
            // Toutes les pages testées sont des fichiers supprimés (défis compris) : lien mort, rien à corriger chez nous.
            testes > 0 && supprimes > 0 && supprimes + defis == testes ->
                "🗑 fichier supprimé chez l'hébergeur - lien mort côté catalogue, rien à corriger chez nous"
            resolus == 0 && testes > 0 && pagesEnPanne == testes ->
                "⛔ EN PANNE CHEZ L'HEBERGEUR - ses pages répondent 5xx, rien à corriger chez nous"
            resolus == 0 -> "⛔ AUCUN RESOLU - extracteur manquant ou domaine changé"
            injoignables == resolus ->
                "⛔ résolu mais injoignable - aucune réponse de l'hébergeur (réseau ou CDN), ce n'est pas un refus"
            else -> "⛔ résolu mais refusé - en-tête, jeton ou hébergeur mort" +
                if (injoignables > 0) " ($injoignables sans réponse)" else ""
        }
    }
}
