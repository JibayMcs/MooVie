package fr.moovie.tv.data.sources

import fr.moovie.tv.core.sources.port.SourceProvider

/**
 * Liste des catalogues de sources. L'orchestration (chargement progressif,
 * timeout, fusion) est faite par l'appelant (DetailsViewModel) pour un
 * affichage en streaming.
 *
 * Commun depuis que les sept catalogues passent tous par le port `HttpGateway` :
 * plus aucun ne prend un `OkHttpClient` en direct, plus rien ne le cloue à la JVM.
 */
object ProviderRegistry {
    val all: List<SourceProvider> = listOf(
        // En tête : un master HLS dont VF et VO sont deux pistes audio, émises
        // comme deux liens (voir PurStreamProvider), et surtout le seul
        // catalogue dont l'**épisode** se vérifie : le chemin du master porte
        // l'id TMDB, la saison et l'épisode (`/tv/31917/S07/E05/`), contrôlés
        // par `confirms`.
        //
        // SwiftFlow était devant. Ses fichiers sont nommés par saison et
        // épisode, mais rien ne garantit leur contenu : sur Pretty Little Liars
        // S7, `S07-E04.mp4` contient l'épisode 5, `S07-E05.mp4` l'épisode 6
        // (vérifié image par image contre PurStream et frembed, 01/12/2026).
        // Joué en premier, il coinçait l'utilisateur un épisode trop loin.
        PurStreamProvider(ExtractorRegistry.gateway),
        // Rend le fichier lui-même plutôt qu'un embed à désobfusquer : rien à
        // casser au prochain changement de format, d'où sa place juste après.
        SwiftFlowProvider(ExtractorRegistry.gateway),
        // MP4 directs, indexés par id TMDB : VF le plus souvent, d'autres langues
        // admises si l'API les déclare. Rien à désobfusquer.
        NakiosProvider(ExtractorRegistry.gateway),
        FstreamProvider(ExtractorRegistry.gateway),
        AnimeSamaProvider(ExtractorRegistry.gateway),
        // Dramas asiatiques en VOSTFR (ajouté le 09/12/2026) : la langue est lue
        // dans l'adresse de chaque épisode, jamais devinée. Il ne s'interroge que
        // pour une langue originale asiatique : aucune requête pour le reste.
        VoirDramaProvider(ExtractorRegistry.gateway),
        // coflix avait été **retiré** le 24/08/2026, et pas parce qu'il était mal
        // écrit : coflix.trade s'est reconstruit sur coflix.esq, en WordPress,
        // derrière un compte et un Turnstile Cloudflare. Mesuré — `suggest.php`
        // rend une page d'erreur WordPress, et une fiche de film servie à un
        // visiteur anonyme ne contient **aucun lien d'hébergeur** : ni iframe
        // exploitable, ni `showVideo`, ni base64. Seul un JWT `cfPlayerToken`
        // (`uid:0, vip:false`, trente minutes) et une bannière « Devenir VIP ».
        //
        // Le garder aurait produit un catalogue qui rend une liste vide sur
        // chaque appareil, en coûtant une requête et son délai d'attente à
        // chaque ouverture de fiche — la panne muette que ce projet documente
        // déjà pour wiflix, mais livrée volontairement.
        CinestreamProvider(ExtractorRegistry.gateway),
        FrembedProvider(ExtractorRegistry.gateway),
        // Revenu le 23/10/2026 sur coflix.esq, liens servis sans compte. Après
        // frembed, indexé par id TMDB : coflix cherche par titre exact.
        CoflixProvider(ExtractorRegistry.gateway),
        // Après les catalogues déjà éprouvés : wiflix couvre moins de titres
        // (il refuse ceux dont la date de sortie ne correspond pas à TMDB) mais
        // apporte des hébergeurs que personne d'autre ne sert.
        WiflixProvider(ExtractorRegistry.gateway),
        // API d'embed francophone indexée par id IMDb (ajoutée le 09/12/2026) :
        // VF par déclaration du site, fonds modeste (une centaine de séries). Après
        // les catalogues éprouvés, faute de recul sur sa tenue dans le temps.
        FrVideoSrcProvider(ExtractorRegistry.gateway),
        // Deux catalogues d'animés de redondance (ajoutés le 21/12/2026), après
        // les catalogues éprouvés faute de recul. Tous deux cherchent par titre,
        // confirment par titre + année (+ saison pour le premier), séparent VF
        // et VOSTFR par double déclaration du site, et ne rendent que les
        // hébergeurs qu'un extracteur existant lit : aucun extracteur ajouté.
        //  - vostfree : une fiche par saison et par langue ; ses hébergeurs
        //    propres (vudeo, opvid) sont morts, il apporte surtout de l'uqload.
        //  - adkami : n'a de lecteurs que sur les œuvres non licenciées en France,
        //    la longue traîne que les autres n'indexent pas.
        // Deux à quatre requêtes chacun, en parallèle des autres et sous le même
        // plafond de temps par catalogue que DetailsViewModel applique à tous.
        VostfreeProvider(ExtractorRegistry.gateway),
        AdkamiProvider(ExtractorRegistry.gateway),
        // vidapi **retiré le 01/12/2026**, définitivement : l'API
        // `streamdata.vaplayer.ru` ne rend plus `stream_urls` (19/11/2026) mais
        // des `cast_urls`, des liens `remoteconsultinggroup.site/...` que
        // Cloudflare refuse en 403 sans navigateur, quels que soient User-Agent
        // et Referer (vérifié au curl). Le garder aurait produit un catalogue
        // muet sur chaque appareil, au prix d'une requête par ouverture de fiche.
        // La classe VidapiProvider reste, avec ses tests, au cas où le format
        // reviendrait.
        //
        // Seul catalogue dédié à la VO depuis : vixsrc, indexé par id TMDB, sans
        // jeton ni Turnstile ; la VO y est la piste audio dans la langue
        // originale TMDB (PurStream et Nakios en servent aussi).
        VixsrcProvider(ExtractorRegistry.gateway),
        // Essayés le 09/12/2026 depuis une connexion ordinaire, et **écartés** :
        //  - cpasmal : recherche derrière un défi Cloudflare (403 « Just a
        //    moment »), et chaque lecteur derrière un Turnstile. Contrôle
        //    d'accès, non contourné.
        //  - kisskh : catalogue ouvert, mais flux et sous-titres en 403 sans un
        //    jeton `kkey` calculé par le script du site à partir de champs
        //    d'empreinte du navigateur. Le fabriquer serait usurper un client.
        //  - 1jour1film : répond de nouveau (plus de 403 à l'empreinte TLS), mais
        //    ses lecteurs propres sont sur la plateforme Byse (preuve de travail,
        //    voir AccessGatedExtractor) et le reste sont des agrégateurs d'embed
        //    tiers indexés par id TMDB. Rien de jouable qui lui appartienne.
        //  - darkiworld : fermé (redirection vers une page 410), et il exigeait
        //    déjà un compte et un Turnstile.
        //  - france.tv : flux sous DRM, hors de portée sans les casser.
    )
}
