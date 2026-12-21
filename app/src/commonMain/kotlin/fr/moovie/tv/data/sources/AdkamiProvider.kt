package fr.moovie.tv.data.sources

import com.fleeksoft.ksoup.Ksoup
import fr.moovie.tv.core.sources.model.EmbedLink
import fr.moovie.tv.core.sources.model.MediaRef
import fr.moovie.tv.core.sources.port.HttpGateway
import fr.moovie.tv.core.sources.port.SourceProvider
import fr.moovie.tv.core.sources.port.getBody
import fr.moovie.tv.shared.dispatcherEs
import io.ktor.http.encodeURLParameter
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext

/**
 * Catalogue d'animés adkami.
 *
 * ### Flux de résolution (relevé sur le site le 21/12/2026)
 *
 * 1. Recherche : `GET /video?search=<titre>`, 200 sans défi ni cookie. Chaque
 *    résultat (`div.video-item-list`) donne un lien `/anime/<id>` (ou
 *    `/serie/`, `/manga/`, ignorés), le nom romaji (`span.title`) et l'année de
 *    première diffusion (« Première parution en AAAA »). La recherche couvre
 *    aussi les titres alternatifs (français, anglais), en texte approché : elle
 *    rend des voisins.
 * 2. **Une fiche = toute l'œuvre**, toutes saisons et langues confondues :
 *    `GET /anime/<id>`. Elle porte les titres alternatifs
 *    (`itemprop="alternateName"`, séparés par « / ») et la liste des épisodes
 *    (`div.ul-episodes`), un lien par épisode et par langue :
 *    `/anime/<id>/<numéro>/<nature>/<langue>/<saison>/`, libellé
 *    « Episode 007 vostfr ». Nature : 1 épisode, 2 OAV, 3 film, 4 spécial,
 *    6 opening, 7 ending, 8 PV. Langue : 1 vf, 2 vostfr, 4 raw, 5 vosta.
 * 3. La page d'épisode porte un bloc par lecteur
 *    (`div.video-iframe[data-url][data-name]`). L'URL y est masquée derrière un
 *    faux préfixe `youtube.com/embed/` : base64, puis chaque octet passé par
 *    `(175 xor o) - clé[i]`, avec une clé fixe lue dans le script du site
 *    (`main.min.js`). Voir [decodeLecteur]. C'est une obfuscation servie à
 *    tous les visiteurs, pas un contrôle d'accès : ni compte, ni jeton, ni défi.
 *
 * ### Ce que le site sert vraiment
 *
 * Toute œuvre disponible sur une plateforme légale (Crunchyroll, ADN, Netflix,
 * Disney+, Prime Video…) ne porte **que** des liens de redirection vers elle
 * (`a.lecteur-redirection`), aucun lecteur. C'est le cas de toutes les séries
 * populaires relevées. Les lecteurs n'apparaissent que sur les œuvres non
 * licenciées (titres anciens ou confidentiels, animation chinoise) et sur
 * certains OAV, spéciaux et films. Une page sans lecteur rend une liste vide :
 * c'est le comportement attendu, pas une panne.
 *
 * ### La langue
 *
 * Déclarée deux fois pour chaque épisode : le code de langue de l'URL et le
 * mot du libellé (« vf », « vostfr »). On exige qu'ils concordent, puis que le
 * titre de la page d'épisode (`h1`) redise la même langue et le même numéro.
 * Seules VF et VOSTFR sont rendues : « raw » et « vosta » (sous-titres
 * anglais) ne correspondent à aucune étiquette de l'application.
 *
 * ### La numérotation
 *
 * Les saisons du site suivent celles de TMDB sur les cas relevés, mais leurs
 * numéros d'épisodes ne suivent pas tous la même règle : certaines fiches
 * repartent de 1 à chaque saison, d'autres continuent en absolu (la saison 2
 * d'une série commence à 25). TMDB numérote chaque saison de 1 à n (commit
 * 68e8cda). Voir [numeroCible] : relatif si la saison du site commence à 1,
 * absolu seulement si elle prolonge **exactement** la précédente, rien sinon.
 */
class AdkamiProvider(private val http: HttpGateway) : SourceProvider {

