package fr.moovie.tv.data.sources

import fr.moovie.tv.core.sources.model.EmbedLink
import fr.moovie.tv.core.sources.model.PlayableStream
import fr.moovie.tv.core.sources.port.AccessControlledHost
import fr.moovie.tv.core.sources.port.SourceExtractor

/**
 * Hébergeur qu'on sait **ne pas pouvoir lire** sans contourner un contrôle d'accès.
 *
 * Il revendique le domaine et rend toujours null, sans aucune requête réseau. Deux
 * raisons à cette forme, plutôt qu'à l'absence pure et simple d'extracteur :
 *
 * - la sonde affiche « échec » au lieu de « aucun extracteur », et « aucun
 *   extracteur » invite à en écrire un. La décision reste visible dans le code ;
 * - la raison est portée par l'instance ([raison]), à l'endroit où le prochain
 *   qui se demandera « pourquoi pas ? » va la chercher.
 *
 * Le contrat de [SourceExtractor] tient : sur une page qui n'est pas la sienne,
 * rien n'est renvoyé et rien n'est demandé. Et aucun renifleur n'est essayé
 * derrière lui ([AccessControlledHost]) : ce serait télécharger, jusqu'à
 * plusieurs fois, une page dont on sait qu'elle ne livre rien.
 */
class AccessGatedExtractor(
    override val hoster: String,
    private val domaine: Regex,
    /** Pourquoi cet hébergeur n'est pas lu. À relire avant de vouloir l'ajouter. */
    val raison: String,
) : SourceExtractor, AccessControlledHost {

    override fun canHandle(url: String): Boolean = domaine.containsMatchIn(url)

    override suspend fun extract(link: EmbedLink): PlayableStream? = null

    companion object {

        /**
         * filemoon.sx et ses miroirs, plateforme « Byse ».
         *
         * Constaté le 08/12/2026 sur des liens du relevé : la page d'embed est une
         * coquille SPA (`embed_coquille_spa.html`), sans JavaScript empaqueté ni
         * URL en clair. Le lecteur ne reçoit son flux qu'après un défi d'appareil
         * signé (`/api/videos/access/challenge`), une preuve de travail
         * (`pow_difficulty`) et un contrôle visuel à tuiles (`captcha/verify`). Ce
         * sont des contrôles d'accès destinés aux clients qui ne sont pas un
         * navigateur ; les résoudre à la place du lecteur relève du contournement,
         * ce que l'application ne fait pas. Rendu null.
         */
        val FILEMOON = AccessGatedExtractor(
            hoster = "filemoon",
            domaine = domaineHebergeur("filemoon"),
            raison = "Coquille SPA : flux derrière un défi d'appareil, une preuve de travail " +
                "et un captcha à tuiles. Contrôle d'accès, non contourné.",
        )

        /**
         * wishonly.site, plateforme StreamHG.
         *
         * Constaté le 08/12/2026 : pour un lien encore en ligne, la page répond
         * « Video embed restricted for this domain » (`embed_restreint.html`). C'est
         * une restriction par domaine d'origine, imposée côté hébergeur : ne pas
         * présenter un Referer qu'on ne possède pas pour la lever. Les autres liens
         * du même relevé répondent « File is no longer available » (`embed_expire.html`),
         * fichier supprimé ou expiré. Dans les deux cas, aucun flux à extraire. Rendu null.
         */
        val WISHONLY = AccessGatedExtractor(
            hoster = "wishonly",
            domaine = domaineHebergeur("wishonly"),
            raison = "Embed restreint à son domaine (Referer imposé par l'hébergeur), " +
                "ou fichier expiré. Restriction non contournée.",
        )

        /**
         * listeamed.net, plateforme VidGuard.
         *
         * Constaté le 09/12/2026 sur un lien du relevé : l'embed ne sert pas le lecteur
         * mais une page de redirection (`listeamed/defi_redirection.html`) qui ne
         * rejoint le lecteur qu'avec un jeton `js=` signé, délivré après un défi
         * exécuté par le navigateur. Rejouer ce défi serait un contournement de
         * contrôle d'accès, ce que l'application ne fait pas. Rendu null.
         */
        val LISTEAMED = AccessGatedExtractor(
            hoster = "listeamed",
            domaine = domaineHebergeur("listeamed"),
            raison = "Redirection vers un défi JavaScript (jeton js= signé) avant le lecteur. " +
                "Contrôle d'accès, non contourné.",
        )
    }
}
