package fr.moovie.tv.data.sources

import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.util.concurrent.TimeUnit
import kotlin.test.Test

/**
 * Santé **des domaines**, provider par provider.
 *
 * ```
 * ./gradlew :app:desktopTest --tests '*DomainHealthProbeTest' -Dmoovie.probe=1 -Dmoovie.report=/tmp/x
 * ```
 *
 * ## Ce qu'elle répond
 *
 * [ProviderHealthProbeTest] dit si un catalogue rend des liens ; elle ne dit
 * pas **quel domaine** le sert, ni si les domaines qu'on essaie encore sont
 * ceux qui répondent. Un catalogue peut rester vivant sur un domaine de
 * secours pendant que le principal est tombé, ou ne plus répondre du tout sans
 * qu'aucun lien ne manque encore : le plancher compilé masque la panne.
 *
 * Cette sonde interroge chaque domaine candidat, un par un, sans suivre les
 * redirections : une origine qui redirige vers un **autre** hôte n'est pas un
 * site vivant, c'est un site déménagé ou une page de parking, et il faut le
 * voir comme tel.
 *
 * ## Candidats
 *
 * Pour chaque catalogue qui passe par [DomainBook] : les domaines compilés
 * (le plancher) plus les entrées de `tools/domains.json` (l'annuaire du dépôt).
 * Un domaine présent dans les deux est listé une fois, sous `compile`.
 *
 * ## Statuts
 *
 * - `ok` : le serveur répond (2xx, 3xx vers le même hôte, 4xx hors 403) ;
 * - `redirect` : 3xx vers un autre hôte, origine d'arrivée relevée ;
 * - `challenge` : page de défi anti-bot, ou « Bot shield active. » ;
 * - `dead` : pas de réponse (DNS, connexion, délai), 403 nu ou 5xx.
 *
 * `alive` vaut vrai pour `ok` et `challenge` : un défi prouve que le domaine
 * existe et répond, il n'a simplement pas le droit de répondre à nous.
 */
class DomainHealthProbeTest {

    @Test
    fun probeDomains() = runBlocking {
        if (System.getProperty("moovie.probe") != "1") {
            println("[sonde domaines] ignorée (relancer avec -Dmoovie.probe=1)")
            return@runBlocking
        }

        val annuaire = lisAnnuaire()
        val candidats = ProviderRegistry.all
            .filter { it.name in DOMAINES_COMPILES }
            .flatMap { provider ->
                val compiles = DOMAINES_COMPILES.getValue(provider.name).map { it to SOURCE_COMPILE }
                val depuisAnnuaire = annuaire[provider.name].orEmpty().map { it to SOURCE_ANNUAIRE }
                (compiles + depuisAnnuaire)
                    .distinctBy { it.first }
                    .map { (origine, source) -> Candidat(provider.name, origine, source) }
            }

        val porte = Semaphore(8)
        val resultats = candidats.map { c ->
            async { porte.withPermit { verifie(c) } }
        }.awaitAll()

        println("\n════════ SANTE DES DOMAINES ════════")
        println("%-12s %-32s %-9s %-10s %5s  %s".format("catalogue", "domaine", "source", "statut", "code", "détail"))
        resultats.forEach { r ->
            println(
                "%-12s %-32s %-9s %-10s %5s  %s".format(
                    r.provider,
                    r.origine,
                    r.source,
                    r.statut,
                    r.code?.toString() ?: "-",
                    r.redirectTo?.let { "→ $it" } ?: r.error.orEmpty(),
                ),
            )
        }
        val vivants = resultats.count { it.alive }
        println("\nDOMAINES VIVANTS $vivants/${resultats.size}")
        resultats.filter { !it.alive }
            .forEach { println("MORT ${it.provider} ${it.origine} (${it.statut})") }

        if (ProbeReport.demande) {
            ProbeReport.ecris(
                "domains",
                buildString {
                    append("""{"domains":[""")
                    resultats.forEachIndexed { i, r ->
                        if (i > 0) append(',')
                        append("""{"provider":${ProbeReport.texte(r.provider)},""")
                        append(""""origin":${ProbeReport.texte(r.origine)},""")
                        append(""""source":${ProbeReport.texte(r.source)},""")
                        append(""""status":${ProbeReport.texte(r.statut)},""")
                        append(""""code":${r.code ?: "null"},""")
                        append(""""redirectTo":${r.redirectTo?.let { ProbeReport.texte(it) } ?: "null"},""")
                        append(""""error":${r.error?.let { ProbeReport.texte(it) } ?: "null"},""")
                        append(""""alive":${r.alive}}""")
                    }
                    append("]}")
                },
            )
        }
    }

    /**
     * Le client d'extraction de l'app (DoH, mêmes délais de connexion), mais
     * qui ne suit **pas** les redirections : la première réponse est la vraie.
     */
    private val sonde: OkHttpClient = ClientExtraction.http.newBuilder()
        .followRedirects(false)
        .followSslRedirects(false)
        .connectTimeout(DELAI_S, TimeUnit.SECONDS)
        .readTimeout(DELAI_S, TimeUnit.SECONDS)
        .callTimeout(DELAI_S, TimeUnit.SECONDS)
        .build()

