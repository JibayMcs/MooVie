package fr.moovie.tv.data.sources.lotC

import fr.moovie.tv.core.sources.port.SourceExtractor
import fr.moovie.tv.data.sources.AccessGatedExtractor
import fr.moovie.tv.data.sources.domaineHebergeur

/**
 * Hébergeurs du lot C qu'on sait ne pas pouvoir lire sans contourner un contrôle
 * d'accès, ou dont le flux n'est pas atteignable. Revendiqués pour que la sonde les
 * classe en « échec documenté », rendus null sans requête (voir [AccessGatedExtractor]).
 *
 * - **bysebuho** (`bysebuho.com/e/<code>`, plateforme Byse) : la page `/e/` n'est
 *   qu'une coquille SPA (relevé du 09/12/2026). Le bundle charge `pow-*.js`, qui
 *   appelle `/api/videos/access/challenge` (défi d'appareil), puis `/attest`
 *   (attestation signée par une clé ECDSA P-256, empreinte stockée en IndexedDB).
 *   Contrôle d'accès, non contourné.
 *
 * - **turbovio** (`turboembed.com/<code>`, lecteur de neocine, mhd et coflix) : **non
 *   revendiqué, non tranché au 09/12/2026**. Le flux n'est pas atteint, mais rien ne
 *   prouve un contrôle d'accès : un jeton reconstitué depuis le script n'a ni ouvert
 *   le flux ni été réfuté. Ne pas bloquer sur une présomption, donc aucun extracteur.
 *   Ce qui le tranchera : un lien `pv` d'une page hôte réelle, ou une réponse `s`
 *   qui contient une URL de flux.
 *
 * **emmmmbed** n'est volontairement **pas** revendiqué ici : `CoflixProviderTest`
 * exige qu'aucun de ses liens ne soit retenu par le catalogue. Sa page d'embed
 * (`emmmmbed.com/embed/<code>`) affiche « Vérification de sécurité » avec Cloudflare
 * Turnstile (relevé du 09/12/2026) : contrôle d'accès, non contourné. Il reste donc
 * « aucun extracteur », comme les autres hôtes relevés en non lu.
 */
internal fun controlesAccesLotC(): List<SourceExtractor> = listOf(
    AccessGatedExtractor(
        hoster = "bysebuho",
        domaine = domaineHebergeur("bysebuho"),
        raison = "Plateforme Byse : coquille SPA, flux derrière un défi d'appareil et une " +
            "attestation signée par clé. Contrôle d'accès, non contourné.",
    ),
)
