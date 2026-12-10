package fr.moovie.tv.data.sources

import fr.moovie.tv.core.sources.port.HttpGateway
import fr.moovie.tv.core.sources.port.SourceExtractor

/**
 * Lot A des extracteurs d'hébergeurs. Fichier réservé à une tâche parallèle :
 * chaque lot a le sien, pour que l'ajout d'un extracteur ne touche jamais
 * [ExtractorRegistry] (ni les deux autres lots).
 *
 * Verdicts du 09/12/2026 (a = flux lisible prouvé, b = hébergeur mort, c = contrôle
 * d'accès non contourné). Aucun de ces hébergeurs ne donne de flux lisible, et **aucun
 * n'est revendiqué** par ce lot : un verdict non prouvé ne doit pas bloquer un lien
 * qu'un extracteur pourrait lire.
 *
 *  - waaw / hqq / netu : **c**. Le lecteur n'est initialisé qu'après un défi hCaptcha
 *    invisible (`hcaptcha_submit` → `player_init`). L'unique `.m3u8` de la page est
 *    dans un bloc commenté (gabarit 2018), donc un leurre à ne jamais lire.
 *    Fixture : `resources/waaw/gate_hcaptcha.html`. Liens servis : 0 (avant et après).
 *    **Pas d'extracteur, volontairement.** Revendiquer ces domaines, même pour rendre null,
 *    les ferait proposer comme sources qui échouent. netu l'a déjà montré : proposé en
 *    permanence, jamais jouable (voir `UNSUPPORTED_HOSTERS`).
 *  - younetu : **non tranché au 09/12/2026**. La page ne contient aucun `sources` ni
 *    `.m3u8` en clair, et charge des scripts distants dont les hôtes sont masqués en
 *    base64 (`atob`). Fixture : `resources/younetu/loader_atob.html`. Liens servis : 0.
 *    Pas d'extracteur ici ; `PackedM3u8Extractor` le revendique déjà, et c'est lui qui
 *    le teste.
 *  - uptostream : **non tranché au 09/12/2026**. Racine et route `/iframe/` répondent
 *    522 (origine injoignable, Cloudflare) à la mesure du 09/12/2026. À reconfirmer.
 *    Pas d'extracteur.
 *  - vidhideplus : **non tranché au 09/12/2026**. 522 sur la racine. Pas d'extracteur.
 *  - vidhide.com : **non tranché au 09/12/2026**. Site vivant (page « EarnVids ») mais
 *    aucun lien réel pour vérifier la route embed. Pas d'extracteur.
 *  - upvid : **non tranché au 09/12/2026**. upvid.cc redirige vers ww17.upvid.cc, qui
 *    répond une page de consentement sans lecteur pour un identifiant inventé.
 *    Pas d'extracteur.
 *
 * [HostersLotATest] verrouille qu'aucun extracteur de ce lot ne revendique ces hôtes.
 */
@Suppress("UNUSED_PARAMETER")
internal fun hostersLotA(http: HttpGateway): List<SourceExtractor> = emptyList()
