package fr.moovie.tv.data.sources

import com.fleeksoft.ksoup.Ksoup
import com.fleeksoft.ksoup.nodes.Document
import fr.moovie.tv.core.sources.model.EmbedLink
import fr.moovie.tv.core.sources.model.MediaRef
import fr.moovie.tv.core.sources.port.HttpGateway
import fr.moovie.tv.core.sources.port.SourceProvider
import fr.moovie.tv.core.sources.port.getBody
import fr.moovie.tv.shared.dispatcherEs
import io.ktor.http.encodeURLParameter
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext

/**
 * Catalogue d'animés vostfree (CMS DataLife Engine).
 *
 * ### Flux de résolution (relevé sur le site le 21/12/2026)
 *
 * 1. Recherche : `GET /index.php?do=search&subaction=search&story=<titre>`,
 *    200 sans défi. Douze résultats par page ; la page suivante se demande par
 *    `search_start=2`. Chaque résultat (`div.search-result`) déclare :
 *    - la langue, **deux fois** : le bloc `div.quality` (« VF » ou « VOSTFR »)
 *      et le suffixe du titre (« FRENCH » ou « VOSTFR ») ;
 *    - l'année, dans le champ libellé « Année » (lien `/year/NNNN/`) ;
 *    - la saison (`Saison 01`) pour une série, une durée (`Temps`) pour un film.
 * 2. **Une fiche = une saison dans une langue.** La VF et la VOSTFR d'une même
 *    saison sont deux fiches distinctes, avec deux identifiants.
 * 3. Sur la fiche, `select.new_player_selector` liste les épisodes
 *    (`<option value="buttons_N">Episode 0N</option>`, « Film » pour un film).
 *    Chaque `div#buttons_N` porte les lecteurs (`div#player_P.new_player_<type>`),
 *    et `div#content_player_P` le contenu : un identifiant que le script du site
 *    (`anime.js`) colle derrière un préfixe propre au type, ou une URL complète
 *    pour les types qui l'insèrent telle quelle.
 *
 * ### La langue
 *
 * Mesurée sur 68 résultats de recherche : `quality` VF va toujours avec le
 * suffixe FRENCH, VOSTFR avec VOSTFR, sans exception. Un seul titre n'avait
 * pas de suffixe ; son slug (`…-vostfr-ddl-…`) portait alors la langue. On
 * exige que deux déclarations concordent ; un désaccord, ou une valeur
 * inconnue, et la fiche est ignorée. Une langue qu'on ne peut pas affirmer ne
 * s'étiquette pas.
 *
 * ### La numérotation
 *
 * Les fiches de saison sont numérotées de 1 à n, comme les saisons TMDB depuis
 * qu'elles sont ramenées à une numérotation relative. Les grandes séries
 * tiennent en une seule fiche « Saison 01 » numérotée en absolu : pour la
 * saison 1 TMDB, absolu et relatif coïncident ; pour les suivantes, aucune
 * fiche ne porte le numéro de saison demandé, et rien n'est rendu - plutôt
 * qu'un épisode décalé.
 *
 * Le numéro se lit dans le **libellé** de l'option, jamais dans l'identifiant
 * du bloc : sur la fiche VOSTFR d'une série longue qui ne garde que les
 * épisodes 747 et suivants, `buttons_1` existe et contient… l'épisode 747 (le
 * bloc affiché par défaut). Le prendre pour l'épisode 1 servirait le mauvais.
 */
class VostfreeProvider(private val http: HttpGateway) : SourceProvider {

    override val name = "vostfree"

    // vostfree ne connaît que son moteur de recherche interne : l'ID TMDB ne lui
    // sert à rien, le titre se confirme par titre + année + saison.

    override suspend fun sourcesFor(media: MediaRef): List<EmbedLink> = withContext(dispatcherEs) {
        // Les spéciaux (saison 0) ne se rapprochent de rien de sûr : le site
        // range sous « Saison 00 » des séries entières en numérotation absolue.
        if (media is MediaRef.Episode && (media.season < 1 || media.episode < 1)) {
            return@withContext emptyList()
        }
        val base = DomainBook.base(http, name, BASE)
        val resultats = search(base, media.title)
        val fiches = choisirFiches(resultats, media)
        if (fiches.isEmpty()) return@withContext emptyList()

        coroutineScope {
            fiches.map { (langue, fiche) ->
                async {
                    val page = get("$base${fiche.chemin}", referer = "$base/") ?: return@async emptyList()
                    val cible = when (media) {
                        is MediaRef.Movie -> null
                        is MediaRef.Episode -> media.episode
                    }
                    liensDeFiche(page, cible, langue)
                }
            }.awaitAll().flatten().distinctBy { it.url }
        }
    }

