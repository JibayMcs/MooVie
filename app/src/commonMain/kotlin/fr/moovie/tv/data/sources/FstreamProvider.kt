package fr.moovie.tv.data.sources

import fr.moovie.tv.core.sources.model.EmbedLink
import fr.moovie.tv.core.sources.model.MediaRef
import fr.moovie.tv.core.sources.port.HttpGateway
import fr.moovie.tv.core.sources.port.HttpMethod
import fr.moovie.tv.core.sources.port.HttpRequest
import fr.moovie.tv.core.sources.port.HttpResponse
import fr.moovie.tv.core.sources.port.SourceProvider
import fr.moovie.tv.shared.dispatcherEs
import fr.moovie.tv.shared.enNfd
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import com.fleeksoft.ksoup.Ksoup

/**
 * Provider French-Stream.
 *
 * Flux : recherche par titre (search.php, HTML) → meilleur résultat → id de page
 * → liste de lecteurs (film_api.php / episodes_p.php, JSON) → liens d'embed.
 *
 * ⚠️ fstream est derrière Cloudflare. On envoie le cookie statique `fsschal`
 * ci-dessous, rien de plus : si Cloudflare bloque, la recherche renvoie du HTML
 * de vérification et donc zéro résultat. Aucun contournement (proxy, empreinte
 * TLS imitée) n'est tenté, et il ne doit pas l'être.
 */