    override val name = "adkami"

    // adkami n'expose pas l'identifiant TMDB : le titre se confirme par
    // titre (principal ou alternatif) + année.

    override suspend fun sourcesFor(media: MediaRef): List<EmbedLink> = withContext(dispatcherEs) {
        // Les spéciaux TMDB (saison 0) ne se rapprochent de rien de sûr : le
        // site les range par nature (OAV, spécial), sans correspondance de numéro.
        if (media is MediaRef.Episode && (media.season < 1 || media.episode < 1)) {
            return@withContext emptyList()
        }
        val vise = AnimeSamaProvider.normalise(media.title)
        val anneeTitre = media.year?.trim()?.take(4)?.toIntOrNull()
        if (vise.isEmpty() || anneeTitre == null) return@withContext emptyList()

        val base = DomainBook.base(http, name, BASE)
        val q = media.title.encodeURLParameter(spaceToPlus = true)
        val recherche = get("$base/video?search=$q", referer = "$base/") ?: return@withContext emptyList()
        val candidats = parseSearch(recherche, base)
            .filter { anneeCompatible(it.annee, anneeTitre) }
            .take(MAX_CANDIDATS)
        if (candidats.isEmpty()) return@withContext emptyList()

        // Chaque candidat se confirme sur sa fiche (titres alternatifs) ; la
        // fiche sert ensuite telle quelle, elle porte la liste des épisodes.
        val confirmes = coroutineScope {
            candidats.map { r ->
                async {
                    val fiche = get("$base/anime/${r.id}", referer = "$base/") ?: return@async null
                    if (titreConfirme(vise, r.nom, fiche)) r to fiche else null
                }
            }.awaitAll().filterNotNull()
        }
        // Deux fiches pour le même titre et la même année : on ne choisit pas.
        val (resultat, fiche) = confirmes.singleOrNull() ?: return@withContext emptyList()

        val cibles = choisirEntrees(parseEpisodes(fiche, resultat.id), media)
        coroutineScope {
            cibles.map { entree ->
                async {
                    val url = "$base${entree.chemin(resultat.id)}"
                    val page = get(url, referer = "$base/anime/${resultat.id}") ?: return@async emptyList()
                    liensDEpisode(page, entree)
                }
            }.awaitAll().flatten().distinctBy { it.url }
        }
    }

    private suspend fun get(url: String, referer: String): String? =
        http.getBody(url, mapOf("User-Agent" to Ua.BROWSER, "Referer" to referer))