    private fun verifie(c: Candidat): Resultat {
        val requete = Request.Builder()
            .url("${c.origine}/")
            .header("User-Agent", Ua.BROWSER)
            .build()
        return try {
            sonde.newCall(requete).execute().use { reponse ->
                val code = reponse.code
                val cible = reponse.header("Location")?.let { requete.url.resolve(it) }
                if (reponse.isRedirect && cible != null && !cible.host.equals(requete.url.host, ignoreCase = true)) {
                    return c.resultat(STATUT_REDIRECT, code, redirectTo = origineDe(cible.toString()), alive = false)
                }

                val corps = reponse.body?.source()?.let { source ->
                    source.request(LIMITE_CORPS)
                    source.buffer.snapshot(minOf(source.buffer.size, LIMITE_CORPS).toInt()).utf8()
                }.orEmpty()

                when {
                    DEFIS.any { corps.contains(it, ignoreCase = true) } ->
                        c.resultat(STATUT_CHALLENGE, code, alive = true)
                    code in 200..399 || (code in 400..499 && code != 403) ->
                        c.resultat(STATUT_OK, code, alive = true)
                    else -> c.resultat(STATUT_DEAD, code, alive = false)
                }
            }
        } catch (e: Exception) {
            c.resultat(
                STATUT_DEAD,
                code = null,
                error = "${e.javaClass.simpleName}: ${e.message ?: "(sans message)"}",
                alive = false,
            )
        }
    }

    /** `https://host:port/chemin` → `https://host[:port]`, sans barre finale. */
    private fun origineDe(url: String): String {
        val u = url.toHttpUrl()
        val port = if (u.port == HttpUrl.defaultPort(u.scheme)) "" else ":${u.port}"
        return "${u.scheme}://${u.host}$port"
    }

    /**
     * `tools/domains.json` du dépôt. Le répertoire de travail de Gradle n'est
     * pas le même selon la configuration : on remonte jusqu'à le trouver.
     */
    private fun lisAnnuaire(): Map<String, List<String>> {
        val fichier = trouveAnnuaire()
        if (fichier == null) {
            println("[sonde domaines] tools/domains.json introuvable (depuis ${File("").absolutePath}) : annuaire ignoré")
            return emptyMap()
        }
        return runCatching {
            Json.parseToJsonElement(fichier.readText()).jsonObject["providers"]!!.jsonObject
                .mapValues { (_, valeur) ->
                    valeur.jsonArray
                        .map { it.jsonPrimitive.content.trim().trimEnd('/') }
                        .filter { it.startsWith("https://") && it.length > "https://".length }
                }
        }.getOrElse {
            println("[sonde domaines] annuaire illisible (${fichier.path}) : ${it.message}")
            emptyMap()
        }
    }

    private fun trouveAnnuaire(): File? {
        var dossier: File? = File("").absoluteFile
        while (dossier != null) {
            File(dossier, "tools/domains.json").takeIf { it.isFile }?.let { return it }
            dossier = dossier.parentFile
        }
        return null
    }

    private data class Candidat(val provider: String, val origine: String, val source: String) {
        fun resultat(
            statut: String,
            code: Int?,
            redirectTo: String? = null,
            error: String? = null,
            alive: Boolean,
        ) = Resultat(provider, origine, source, statut, code, redirectTo, error, alive)
    }

    private data class Resultat(
        val provider: String,
        val origine: String,
        val source: String,
        val statut: String,
        val code: Int?,
        val redirectTo: String?,
        val error: String?,
        val alive: Boolean,
    )

    private companion object {
        const val SOURCE_COMPILE = "compile"
        const val SOURCE_ANNUAIRE = "annuaire"

        const val STATUT_OK = "ok"
        const val STATUT_REDIRECT = "redirect"
        const val STATUT_CHALLENGE = "challenge"
        const val STATUT_DEAD = "dead"

        const val DELAI_S = 10L

        /** Le corps ne sert qu'à reconnaître un défi : inutile d'en lire plus. */
        const val LIMITE_CORPS = 64L * 1024

        /** Marqueurs de défi : interstitiel Cloudflare et « Bot shield active. ». */
        val DEFIS = listOf(
            "Just a moment",
            "_cf_chl_opt",
            "challenges.cloudflare.com/turnstile",
            "Bot shield active",
        )

        /**
         * Domaines compilés par catalogue, les constantes que [DomainBook]
         * utilise en plancher. Seul [SwiftFlowProvider.BASES_CONNUES] a dû être
         * rendu `internal` ; les autres sont déjà publiques.
         */
        val DOMAINES_COMPILES: Map<String, List<String>> = mapOf(
            "swiftflow" to SwiftFlowProvider.BASES_CONNUES,
            "purstream" to listOf(PurStreamProvider.API_BASE),
            "nakios" to listOf(NakiosProvider.API_BASE),
            "fstream" to listOf(FstreamProvider.BASE),
            "animesama" to listOf(AnimeSamaProvider.BASE),
            "cinestream" to listOf(CinestreamProvider.BASE),
            "wiflix" to listOf(WiflixProvider.BASE),
            "coflix" to listOf(CoflixProvider.BASE),
        )
    }
}
