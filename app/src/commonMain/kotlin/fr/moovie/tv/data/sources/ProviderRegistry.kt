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
        // Dernier : Movix agrège trois routes publiques (cpasmal, liens
        // communautaires, « Multi ») pour compléter les catalogues natifs, sans
        // jamais passer devant eux.
        MovixProvider(ExtractorRegistry.gateway),
    )
}