    companion object {
        const val BASE = "https://www.adkami.com"

        /**
         * Candidats de recherche examinés au plus (une requête de fiche
         * chacun). La recherche est approchée ; au-delà, le bon titre n'y est
         * de toute façon pas en tête.
         */
        private const val MAX_CANDIDATS = 3

        /** Un résultat de recherche de nature « anime ». */
        internal data class Resultat(val id: String, val nom: String, val annee: Int?)

        /**
         * Les résultats « anime » d'une page de recherche.
         *
         * Les liens `/serie/` (prises de vues réelles) et `/manga/` (scans) sont
         * ignorés, comme ceux d'un autre sous-domaine que celui de [base].
         */
        internal fun parseSearch(html: String, base: String = BASE): List<Resultat> {
            val hote = HOTE.find(base)?.groupValues?.get(1)?.lowercase() ?: return emptyList()
            val doc = Ksoup.parse(html)
            return doc.select("div.video-item-list").mapNotNull { el ->
                val lien = el.selectFirst("span.top a[href]") ?: return@mapNotNull null
                val m = LIEN_FICHE.matchEntire(lien.attr("href").trim()) ?: return@mapNotNull null
                if (m.groupValues[1].lowercase() != hote) return@mapNotNull null
                val nom = el.selectFirst("span.title")?.text()?.trim().orEmpty()
                if (nom.isEmpty()) return@mapNotNull null
                val annee = el.selectFirst("span.info")?.text()
                    ?.let { PARUTION.find(it)?.groupValues?.get(1)?.toIntOrNull() }
                Resultat(m.groupValues[2], nom, annee)
            }.distinctBy { it.id }
        }

        /**
         * L'année de première diffusion du site contre celle de TMDB, à un an
         * près (fuseaux, diffusion de fin décembre). Sans année, rien n'est
         * confirmé.
         */
        internal fun anneeCompatible(annee: Int?, anneeTitre: Int): Boolean =
            annee != null && annee in (anneeTitre - 1)..(anneeTitre + 1)

        /** Les titres alternatifs d'une fiche (`alternateName`, séparés par « / »). */
        internal fun titresAlternatifs(fiche: String): List<String> {
            val doc = Ksoup.parse(fiche)
            val brut = doc.selectFirst("[itemprop=alternateName]")?.text().orEmpty()
            return brut.split(" / ").map { it.trim() }.filter { it.isNotEmpty() }
        }

        /**
         * Vrai si le titre visé ([vise], déjà normalisé) égale exactement le nom
         * principal ou l'un des titres alternatifs de la fiche. La recherche du
         * site est approchée : « L'Attaque des Titans » y rend aussi une série
         * dérivée dont un titre alternatif *commence* comme lui.
         */
        internal fun titreConfirme(vise: String, nom: String, fiche: String): Boolean =
            (listOf(nom) + titresAlternatifs(fiche)).any { AnimeSamaProvider.normalise(it) == vise }

        /**
         * Une entrée de la liste des épisodes d'une fiche.
         *
         * @param langue « VF » ou « VOSTFR » si le code de l'URL et le libellé
         *        concordent, null sinon (raw, vosta, désaccord).
         */
        internal data class Entree(
            val numero: Int,
            val nature: Int,
            val codeLangue: Int,
            val saison: Int,
            val langue: String?,
        ) {
            fun chemin(id: String) = "/anime/$id/$numero/$nature/$codeLangue/$saison/"
        }

        /**
         * La liste des épisodes de la fiche [id], lue dans `div.ul-episodes`
         * seulement : le reste de la page (derniers ajouts, suggestions) porte
         * d'autres liens de même forme.
         *
         * Une entrée n'est gardée que si son libellé redit le numéro et la
         * nature de l'URL. Le libellé « Episode 007 vostfr » de l'URL
         * `/7/1/2/1/` concorde ; un libellé illisible écarte l'entrée.
         */
        internal fun parseEpisodes(fiche: String, id: String): List<Entree> {
            val doc = Ksoup.parse(fiche)
            val liste = doc.selectFirst("div.ul-episodes") ?: return emptyList()
            val chemin = Regex("""/anime/${Regex.escape(id)}/(\d+)/(\d+)/(\d+)/(\d+)/?$""")
            return liste.select("a[href]").mapNotNull { a ->
                val m = chemin.find(a.attr("href").trim()) ?: return@mapNotNull null
                val (numero, nature, code, saison) = m.groupValues.drop(1).map { it.toInt() }
                val libelle = LIBELLE.matchEntire(a.text().trim()) ?: return@mapNotNull null
                if (libelle.groupValues[2].toInt() != numero) return@mapNotNull null
                if (NATURES[libelle.groupValues[1].lowercase()] != nature) return@mapNotNull null
                val mot = libelle.groupValues[3].lowercase()
                val langue = LANGUES[code]?.takeIf { it.first == mot }?.second
                Entree(numero, nature, code, saison, langue)
            }.distinct()
        }

        /**
         * Le numéro d'épisode du site pour l'épisode [episode] (relatif, TMDB)
         * de la saison [saison], ou null si la numérotation est incertaine.
         *
         * - Saison 1 : relatif et absolu coïncident.
         * - Saison suivante qui commence à 1 : numérotation relative.
         * - Saison suivante qui commence juste après le dernier numéro de la
         *   précédente : numérotation absolue, décalée d'autant.
         * - Autre chose (trou, recouvrement, saison précédente absente) : on ne
         *   devine pas, un épisode décalé est pire qu'aucun.
         *
         * Les bornes se lisent sur **toutes** les langues réunies : une saison
         * dont l'épisode 1 n'existe qu'en VF commence quand même à 1.
         *
         * ### Risque connu
         *
         * Le site peut découper une saison autrement que TMDB (deux cours de 12
         * là où TMDB a une saison de 24) : « saison N du site = saison N de
         * TMDB » est alors faux et l'épisode visé peut être un autre.
         * [MediaRef] ne porte pas le nombre d'épisodes de la saison TMDB, il
         * n'y a donc rien à comparer. Garde-fou peu coûteux : un numéro demandé
         * qui dépasse le dernier épisode de la saison du site est refusé
         * (null), ce qui évite au moins le décalage silencieux d'une fin de
         * saison. Le cas d'un début de saison décalé reste non détecté.
         */
        internal fun numeroCible(entrees: List<Entree>, saison: Int, episode: Int): Int? {
            val parSaison = entrees.filter { it.nature == NATURE_EPISODE }
                .groupBy({ it.saison }, { it.numero })
            val numeros = parSaison[saison] ?: return null
            val debut = numeros.min()
            val cible = when {
                saison == 1 || debut == 1 -> episode
                else -> {
                    val precedente = parSaison[saison - 1] ?: return null
                    if (debut == precedente.max() + 1) debut + episode - 1 else return null
                }
            }
            return cible.takeIf { it <= numeros.max() }
        }

        /**
         * Les entrées à lire pour [media], au plus une par langue (VF, VOSTFR).
         *
         * Un film ne se lit que sur une fiche de film : aucune entrée de nature
         * « épisode » et un seul numéro de film. Une fiche de série qui range
         * ses films à côté de ses épisodes ne dit pas lequel est demandé.
         */
        internal fun choisirEntrees(entrees: List<Entree>, media: MediaRef): List<Entree> {
            val retenues = when (media) {
                is MediaRef.Episode -> {
                    val cible = numeroCible(entrees, media.season, media.episode) ?: return emptyList()
                    entrees.filter { it.nature == NATURE_EPISODE && it.saison == media.season && it.numero == cible }
                }
                is MediaRef.Movie -> {
                    if (entrees.any { it.nature == NATURE_EPISODE }) return emptyList()
                    val films = entrees.filter { it.nature == NATURE_FILM }
                    if (films.map { it.numero }.distinct().size != 1) return emptyList()
                    films
                }
            }
            return retenues.filter { it.langue != null }
                .groupBy { it.langue }
                .filterValues { it.size == 1 }
                .values.map { it.single() }
        }

        /**
         * Les liens d'embed d'une page d'épisode, étiquetés de la langue de
         * [entree].
         *
         * Le titre de la page (« Titre - Episode 7 vf », « … saison 2 ») doit
         * redire la nature, le numéro et la langue demandés ; sinon rien. Les
         * redirections vers les plateformes légales ne sont pas des lecteurs et
         * ne rendent rien.
         */
        internal fun liensDEpisode(html: String, entree: Entree): List<EmbedLink> {
            val langue = entree.langue ?: return emptyList()
            val doc = Ksoup.parse(html)
            val titre = doc.selectFirst("h1.title-header-video")?.text()?.trim().orEmpty()
            val m = TITRE_EPISODE.find(titre) ?: return emptyList()
            if (NATURES[m.groupValues[1].lowercase()] != entree.nature) return emptyList()
            if (m.groupValues[2].toIntOrNull() != entree.numero) return emptyList()
            m.groupValues[4].toIntOrNull()?.let { if (it != entree.saison) return emptyList() }
            if (LANGUES[entree.codeLangue]?.first != m.groupValues[3].lowercase()) return emptyList()

            return doc.select("div.video-iframe[data-url]").mapNotNull { el ->
                val url = decodeLecteur(el.attr("data-url"))?.let(::urlAbsolue) ?: return@mapNotNull null
                val hebergeur = hebergeurLu(url) ?: return@mapNotNull null
                EmbedLink(url = url, hoster = hebergeur, language = langue)
            }.distinctBy { it.url }
        }

        /**
         * L'URL réelle d'un lecteur, ou null.
         *
         * Reproduit la fonction du script du site : tout ce qui suit
         * `https://www.youtube.com/embed/` est du base64 ; chaque octet `o`
         * devient le caractère `(175 xor o) - clé[i]`, l'indice de clé
         * revenant à 0 après l'avant-dernier caractère de la clé (le script
         * teste `i > clé.length - 2`). Un caractère hors ASCII imprimable
         * signale une clé changée : null plutôt qu'une URL corrompue.
         */
        @OptIn(ExperimentalEncodingApi::class)
        internal fun decodeLecteur(dataUrl: String): String? {
            val charge = dataUrl.substringAfter(PREFIXE_MASQUE, missingDelimiterValue = "")
            if (charge.isEmpty()) return null
            val octets = runCatching { Base64.Default.decode(charge) }.getOrNull() ?: return null
            val sortie = StringBuilder(octets.size)
            var i = 0
            for (b in octets) {
                val c = (175 xor (b.toInt() and 0xFF)) - CLE[i].code
                if (c !in 0x20..0x7E) return null
                sortie.append(c.toChar())
                i = if (i > CLE.length - 2) 0 else i + 1
            }
            return sortie.toString()
        }

        /** `//hote/…` devient `https://hote/…` ; seul le https est rendu. */
        private fun urlAbsolue(url: String): String? {
            val u = if (url.startsWith("//")) "https:$url" else url
            return u.takeIf { URL_SURE.matches(it) }
        }

        /**
         * Le nom d'hébergeur d'une URL, s'il fait partie de ceux qu'on sait lire.
         *
         * Relevé du 21/12/2026 sur les lecteurs du site :
         * - lus : vidmoly (`vidmoly.net`, redirigé vers `vidmoly.biz`, script
         *   empaqueté avec m3u8), lulustream (redirigé vers `luplaylu.com`, idem),
         *   voe (page de redirection en script, suivie par l'extracteur), sibnet
         *   (403 depuis certaines connexions françaises, comme ailleurs) ;
         * - écartés : dood (`dood.li` redirige vers une page « Just a moment »,
         *   défi Cloudflare, non contourné), netu/hqq (défi hCaptcha), byse
         *   (`bysewihe.com`, plateforme à preuve de travail), streamtape et
         *   vidguard (`vembed.net`) sans extracteur, sendvid écarté par
         *   `UNSUPPORTED_HOSTERS`.
         *
         * sibnet se nomme d'après son domaine enregistrable : [hosterOf]
         * rendrait « video » (`video.sibnet.ru`), une étiquette écartée.
         */
        internal fun hebergeurLu(url: String): String? {
            val hote = HOTE.find(url)?.groupValues?.get(1)?.lowercase() ?: return null
            val nom = if (hote == "sibnet.ru" || hote.endsWith(".sibnet.ru")) "sibnet" else hosterOf(url)
            return nom.takeIf { it in HEBERGEURS_LUS }
        }

        private val HEBERGEURS_LUS = setOf("vidmoly", "lulustream", "voe", "sibnet")

        /** Clé du script du site (`main.min.js`, relevé du 21/12/2026). */
        private const val CLE = "ETEfazefzeaZa13MnZEe"
        private const val PREFIXE_MASQUE = "https://www.youtube.com/embed/"

        private const val NATURE_EPISODE = 1
        private const val NATURE_FILM = 3

        /** Mot du libellé → code de nature de l'URL (seules les natures lues). */
        private val NATURES = mapOf("episode" to NATURE_EPISODE, "film" to NATURE_FILM)

        /** Code de langue de l'URL → (mot du libellé, étiquette de l'application). */
        private val LANGUES = mapOf(1 to ("vf" to "VF"), 2 to ("vostfr" to "VOSTFR"))

        private val LIEN_FICHE = Regex("""^https?://([^/]+)/anime/(\d+)/?$""", RegexOption.IGNORE_CASE)
        private val PARUTION = Regex("""parution\s+en\s+(\d{4})""", RegexOption.IGNORE_CASE)
        private val LIBELLE = Regex("""^(\S+)\s+0*(\d+)\s+(\S+)$""")
        private val TITRE_EPISODE = Regex("""\s-\s(Episode|Film)\s+0*(\d+)\s+(vf|vostfr)(?:\s+saison\s+(\d+))?$""", RegexOption.IGNORE_CASE)
        private val URL_SURE = Regex("""https://[A-Za-z0-9.-]+(?::\d+)?/[^\s"'<>]*""")
        private val HOTE = Regex("""^https?://([^/:]+)""")
    }
}