class FstreamProvider(
    private val http: HttpGateway,
    /**
     * Attente avant la reprise d'une requête passagère. Injectable pour que les
     * tests ne dorment pas pour de vrai : sur la JVM, [dispatcherEs] est
     * `Dispatchers.IO`, et le temps virtuel de `runTest` ne le couvre pas.
     */
    private val attente: suspend (Long) -> Unit = { delay(it) },
) : SourceProvider {

    override val name = "fstream"

    private val json = Json { ignoreUnknownKeys = true }

    // fstream ne connaît que son moteur de recherche interne : l'ID TMDB de
    // MediaRef ne lui sert à rien, il travaille sur le titre.

    /**
     * Un appel = un domaine. L'annuaire est lu à chaque entrée, donc un domaine
     * corrigé en cours de route s'applique sans redémarrage, et le domaine
     * retenu par la recherche (secours compris) est transmis tel quel aux
     * lecteurs de **ce** même appel : aucun champ partagé n'est muté pendant le
     * flux, deux appels concurrents ne peuvent pas mélanger leurs domaines.
     */
    override suspend fun sourcesFor(media: MediaRef): List<EmbedLink> = withContext(dispatcherEs) {
        // Le premier domaine de l'annuaire est le principal ; le suivant, s'il
        // existe, sert de secours à la recherche seulement (voir [search]).
        val domaines = DomainBook.bases(http, name, listOf(BASE))
        val season = (media as? MediaRef.Episode)?.season
        val (base, page) = searchBestMatch(media.title, media.year, season, domaines.first(), domaines.drop(1))
            ?: return@withContext emptyList()
        val pageId = extractPageId(page.link) ?: return@withContext emptyList()
        when (media) {
            is MediaRef.Movie -> filmPlayers(base, pageId, page.link, media.originalLanguage)
            is MediaRef.Episode -> episodePlayers(base, pageId, page.link, media.episode, media.originalLanguage)
        }
    }

    // --- Recherche ------------------------------------------------------------

    private data class SearchResult(val title: String, val link: String, val year: String?, val season: Int?)

    /**
     * Choisit le meilleur résultat pour un titre donné, et le domaine qui l'a
     * servi (le secours, si la recherche y a basculé). On matche D'ABORD le titre
     * (le nom de base, année/saison retirées) : sans ça, chercher « Dune » et filtrer
     * uniquement par année 2021 renvoyait « Dune Dreams (2021) » - un autre film.
     * On départage ensuite par saison (séries) puis par année.
     */
    private suspend fun searchBestMatch(
        title: String,
        year: String?,
        season: Int?,
        base: String,
        secours: List<String>,
    ): Pair<String, SearchResult>? {
        val recherche = search(title, base, secours)
        val results = recherche.resultats
        if (results.isEmpty()) return null
        val target = normalizeTitle(title)
        // 1) titres dont le nom de base correspond exactement. Sans titre exact,
        //    seul un résultat de la bonne année reste admissible (un film au titre
        //    traduit autrement) ; une série n'en a pas, et repartir sur « tout »
        //    servait une AUTRE série : chercher « Pretty Little Liars » ne rend
        //    que « The Perfectionists - Saison 1 », et son épisode 5 était joué à
        //    la place de celui de 2010 (relevé du 01/12/2026).
        val titled = results.filter { baseTitle(it.title) == target }
        val pool = titled.ifEmpty { year?.let { y -> results.filter { it.year == y } }.orEmpty() }
        if (pool.isEmpty()) return null
        // 2) filtre saison (séries), sans repli : la page d'une autre saison ne
        //    contient jamais l'épisode demandé, seulement un épisode homonyme.
        val parSaison = if (season != null) pool.filter { it.season == null || it.season == season } else pool
        // 2 bis) une année connue et franchement différente (plus d'un an
        //    d'écart) désigne une autre œuvre au même titre : « One Piece »
        //    l'animé (1999) servait la série Netflix (2023) depuis que les séries
        //    groupées sont lues. Un résultat sans année reste admissible. Les
        //    films ne sont pas concernés : leur choix ne change pas.
        val annee = year?.toIntOrNull()?.takeIf { season != null }
        val pool2 = if (annee == null) parSaison else parSaison.filter { r ->
            val ry = r.year?.toIntOrNull()
            ry == null || kotlin.math.abs(ry - annee) <= 1
        }
        if (pool2.isEmpty()) return null
        // 3) préférence à l'année, sinon premier.
        val choisi = year?.let { y -> pool2.firstOrNull { it.year == y } } ?: pool2.first()
        return recherche.base to choisi
    }

    /** Nom de base d'un titre de résultat : retire « (2021) » et « - Saison N ». */
    private fun baseTitle(raw: String): String {
        val noYear = raw.substringBefore(" (")
        val noSeason = SEASON_SUFFIX.replace(noYear, "")
        return normalizeTitle(noSeason)
    }

    /** Normalise pour comparaison : sans accents, minuscules, alphanumérique seulement. */
    private fun normalizeTitle(s: String): String =
        enNfd(s)
            // Plages explicites plutôt que `\p{Mn}` : les catégories Unicode ne
            // sont pas garanties par le moteur d'expressions régulières de
            // Kotlin/Native, et une classe muette y aurait laissé passer les
            // accents sans rien signaler. Ces cinq blocs couvrent les marques
            // combinantes que produit la décomposition d'un titre latin.
            .filterNot { c ->
                c.code in 0x0300..0x036F || c.code in 0x1AB0..0x1AFF ||
                    c.code in 0x1DC0..0x1DFF || c.code in 0x20D0..0x20FF ||
                    c.code in 0xFE20..0xFE2F
            }
            .lowercase()
            .replace(Regex("""[^a-z0-9]+"""), " ")
            .trim()

    /**
     * Issue d'une requête : la réponse réussie, une panne passagère (500, 502,
     * 504 ou pas de réponse du tout) seule éligible au domaine de secours, une
     * limitation de débit (429) ou un 503 (qui peut être un défi anti-bot, pas
     * une surcharge) qui restent sur le même domaine, ou un refus définitif.
     */
    private sealed interface Issue {
        data class Succes(val reponse: HttpResponse) : Issue
        data object Passagere : Issue
        data object Limitee : Issue
        data object Suspecte : Issue
        data object Definitive : Issue
    }

    private fun passagere(reponse: HttpResponse?): Boolean =
        reponse == null || reponse.status == 429 || reponse.status in 500..599

    /**
     * Délai avant la reprise : l'en-tête `Retry-After` s'il est un nombre de
     * secondes, borné à [1 s, 5 s] ; sinon [DELAI_REPRISE_MS]. La date HTTP n'est
     * pas lue : au-delà de quelques secondes, la reprise ne vaut plus rien.
     */
    private fun delaiReprise(reponse: HttpResponse?): Long {
        val secondes = reponse?.header("Retry-After")?.trim()?.toLongOrNull()
            ?: return DELAI_REPRISE_MS
        return secondes.coerceIn(1L, DELAI_REPRISE_MAX_S) * 1000
    }

    /**
     * Une requête, et **une seule** reprise si la panne est passagère. Un 403 ou
     * tout autre statut ne déclenche aucune reprise : relancer un refus ne fait
     * qu'aggraver le blocage.
     *
     * Un 429 se reprend une fois sur **le même domaine**, après le délai demandé
     * (borné). S'il revient encore, c'est une [Issue.Limitee] : une limitation de
     * débit se subit, elle n'ouvre pas le secours. Un 503 se reprend de même une
     * fois, mais reste une [Issue.Suspecte] : il peut répondre à un défi
     * anti-bot, et changer de domaine reviendrait à le contourner.
     */
    private suspend fun envoyer(requete: HttpRequest): Issue {
        val premiere = http.fetch(requete)
        if (premiere?.isSuccessful == true) return Issue.Succes(premiere)
        if (!passagere(premiere)) return Issue.Definitive
        attente(delaiReprise(premiere))
        val reprise = http.fetch(requete)
        return when {
            reprise?.isSuccessful == true -> Issue.Succes(reprise)
            premiere?.status == 429 || reprise?.status == 429 -> Issue.Limitee
            premiere?.status == 503 || reprise?.status == 503 -> Issue.Suspecte
            passagere(reprise) -> Issue.Passagere
            else -> Issue.Definitive
        }
    }

    /** Corps de la réponse, ou null si la requête n'a pas abouti (après reprise éventuelle). */
    private suspend fun corps(requete: HttpRequest): String? =
        (envoyer(requete) as? Issue.Succes)?.reponse?.body

    private fun requeteRecherche(base: String, query: String) = HttpRequest(
        url = "$base/engine/ajax/search.php",
        method = HttpMethod.POST,
        form = mapOf("query" to query, "page" to "1"),
        headers = baseHeaders() + ("X-Requested-With" to "XMLHttpRequest"),
    )

    /** Résultat de recherche : les titres trouvés, et le domaine qui les a servis. */
    private data class Recherche(val base: String, val resultats: List<SearchResult>)

    /**
     * Recherche sur [base] (avec sa reprise). Le secours, le premier domaine
     * différent de [base] dans l'annuaire, n'est interrogé qu'après une panne
     * **500/502/504 ou réseau** qui persiste, en une seule requête. Il n'est retenu que
     * s'il répond avec succès : sinon le résultat est vide et [base] reste celui
     * de l'appel.
     *
     * Ni un 429 (limitation de débit : changer de domaine reviendrait à la
     * contourner), ni un 503 (possible défi anti-bot), ni un 403 (refus du site) ne basculent. Le secours ne sert
     * qu'à une panne de surcharge, pas à passer un contrôle d'accès.
     */
    private suspend fun search(query: String, base: String, secours: List<String>): Recherche {
        val html = when (val issue = envoyer(requeteRecherche(base, query))) {
            is Issue.Succes -> issue.reponse.body
            Issue.Definitive, Issue.Limitee, Issue.Suspecte -> return Recherche(base, emptyList())
            Issue.Passagere -> {
                val alt = secours.firstOrNull { it != base } ?: return Recherche(base, emptyList())
                val reponse = http.fetch(requeteRecherche(alt, query))
                if (reponse == null || !reponse.isSuccessful) return Recherche(base, emptyList())
                return Recherche(alt, analyser(reponse.body))
            }
        }
        return Recherche(base, analyser(html))
    }

    private fun analyser(html: String?): List<SearchResult> {
        val doc = Ksoup.parse(html.orEmpty())
        return doc.select("div.search-item").flatMap { el ->
            val t = el.selectFirst(".search-title")?.text()?.trim() ?: return@flatMap emptyList()
            // Série groupée : une seule entrée, sans lien, les saisons sont dans
            // `data-seasons`. Un attribut présent mais illisible ne tombe pas sur
            // le chemin classique : l'item est simplement ignoré.
            if (el.hasAttr("data-seasons")) return@flatMap saisonsGroupees(el.attr("data-seasons"), t)
            val onclick = el.selectFirst("[onclick]")?.attr("onclick").orEmpty()
            val link = LOCATION_HREF.find(onclick)?.groupValues?.get(1)
                ?: el.selectFirst("a[href]")?.absUrl("href")
                ?: return@flatMap emptyList()
            val yr = YEAR_PAREN.find(t)?.groupValues?.get(1)
                ?: YEAR_URL.find(link)?.groupValues?.get(1)
            val se = SEASON.find(t)?.groupValues?.get(1)?.toIntOrNull()
            listOf(SearchResult(t, link, yr, se))
        }
    }

    /**
     * Une entrée par saison d'une série groupée, lue dans `data-seasons` :
     * `[{"n":1,"l":"/<id>-<slug>.html","p":"…"}, …]`.
     *
     * Ksoup a déjà décodé les entités HTML (`&quot;`) ; `\/` est un échappement
     * JSON valide. Le lien est gardé tel quel, comme celui des items classiques
     * (relatif au site), et [extractPageId] en tire l'identifiant de la page de
     * la saison. Le titre perd son suffixe « - série » pour que [baseTitle]
     * donne le nom de base. Un JSON malformé, une saison sans numéro ou sans
     * lien reconnaissable est ignoré : rien ne doit planter sur un format qui
     * peut changer.
     */
    private fun saisonsGroupees(brut: String, titre: String): List<SearchResult> {
        val tableau = runCatching { json.parseToJsonElement(brut) as? JsonArray }.getOrNull()
            ?: return emptyList()
        val propre = SUFFIXE_SERIE.replace(titre, "")
        val saisons = tableau.mapNotNull { element ->
            val saison = element as? JsonObject ?: return@mapNotNull null
            val numero = (saison["n"] as? JsonPrimitive)?.intOrNull
                ?.takeIf { it > 0 } ?: return@mapNotNull null
            val lien = (saison["l"] as? JsonPrimitive)?.contentOrNull
                ?.takeIf { PAGE_ID.containsMatchIn(it) } ?: return@mapNotNull null
            numero to lien
        }
        // L'année de la série se lit d'abord dans le lien d'une saison
        // (« one-piece-saison-2-2023 ») : elle y est celle de la série, pour
        // toutes ses saisons. Celle du titre n'est qu'un repli : souvent absente
        // (« One Piece - série »), parfois fausse (« The Witcher - série (2022) »
        // pour une série de 2019, relevé du 17/12/2026). Sans année, l'animé
        // One Piece (1999) recevait la série Netflix (2023).
        val yr = saisons.firstNotNullOfOrNull { (_, lien) -> ANNEE_LIEN.find(lien)?.groupValues?.get(1) }
            ?: YEAR_PAREN.find(propre)?.groupValues?.get(1)
        return saisons.map { (numero, lien) -> SearchResult(propre, lien, yr, numero) }
    }

    // --- Lecteurs film --------------------------------------------------------

    private suspend fun filmPlayers(base: String, pageId: String, pageUrl: String, original: String?): List<EmbedLink> {
        val payload = corps(
            HttpRequest(
                url = "$base/engine/ajax/film_api.php?id=$pageId",
                headers = baseHeaders() + mapOf(
                    "Referer" to pageUrl,
                    "Accept" to "application/json, text/plain, */*",
                ),
            ),
        ) ?: return emptyList()

        val root = runCatching { json.parseToJsonElement(payload).jsonObject }.getOrNull() ?: return emptyList()
        val players = root["players"]?.let { it as? JsonObject } ?: return emptyList()

        val links = mutableListOf<EmbedLink>()
        for ((hoster, versionsEl) in players) {
            val versions = versionsEl as? JsonObject ?: continue
            for ((version, urlEl) in versions) {
                val raw = (urlEl as? JsonPrimitive)?.content?.trim().orEmpty()
                if (raw.isBlank()) continue
                val url = usableUrl(raw) ?: continue
                links += EmbedLink(
                    url = url,
                    hoster = hoster,
                    language = mapLanguage(version, original),
                    // La clé de version distingue plusieurs copies d'un même
                    // hébergeur dans la même langue : sans elle, la liste affiche
                    // trois « Vidzy » indiscernables.
                    variant = variantLabel(version),
                )
            }
        }
        return links.distinctBy { it.url }
    }

    // --- Lecteurs épisode -----------------------------------------------------

    private suspend fun episodePlayers(
        base: String,
        pageId: String,
        pageUrl: String,
        episode: Int,
        original: String?,
    ): List<EmbedLink> {
        val payload = corps(
            HttpRequest(
                url = "$base/engine/ajax/episodes_p.php?id=$pageId",
                headers = baseHeaders() + mapOf(
                    "Referer" to pageUrl,
                    "Accept" to "application/json, text/plain, */*",
                ),
            ),
        ) ?: return emptyList()

        val root = runCatching { json.parseToJsonElement(payload).jsonObject }.getOrNull() ?: return emptyList()
        val links = mutableListOf<EmbedLink>()
        // Structure : { vf: { "1": { premium: url, ... } }, vostfr: {...}, vo: {...} }
        for (lang in listOf("vf", "vostfr", "vo")) {
            val byEpisode = root[lang] as? JsonObject ?: continue
            val providers = byEpisode[episode.toString()] as? JsonObject ?: continue
            for ((hoster, urlEl) in providers) {
                val raw = (urlEl as? JsonPrimitive)?.content?.trim().orEmpty()
                if (raw.isBlank()) continue
                usableUrl(raw)?.let { url ->
                    links += EmbedLink(url = url, hoster = hoster, language = mapLanguage(lang, original))
                }
            }
        }
        return links.distinctBy { it.url }
    }

    // --- Helpers --------------------------------------------------------------

    private fun baseHeaders() = mapOf("User-Agent" to UA, "Cookie" to COOKIE)

    private fun extractPageId(url: String): String? = PAGE_ID.find(url)?.groupValues?.get(1)

    /**
     * Certaines entrées ne sont pas des URL mais un identifiant nu. On les
     * écarte plutôt que de les développer.
     *
     * L'ancienne version fabriquait `https://www.fembed.com/v/<id>` pour netu -
     * or **fembed a fermé en 2022** et l'hôte ne résout même plus. Chaque entrée
     * de ce type produisait donc un lien mort par construction : une ligne de
     * plus dans le panneau des sources, une résolution tentée pour rien, et un
     * utilisateur qui essaie une source condamnée d'avance. Mesuré en sondant
     * les liens « netu » : échec réseau, hôte injoignable.
     *
     * Tant qu'on ne sait pas vers quel hébergeur un identifiant nu pointe
     * réellement, ne rien proposer vaut mieux que proposer faux. Même règle
     * pour les hébergeurs qu'on a renoncé à lire, voir [UNSUPPORTED_HOST].
     */
    private fun usableUrl(raw: String): String? =
        raw.takeIf { it.startsWith("http") && !UNSUPPORTED_HOST.containsMatchIn(it) }

    companion object {
        /**
         * Domaine courant - il **tourne**, et c'est la seule chose qui a tué ce
         * provider jusqu'ici.
         *
         * `.one` répond encore, mais en 301 vers `.net` : suffisant pour qu'un
         * navigateur ne voie rien, fatal pour nous. La recherche est un POST, et
         * une redirection de POST se rejoue en GET - le formulaire est perdu en
         * route, la réponse arrive vide, et le provider rend zéro titre sans
         * qu'aucune erreur ne soit levée. Relevé du 23/09/2026 : sept titres sur
         * neuf perdus d'un coup, alors que le site marchait parfaitement au
         * navigateur.
         *
         * Le HTML, lui, est intact (`div.search-item`, `.search-title`,
         * `onclick="location.href='…'"`) : au prochain silence de fstream,
         * vérifier le domaine **avant** de soupçonner les sélecteurs.
         */
        const val BASE = "https://french-stream.net"

        /**
         * L'étiquette d'une clé de version, ou null si on ne sait pas la nommer.
         *
         * Relevé du 09/12/2026 sur quatre films : `default`, `vff`, `vfq`, toutes
         * françaises ; les épisodes sont rangés sous `vf`, `vostfr` et `vo`.
         *
         * `voeng` (anglais) n'est la **VO** que d'un titre d'origine anglaise
         * ([originalLanguage], code TMDB) : l'anglais d'un film français ou d'un
         * animé est un doublage, et le ranger en VO empoisonnait le canal VO.
         * Une clé inconnue donne null : la reprendre en majuscules inventait une
         * langue (« VOENG », « MULTI »…) qu'aucun filtre ne sait servir.
         */
        internal fun mapLanguage(version: String, originalLanguage: String?): String? {
            val original = originalLanguage?.trim()?.lowercase()?.take(2)?.takeIf { it.isNotEmpty() }
            return when (version.lowercase()) {
                // "default" sur French-Stream = version française du site.
                "vf", "vff", "vfq", "premium", "default" -> "VF"
                // `vostfr_hd` est du VOSTFR - un palier de qualité, pas une langue.
                // Le ranger en VO gonflait la section VO de liens sous-titrés en
                // français et vidait la section VOSTFR de sa meilleure copie.
                "vostfr", "vostfr_hd" -> "VOSTFR"
                // Le site dit lui-même « version originale ».
                "vo" -> "VO"
                "voeng" -> if (original == "en") "VO" else null
                else -> null
            }
        }
        /** Attente par défaut avant la reprise d'une panne passagère (sans `Retry-After` exploitable). */
        private const val DELAI_REPRISE_MS = 1_500L

        /** Plafond d'un `Retry-After` : au-delà, la valeur est plafonnée à 5 s et la reprise a lieu quand même. */
        private const val DELAI_REPRISE_MAX_S = 5L

        const val UA =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"
        /**
         * Valeur posée par la page de vérification du site, qui change de temps en temps.
         *
         * Symptôme quand elle change : film_api.php et episodes_p.php répondent une page
         * « Verification... » (HTML) au lieu du JSON, et le catalogue ne rend plus aucun lien.
         */
        const val COOKIE = "fsschal=k7x2m9q4v3b8; dle_skin=VFV25; dle_newpm=0"

        /**
         * Libellé lisible de la clé de version, ou null quand elle n'apporte rien
         * de plus que la section de langue déjà affichée.
         *
         * `vff` et `vfq` sont deux **doublages** distincts - France et Québec -
         * que les spectateurs francophones différencient parfaitement. Les écraser
         * tous les deux en « VF » privait la liste de son seul repère : c'est ce
         * qui produisait trois boutons « Vidzy » impossibles à départager.
         */
        fun variantLabel(version: String): String? = when (version.lowercase()) {
            "vff" -> "VF France"
            "vfq" -> "VF Québec"
            "premium" -> "Premium"
            "voeng" -> "VO anglais"
            "vostfr_hd" -> "VOSTFR HD"
            // "vf", "vostfr", "vo", "default" : redondants avec la langue.
            else -> null
        }

        /**
         * Hébergeurs qu'on renonce à lire - donc qu'on cesse de proposer.
         *
         * Distinction volontaire avec « Ne répond pas » : ce libellé signale une
         * source qui **pourrait** marcher et qu'on n'a pas réussi à joindre cette
         * fois-ci. Ces deux-là ne peuvent pas marcher, jamais, faute
         * d'extracteur - les afficher, c'est promettre une lecture qui n'aura
         * pas lieu. Même raison que l'abandon des identifiants nus plus haut.
         *
         * - **filemoon** ne sert plus de page lecteur mais une coquille SPA :
         *   il n'y a rien à décoder dans la réponse HTML, il faudrait exécuter
         *   son JavaScript. Trop cher pour un hébergeur.
         * - **mixdrop** (redirigé vers `miixdrop`) est extractible en théorie,
         *   mais mesuré sur 5 titres et 148 liens il n'apparaît **qu'une fois**,
         *   sur un titre offrant déjà 19 sources jouables dont du VF. Le gain ne
         *   paye pas la rétro-ingénierie d'une obfuscation maison.
         *
         * Écrire l'extracteur un jour = retirer l'entrée d'ici. Constaté servi
         * par ce seul catalogue ; si un autre s'y met, ce filtre remontera d'un
         * cran plutôt que d'être recopié.
         */
        private val UNSUPPORTED_HOST = Regex("""mi+xdrop|filemoon""", RegexOption.IGNORE_CASE)

        private val LOCATION_HREF = Regex("""location\.href=['"]([^'"]+)['"]""")
        private val YEAR_PAREN = Regex("""\((\d{4})\)""")
        private val YEAR_URL = Regex("""-(\d{4})\.html""")
        private val SEASON = Regex("""Saison\s+(\d+)""", RegexOption.IGNORE_CASE)
        private val SEASON_SUFFIX = Regex("""\s*-\s*Saison\s+\d+.*$""", RegexOption.IGNORE_CASE)
        /** Suffixe « - série » d'une entrée groupée, retiré avant le calcul du nom de base. */
        /** Année en fin de lien de saison groupée : « …-saison-2-2023.html ». */
        private val ANNEE_LIEN = Regex("""-((?:19|20)\d{2})\.html$""")

        private val SUFFIXE_SERIE = Regex("""\s*-\s*s[ée]rie\s*$""", RegexOption.IGNORE_CASE)
        private val PAGE_ID = Regex("""/(\d+)-[^/]+\.html""")
    }
}