    /**
     * Résultats de recherche pour [titre] : la première page, et la deuxième
     * si le site en annonce plus de douze. Au-delà, le titre est trop vague
     * pour qu'on y trouve la bonne fiche à coup sûr.
     */
    private suspend fun search(base: String, titre: String): List<Resultat> {
        val q = titre.encodeURLParameter(spaceToPlus = true)
        val url = "$base/index.php?do=search&subaction=search&story=$q"
        val premiere = get(url, referer = "$base/") ?: return emptyList()
        val resultats = parseSearch(premiere).toMutableList()
        if ((totalAnnonce(premiere) ?: 0) > PAR_PAGE) {
            get("$url&search_start=2&result_from=${PAR_PAGE + 1}", referer = url)
                ?.let { resultats += parseSearch(it) }
        }
        return resultats.distinctBy { it.chemin }
    }

    private suspend fun get(url: String, referer: String): String? =
        http.getBody(url, mapOf("User-Agent" to Ua.BROWSER, "Referer" to referer))

    companion object {
        const val BASE = "https://ipv4.vostfree.ws"

        /** Résultats par page de recherche (DataLife Engine, réglage du site). */
        private const val PAR_PAGE = 12

        /**
         * Un résultat de recherche, tel que le site le déclare.
         *
         * @param chemin chemin de la fiche (`/265-…html`), reconstruit avec le
         *        domaine du jour : le site change de domaine, pas de chemins.
         * @param langue « VF » ou « VOSTFR », null si les deux déclarations ne
         *        concordent pas.
         * @param saison null pour un film (le résultat déclare une durée).
         */
        internal data class Resultat(
            val chemin: String,
            val titre: String,
            val langue: String?,
            val annee: Int?,
            val saison: Int?,
            val film: Boolean,
        )

        internal fun parseSearch(html: String): List<Resultat> {
            val doc = Ksoup.parse(html)
            return doc.select("div.search-result").mapNotNull { el ->
                val lien = el.selectFirst("div.title a[href]") ?: return@mapNotNull null
                val chemin = CHEMIN_FICHE.find(lien.attr("href"))?.groupValues?.get(1)
                    ?: return@mapNotNull null
                val titre = lien.text().trim()
                val qualite = el.selectFirst("div.quality")?.text()?.trim().orEmpty()
                // L'année du champ libellé, et seulement de lui : la description
                // peut citer d'autres années.
                val annee = el.select("ul.additional li")
                    .firstOrNull { li -> li.selectFirst("span")?.text()?.trim()?.startsWith("Ann") == true }
                    ?.selectFirst("a[href*=/year/]")?.text()?.trim()?.toIntOrNull()
                val champs = el.select("div.alt > div").associate { d ->
                    d.selectFirst("span")?.text()?.trim().orEmpty() to d.selectFirst("b")?.text()?.trim().orEmpty()
                }
                val saison = champs.entries.firstOrNull { it.key.startsWith("Saison") }?.value?.toIntOrNull()
                val film = saison == null && champs.keys.any { it.startsWith("Temps") }
                Resultat(chemin, titre, langueDe(qualite, titre, chemin), annee, saison, film)
            }
        }

        /** « Trouvé N réponses » : le total annoncé par la recherche, ou null. */
        internal fun totalAnnonce(html: String): Int? =
            TOTAL.find(html)?.groupValues?.get(1)?.toIntOrNull()

        /**
         * La langue d'un résultat, si **deux** déclarations concordent :
         * `quality` « VF » avec le suffixe « FRENCH », « VOSTFR » avec « VOSTFR ».
         *
         * Sans suffixe dans le titre, le slug de la fiche ([chemin]) tient lieu
         * de seconde déclaration (`-vf-`, `-french-` ou `-vostfr-`), à condition
         * de n'en porter qu'une. Un suffixe présent mais contraire n'est jamais
         * rattrapé par le slug.
         */
        internal fun langueDe(qualite: String, titre: String, chemin: String = ""): String? {
            val suffixe = SUFFIXE_LANGUE.find(titre)?.groupValues?.get(1)?.uppercase()
            val seconde = when (suffixe) {
                "FRENCH" -> "VF"
                "VOSTFR" -> "VOSTFR"
                else -> JETON_SLUG.findAll(chemin.lowercase())
                    .map { if (it.groupValues[1] == "vostfr") "VOSTFR" else "VF" }
                    .toSet().singleOrNull()
            }
            val premiere = when {
                qualite.equals("VF", ignoreCase = true) -> "VF"
                qualite.equals("VOSTFR", ignoreCase = true) -> "VOSTFR"
                else -> null
            }
            return premiere?.takeIf { it == seconde }
        }

        /**
         * Le nom de l'œuvre dans un titre de résultat : sans suffixe de langue,
         * sans marque de saison (« Saison 2 », « 2nd season », ou un nombre
         * final égal à la saison déclarée, comme dans « Titre 3 » pour la
         * saison 3).
         *
         * Le nombre final n'est retiré que s'il **égale** la saison, et à partir
         * de la saison 2 : un titre qui se termine par un nombre (« … 100 ») ne
         * doit pas perdre son nom.
         */
        internal fun nomDeBase(titre: String, saison: Int?): String {
            var t = SUFFIXE_LANGUE.replace(titre.trim(), "").trim()
            if (saison != null) {
                t = MARQUE_SAISON.replace(t, "").trim()
                if (saison >= 2) {
                    NOMBRE_FINAL.find(t)?.let { m ->
                        if (m.groupValues[1].toIntOrNull() == saison) t = t.substring(0, m.range.first).trim()
                    }
                }
            }
            return t.trimEnd(':', '-', ' ')
        }

        /**
         * Les fiches à lire pour [media], au plus une par langue.
         *
         * Un résultat est retenu si :
         * - sa langue est sûre ([langueDe]) ;
         * - son nom ([nomDeBase]) égale exactement le titre demandé, une fois
         *   normalisés (casse, accents, ponctuation) : la recherche du site est
         *   en texte intégral et rend des titres voisins ;
         * - il est de la bonne nature (film, ou série de la **même saison**) ;
         * - son année déclarée est compatible avec celle du titre (voir
         *   [anneeCompatible]). Sans année d'un côté ou de l'autre, rien n'est
         *   confirmé, donc rien n'est retenu.
         *
         * Deux fiches candidates pour la même langue (deux parties d'une même
         * saison, par exemple) : la langue est abandonnée plutôt que tirée au
         * hasard - elles pourraient se recouvrir sous des numéros différents.
         *
         * ### Risque connu
         *
         * La correspondance se fait sur « Saison NN » : si le site découpe une
         * saison autrement que TMDB (deux cours là où TMDB a une seule saison),
         * la saison N du site peut viser un autre épisode que celui demandé.
         * [MediaRef] ne porte pas le nombre d'épisodes de la saison TMDB, il
         * n'y a donc rien à comparer. Garde-fou : [liensDeFiche] ne rend rien
         * si le numéro demandé n'existe pas dans la fiche, ce qui écarte au
         * moins le décalage silencieux en fin de saison.
         */
        internal fun choisirFiches(resultats: List<Resultat>, media: MediaRef): Map<String, Resultat> {
            val vise = AnimeSamaProvider.normalise(media.title)
            val anneeTitre = media.year?.trim()?.take(4)?.toIntOrNull()
            if (vise.isEmpty() || anneeTitre == null) return emptyMap()
            val saisonVisee = (media as? MediaRef.Episode)?.season
            return resultats
                .filter { r ->
                    val langue = r.langue
                    val annee = r.annee
                    langue != null && annee != null &&
                        when (media) {
                            is MediaRef.Movie -> r.film
                            is MediaRef.Episode -> !r.film && r.saison == saisonVisee
                        } &&
                        AnimeSamaProvider.normalise(nomDeBase(r.titre, r.saison)) == vise &&
                        anneeCompatible(annee, anneeTitre, saisonVisee, vf = langue == "VF")
                }
                .groupBy { it.langue!! }
                .filterValues { it.size == 1 }
                .mapValues { it.value.single() }
        }

        /**
         * L'année d'une fiche contre celle du titre TMDB (première diffusion).
         *
         * Un film : à un an près. Une série : la fiche de la saison N date de la
         * diffusion de **cette** saison, donc d'après ; fenêtre de `2 × N` ans
         * (une saison 4 diffusée huit ans après la première a été mesurée), et
         * un an d'avance toléré.
         *
         * Une fiche **VF de série** peut dater du doublage français : la VF
         * d'une série longue de 1999 est datée de 2005 sur le site. Elle reçoit
         * [RETARD_DOUBLAGE] ans de plus. La borne haute écarte quand même un
         * remake homonyme, mesuré à dix ans d'écart ou plus sur les cas connus.
         *
         * Toute la fenêtre est plafonnée à [ECART_MAX] ans après l'année TMDB,
         * quelle que soit la saison : sans plafond, la saison 5 en VF passait
         * à dix-sept ans d'écart, remake compris.
         */
        internal fun anneeCompatible(annee: Int, anneeTitre: Int, saison: Int?, vf: Boolean = false): Boolean =
            if (saison == null) {
                annee in (anneeTitre - 1)..(anneeTitre + 1)
            } else {
                val retard = if (vf) RETARD_DOUBLAGE else 0
                annee in (anneeTitre - 1)..(anneeTitre + minOf(2 * saison + retard, ECART_MAX))
            }

        /** Écart maximal toléré entre l'année TMDB et la fiche d'une série (sous les dix ans d'un remake). */
        private const val ECART_MAX = 9

        /** Années de retard tolérés pour la date d'une fiche VF de série. */
        private const val RETARD_DOUBLAGE = 7

        /**
         * Les liens d'embed de l'épisode [episode] (null : le film) sur une fiche.
         *
         * L'option est choisie par son **libellé** (« Episode 0747 »), jamais par
         * l'identifiant du bloc. Deux options pour le même numéro : on ne choisit
         * pas, rien n'est rendu.
         */
        internal fun liensDeFiche(html: String, episode: Int?, langue: String): List<EmbedLink> {
            val doc = Ksoup.parse(html)
            val options = doc.select("select.new_player_selector option").mapNotNull { o ->
                val bloc = BLOC.matchEntire(o.attr("value").trim())?.value ?: return@mapNotNull null
                bloc to o.text().trim()
            }
            val retenues = options.filter { (_, libelle) ->
                if (episode == null) {
                    libelle.equals("Film", ignoreCase = true)
                } else {
                    LIBELLE_EPISODE.matchEntire(libelle)?.groupValues?.get(1)?.toIntOrNull() == episode
                }
            }
            val bloc = retenues.singleOrNull()?.first ?: return emptyList()
            return lecteurs(doc, bloc).mapNotNull { (type, contenu) ->
                val url = embedUrl(type, contenu) ?: return@mapNotNull null
                val hebergeur = hebergeurLu(url) ?: return@mapNotNull null
                EmbedLink(url = url, hoster = hebergeur, language = langue)
            }
        }

        /** Les lecteurs d'un bloc d'épisode : (type `new_player_<type>`, contenu). */
        private fun lecteurs(doc: Document, bloc: String): List<Pair<String, String>> {
            val boite = doc.getElementById(bloc) ?: return emptyList()
            return boite.children().mapNotNull { d ->
                val id = d.id()
                if (!id.startsWith("player_")) return@mapNotNull null
                val type = d.classNames().firstNotNullOfOrNull { TYPE.matchEntire(it)?.groupValues?.get(1) }
                    ?: return@mapNotNull null
                val contenu = doc.getElementById("content_$id")?.text()?.trim().orEmpty()
                if (contenu.isEmpty()) null else type to contenu
            }
        }

        /**
         * L'URL d'embed que construirait le script du site pour ce type de
         * lecteur, ou null.
         *
         * Seuls les types dont l'hébergeur se lit encore sont reconstruits :
         * sibnet et uqload (identifiant derrière un préfixe), et les types qui
         * insèrent une URL complète telle quelle (`vip`, `moevideo`…). Les
         * autres préfixes (myvi, ok.ru, fembed, mail.ru…) mènent à des
         * hébergeurs sans extracteur ou disparus.
         */
        internal fun embedUrl(type: String, contenu: String): String? = when (type) {
            "sibnet" -> contenu.takeIf { ID_NUMERIQUE.matches(it) }
                ?.let { "https://video.sibnet.ru/shell.php?videoid=$it" }
            // L'alias du site ; UqloadExtractor le connaît et suit sa redirection.
            "uqload" -> contenu.takeIf { ID_ALNUM.matches(it) }?.let { "https://uqload.io/embed-$it.html" }
            in TYPES_URL_DIRECTE -> contenu.takeIf { URL_SURE.matches(it) }
            else -> null
        }

        /**
         * Le nom d'hébergeur d'une URL, s'il fait partie de ceux qu'on sait lire.
         *
         * ### Pourquoi pas vudeo ni opvid
         *
         * Ce sont les hébergeurs propres au site, présents sur presque tous les
         * épisodes - et **tous morts** au relevé du 21/12/2026, sans contournement
         * possible puisqu'il n'y a plus de vidéo derrière :
         * - `opvid.org` : page « Coming Soon » de 1,4 Ko pour toute URL, racine
         *   comprise ;
         * - `vudeo.io` : IP d'un parking de domaines (Team Internet), page de
         *   mots-clés en HTTP, TLS coupé en HTTPS ;
         * - `vudeo.net` : script de redirection d'un routeur de parking ;
         * - `vudeo.co` : redirigé vers un parking `ww38.` ;
         * - `vudeo.ws` : redirigé vers une régie publicitaire.
         *
         * Aucun extracteur n'est donc écrit pour eux : il n'y a aucune page de
         * lecteur à analyser, et un extracteur qui ne lit rien rendrait null sur
         * chaque lien. Même constat pour `getvid.club` (le type `vip` le plus
         * fréquent : plus de DNS), `upvid.co` et `ninjastream.to` (parkings), la
         * famille StreamSB (`sbfull`, `sblongvu`…, morte) et `fembed`. À rouvrir
         * si l'un d'eux réapparaît sur un domaine vivant.
         *
         * sibnet se nomme d'après son domaine enregistrable : [hosterOf] rendrait
         * « video » (`video.sibnet.ru`), une étiquette écartée comme générique.
         */
        internal fun hebergeurLu(url: String): String? {
            val hote = HOTE.find(url)?.groupValues?.get(1)?.lowercase() ?: return null
            val nom = if (hote == "sibnet.ru" || hote.endsWith(".sibnet.ru")) "sibnet" else hosterOf(url)
            return nom.takeIf { it in HEBERGEURS_LUS }
        }

        /**
         * Hébergeurs du site pour lesquels un extracteur existe. dood (`dood.so`,
         * `dood.li`…) n'en fait pas partie : il redirige vers playmogo, derrière
         * un défi Cloudflare qu'aucun client sans navigateur ne passe.
         */
        private val HEBERGEURS_LUS = setOf("sibnet", "uqload", "voe")

        /** Types dont le script insère le contenu tel quel comme source d'iframe. */
        private val TYPES_URL_DIRECTE = setOf("vip", "moevideo", "vid", "cloudy", "vk2")

        private val CHEMIN_FICHE = Regex("""^(?:https?://[^/]+)?(/\d+-[A-Za-z0-9-]+\.html)$""")
        private val SUFFIXE_LANGUE = Regex("""\s+(VOSTFR|FRENCH)\s*$""", RegexOption.IGNORE_CASE)
        private val MARQUE_SAISON = Regex(
            """\s+(?:(?:saison|season)\s*\d+|\d+(?:st|nd|rd|th)\s+season|s\d+)\s*$""",
            RegexOption.IGNORE_CASE,
        )
        /** Jeton de langue dans un slug : `-vf-`, `-french-`, `-vostfr-` (ou en fin). */
        private val JETON_SLUG = Regex("""-(vostfr|vf|french)(?=-|\.html|$)""")
        private val NOMBRE_FINAL = Regex("""\s(\d+)\s*$""")
        private val TOTAL = Regex("""Trouv(?:&eacute;|é)\s+(\d+)\s+r""")
        private val BLOC = Regex("""buttons_\d+""")
        private val LIBELLE_EPISODE = Regex("""Episode\s+(\d+)""", RegexOption.IGNORE_CASE)
        private val TYPE = Regex("""new_player_(\w+)""")
        private val ID_NUMERIQUE = Regex("""\d{1,12}""")
        private val ID_ALNUM = Regex("""[A-Za-z0-9]{6,20}""")
        private val URL_SURE = Regex("""https://[A-Za-z0-9.-]+(?::\d+)?/[^\s"'<>]*""")
        private val HOTE = Regex("""^https://([^/:]+)""")
    }
}
