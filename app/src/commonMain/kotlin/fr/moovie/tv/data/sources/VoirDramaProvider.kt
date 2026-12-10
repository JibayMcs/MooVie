package fr.moovie.tv.data.sources

import fr.moovie.tv.core.sources.model.EmbedLink
import fr.moovie.tv.core.sources.model.MediaRef
import fr.moovie.tv.core.sources.port.HttpGateway
import fr.moovie.tv.core.sources.port.HttpMethod
import fr.moovie.tv.core.sources.port.HttpRequest
import fr.moovie.tv.core.sources.port.SourceProvider
import fr.moovie.tv.core.sources.port.getBody
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * Provider voirdrama - dramas asiatiques **en VOSTFR**, interrogé directement.
 *
 * C'est le premier catalogue de la cascade dédié aux dramas : avant lui, un
 * drama coréen n'avait aucune source jouable en aucune langue (sonde de
 * redondance, 09/12/2026). Le site est un WordPress (thème Madara) qui répond
 * à une connexion ordinaire : ni défi Cloudflare, ni captcha, ni jeton.
 *
 * ### La chaîne
 *
 * ```
 * POST /wp-admin/admin-ajax.php  action=ajaxsearchpro_search  -> fiches candidates
 * GET  /drama/<slug>/                                         -> date de début, épisodes
 * GET  /drama/<slug>/<slug>-<NN>-vostfr/                      -> var thisChapterSources
 * ```
 *
 * ### Pourquoi la langue est sûre
 *
 * Elle n'est pas devinée : chaque épisode porte la sienne **dans son adresse**
 * (`goblin-01-vostfr`, plus rarement `-vf`). Un lien n'est émis qu'avec la
 * langue de la page dont il sort ; une page sans suffixe reconnu n'émet rien.
 *
 * ### Pourquoi le titre ne suffit pas
 *
 * La recherche fouille aussi les synopsis : « Goblin » rend « The Goblin » et
 * « Kiss Goblin ». Une fiche n'est retenue que si son titre normalisé est celui
 * demandé **et**, pour une première saison, si l'année de sa date de début est
 * celle du titre TMDB. Une saison suivante est une fiche à part chez voirdrama
 * (« Titre 2 ») : son titre doit porter le numéro de saison. Sans fiche
 * confirmée, liste vide : mieux vaut aucune source qu'un autre drama.
 *
 * ### Le filtre de langue d'origine
 *
 * Le catalogue ne contient que des productions asiatiques. Un titre dont la
 * langue originale TMDB est connue et n'en est pas une n'y figure pas : on ne
 * l'y cherche pas, ce qui épargne une requête à chaque fiche de film américain.
 */
class VoirDramaProvider(private val http: HttpGateway) : SourceProvider {

    override val name = "voirdrama"

    private val json = Json { ignoreUnknownKeys = true; isLenient = true }

    override suspend fun sourcesFor(media: MediaRef): List<EmbedLink> {
        if (media !is MediaRef.Episode) return emptyList()
        if (!couvre(media.originalLanguage)) return emptyList()
        val base = DomainBook.base(http, name, BASE)

        val requete = if (media.season > 1) "${media.title} ${media.season}" else media.title
        val recherche = http.fetch(
            HttpRequest(
                url = "$base/wp-admin/admin-ajax.php",
                method = HttpMethod.POST,
                headers = headers(base),
                form = mapOf(
                    "action" to "ajaxsearchpro_search",
                    "aspp" to requete,
                    "asid" to "7",
                    "asp_inst_id" to "7_1",
                    "options" to SEARCH_OPTIONS,
                ),
            ),
        )?.takeIf { it.isSuccessful }?.body ?: return emptyList()

        val candidats = resultatsDe(recherche)
            .filter { titreConfirme(it.titre, media) }
            .take(MAX_CANDIDATS)

        for (candidat in candidats) {
            val fiche = http.getBody(candidat.url, headers(base)) ?: continue
            if (media.season == 1 && !anneeConfirmee(fiche, media.year)) continue
            val listes = episodesDe(fiche)
            // Liste absente de la fiche (chargement différé du thème) : l'adresse
            // VOSTFR se forme comme le site la forme. Une liste présente sans cet
            // épisode, elle, fait foi : il n'existe pas.
            val episodes = if (listes.isEmpty()) {
                listOf(Episode(adresseEpisode(candidat.url, media.episode), media.episode, "VOSTFR"))
            } else {
                listes.filter { it.numero == media.episode }
            }
            if (episodes.isEmpty()) continue
            val liens = episodes.flatMap { ep ->
                val page = http.getBody(ep.url, headers(base)) ?: return@flatMap emptyList()
                liensDe(page, ep.langue)
            }
            if (liens.isNotEmpty()) return liens.distinctBy { it.url }
        }
        return emptyList()
    }

    private fun headers(base: String) = mapOf(
        "User-Agent" to Ua.BROWSER,
        "Referer" to "$base/",
        "Accept" to "text/html,application/xhtml+xml,*/*",
    )

    /** Liens d'embed de `var thisChapterSources`, dans la langue de la page. */
    internal fun liensDe(page: String, langue: String): List<EmbedLink> {
        val brut = SOURCES.find(page)?.groupValues?.get(1) ?: return emptyList()
        val objet = runCatching { json.parseToJsonElement(brut) as? JsonObject }.getOrNull()
            ?: return emptyList()
        return objet.values.mapNotNull { v ->
            val html = (v as? JsonPrimitive)?.content ?: return@mapNotNull null
            val src = IFRAME_SRC.find(html)?.groupValues?.get(1)?.trim() ?: return@mapNotNull null
            val url = if (src.startsWith("//")) "https:$src" else src
            if (!url.startsWith("https://") || !ExtractorRegistry.canResolve(url)) return@mapNotNull null
            EmbedLink(url = url, hoster = hosterDe(url), language = langue)
        }
    }

