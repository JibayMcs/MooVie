package fr.moovie.tv.data.sources

import fr.moovie.tv.core.sources.model.EmbedLink
import fr.moovie.tv.core.sources.model.PlayableStream
import fr.moovie.tv.core.sources.model.StreamFormat
import fr.moovie.tv.core.sources.port.HttpGateway
import fr.moovie.tv.core.sources.port.HttpRequest
import fr.moovie.tv.core.sources.port.HttpResponse
import fr.moovie.tv.core.sources.port.PageSniffer

/**
 * Renifleur générique : page d'embed dont le script, empaqueté au packer
 * JavaScript classique (`eval(function(p,a,c,k,e,d)…)`), contient une URL HLS.
 *
 * Il ne revendique que les hébergeurs de [CLAIMED] (déjà vérifiés comme
 * résolus par ce moule : ils n'ont plus à être classés « aucun extracteur »),
 * et reste le dernier recours pour tout autre domaine.
 *
 * Raison d'être : une grande partie des hébergeurs FR partagent le même moule
 * - `/v/{id}` ou `/e/{id}`, un `jwplayer(...).setup({sources:[{file:"…m3u8"}]})`
 * empaqueté - et se contentent de changer de domaine. Constaté sur un seul
 * échantillon de 10 films : `minochinos.com`, `vidmoly.net` et `dingtezuni.com`,
 * ce dernier redirigeant vers `callistanise.com`. Les nommer un par un revient à
 * publier une release à chaque rotation ; reconnaître la *forme* de la page les
 * couvre tous, y compris ceux qui n'existent pas encore.
 *
 * Le prix est une requête HTTP sur des liens qui, sans lui, seraient perdus de
 * toute façon. Il renvoie null sans effet de bord quand la page n'a pas cette
 * forme, ce qui le rend sûr à enchaîner. Derrière un autre renifleur, il ne
 * paie même pas cette requête : il analyse la page déjà lue ([PageSniffer]).
 *
 * Les leurres restent écartés : [PackedJs.findM3u8] refuse le flux de leurre
 * qu'une page d'embed laisse en clair quand le vrai décodage échoue.
 */
class PackedM3u8Extractor(private val http: HttpGateway) : PageSniffer {

    override val hoster = "packed"

    /**
     * Déclare explicitement les hébergeurs connus de ce moule, sans changer leur
     * extraction. Enregistré **après** tous les extracteurs spécifiques, il ne
     * préempte rien.
     */
    override fun canHandle(url: String): Boolean = CLAIMED.containsMatchIn(url)

    override suspend fun extract(link: EmbedLink): PlayableStream? {
        val resp = http.fetch(request(link.url, followRedirects = true)) ?: return null
        return fromPage(link, resp)
    }

    /** Mêmes en-têtes que le premier saut de VOE : une seule lecture sert aux deux. */
    override suspend fun firstHop(link: EmbedLink): HttpResponse? =
        http.fetch(request(link.url, followRedirects = false))

    /**
     * Depuis un premier saut déjà lu : une page est analysée telle quelle, une
     * redirection est suivie (c'est une autre URL, pas la même page relue).
     */
    override suspend fun sniff(link: EmbedLink, firstHop: HttpResponse): PlayableStream? {
        val page = if (firstHop.isRedirect) {
            val cible = firstHop.header("Location")?.let { resoudreRelatif(firstHop.url, it) } ?: return null
            http.fetch(request(cible, followRedirects = true, referer = link.url)) ?: return null
        } else {
            firstHop
        }
        return fromPage(link, page)
    }

    private fun fromPage(link: EmbedLink, resp: HttpResponse): PlayableStream? {
        if (!resp.isSuccessful) return null
        val origin = originOf(link.url, link.url)

        val m3u8 = PackedJs.findM3u8(resp.body ?: return null, link.url) ?: return null

        // L'origine réellement servie peut différer de celle demandée : ces
        // hébergeurs redirigent d'un alias à l'autre (dingtezuni → callistanise)
        // et le CDN vérifie un Referer cohérent avec elle.
        val served = originOf(resp.url, origin)

        return PlayableStream(
            url = m3u8,
            format = StreamFormat.HLS,
            headers = mapOf("Referer" to "$served/", "User-Agent" to Ua.BROWSER),
            language = link.language,
        )
    }

    private fun request(url: String, followRedirects: Boolean, referer: String = url) = HttpRequest(
        url = url,
        headers = mapOf(
            "User-Agent" to Ua.BROWSER,
            "Referer" to originOf(referer, referer) + "/",
            "Accept" to "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8",
        ),
        followRedirects = followRedirects,
    )

    companion object {
        /**
         * Hébergeurs vus résolus par le reniflage (échantillon wiflix/coflix).
         *
         * **younetu** : sa page ne porte aucune URL vivante en clair. Le seul
         * `.m3u8` lisible est dans un bloc commenté (jeton de 2020, hôte disparu),
         * que [PackedJs.findM3u8] ignore désormais ; le flux réel est construit à
         * l'exécution par un décodeur maison (tableau `agla`, `eval(… .splice …)`)
         * qu'on ne reproduit pas. Le reniflage rend donc null : c'est volontaire,
         * et « aucun extracteur » vaut mieux qu'une URL morte « résolue ».
         */
        private val CLAIMED = Regex(
            """^https?://(?:[^/]*\.)?(?:hanerix|lplaygo|morencius|dr0pstream|superplayer)\.""",
            RegexOption.IGNORE_CASE,
        )
    }
}