    internal data class Resultat(val url: String, val titre: String)

    internal data class Episode(val url: String, val numero: Int, val langue: String)

    companion object {
        const val BASE = "https://voirdrama.to"
        private const val MAX_CANDIDATS = 3

        /** Options du formulaire de recherche, celles que la page envoie elle-même. */
        private const val SEARCH_OPTIONS =
            "aspf[vf__1]=vf&asp_gen[]=excerpt&asp_gen[]=content&asp_gen[]=title" +
                "&filters_initial=1&filters_changed=0&qtranslate_lang=0&current_page_id=510"

        /**
         * Langues originales TMDB des productions du catalogue. `cn` est le code
         * que TMDB donne au cantonais, `zh` au mandarin.
         */
        private val LANGUES_COUVERTES = setOf("ko", "ja", "zh", "cn", "th", "vi", "tl", "id", "ms")

        /** Langue d'origine inconnue : on tente. Connue et hors catalogue : non. */
        internal fun couvre(originalLanguage: String?): Boolean {
            val code = originalLanguage?.trim()?.lowercase()?.take(2)?.takeIf { it.isNotEmpty() }
                ?: return true
            return code in LANGUES_COUVERTES
        }

        private val RESULTAT = Regex(
            """<a\s+class=["']asp_res_url["']\s+href=['"]([^'"]+)['"]\s*>\s*([^<]*?)\s*<""",
        )

        /** Fiches de la réponse de recherche, dans l'ordre. */
        internal fun resultatsDe(reponse: String): List<Resultat> {
            val html = reponse.substringAfter("___ASPSTART_HTML___", "")
                .substringBefore("___ASPEND_HTML___")
            return RESULTAT.findAll(html)
                .map { Resultat(it.groupValues[1], decodeEntites(it.groupValues[2]).trim()) }
                .filter { it.url.contains("/drama/") }
                .distinctBy { it.url }
                .toList()
        }

        /**
         * Le titre de la fiche est celui demandé ; pour une saison au-delà de la
         * première, il porte le numéro de saison (« Titre 2 », « Titre Saison 2 »).
         */
        internal fun titreConfirme(titreFiche: String, media: MediaRef.Episode): Boolean {
            val fiche = CoflixProvider.normalize(titreFiche)
            val titre = CoflixProvider.normalize(media.title)
            if (fiche.isEmpty() || titre.isEmpty()) return false
            if (media.season <= 1) return fiche == titre
            val s = media.season
            return fiche in setOf("$titre$s", "${titre}saison$s", "${titre}season$s")
        }

        private val DATE_DEBUT = Regex(
            """<h5>\s*Start date\s*</h5>\s*</div>\s*<div class="summary-content[^"]*">\s*([^<]+?)\s*<""",
            RegexOption.IGNORE_CASE,
        )

        /**
         * L'année de début de la fiche (« Dec 2, 2016 ») est celle du titre.
         * Année inconnue d'un côté ou de l'autre : on ne refuse pas sur elle, le
         * titre exact reste exigé.
         */
        internal fun anneeConfirmee(fiche: String, annee: String?): Boolean {
            val voulue = annee?.trim()?.take(4)?.takeIf { it.length == 4 } ?: return true
            val debut = DATE_DEBUT.find(fiche)?.groupValues?.get(1) ?: return true
            val lue = Regex("""(\d{4})""").find(debut)?.groupValues?.get(1) ?: return true
            return lue == voulue
        }

        private val EPISODE = Regex(
            """<li class="wp-manga-chapter[^"]*">\s*<a href="([^"]+)"""",
        )
        private val SUFFIXE = Regex("""-(\d{1,4})-(vostfr|vf)/?$""", RegexOption.IGNORE_CASE)

        /**
         * Épisodes listés sur la fiche, avec la langue que leur adresse déclare.
         * Une adresse sans suffixe de langue reconnu est ignorée.
         */
        internal fun episodesDe(fiche: String): List<Episode> =
            EPISODE.findAll(fiche).mapNotNull { m ->
                val url = m.groupValues[1]
                val s = SUFFIXE.find(url) ?: return@mapNotNull null
                val langue = if (s.groupValues[2].equals("vf", ignoreCase = true)) "VF" else "VOSTFR"
                Episode(url, s.groupValues[1].toInt(), langue)
            }.distinctBy { it.url }.toList()

        /** `…/drama/goblin/` et 1 -> `…/drama/goblin/goblin-01-vostfr/`. */
        internal fun adresseEpisode(fiche: String, episode: Int): String {
            val propre = fiche.trimEnd('/')
            val slug = propre.substringAfterLast('/')
            return "$propre/$slug-${episode.toString().padStart(2, '0')}-vostfr/"
        }

        private val SOURCES = Regex("""var\s+thisChapterSources\s*=\s*(\{[\s\S]*?\});""")
        private val IFRAME_SRC = Regex("""<iframe[^>]+src=["']([^"']+)["']""", RegexOption.IGNORE_CASE)

        /** `voembed.net` est un miroir de vidmoly : même fichier, même lecteur. */
        private fun hosterDe(url: String): String =
            hosterOf(url).let { if (it == "voembed") "vidmoly" else it }

        private fun decodeEntites(s: String): String = s
            .replace("&amp;", "&").replace("&#038;", "&").replace("&#039;", "'")
            .replace("&#8217;", "'").replace("&quot;", "\"").replace("&nbsp;", " ")
    }
}
