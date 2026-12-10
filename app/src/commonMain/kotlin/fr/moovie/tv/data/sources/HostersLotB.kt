package fr.moovie.tv.data.sources

import fr.moovie.tv.core.sources.port.HttpGateway
import fr.moovie.tv.core.sources.port.SourceExtractor
import fr.moovie.tv.data.sources.lotB.kaydendownAccessGate

/**
 * Lot B des extracteurs d'hébergeurs. Fichier réservé à une tâche parallèle :
 * chaque lot a le sien, pour que l'ajout d'un extracteur ne touche jamais
 * [ExtractorRegistry] (ni les deux autres lots).
 *
 * Verdicts du lot, relevés le 09/12/2026 (preuves : fixtures `jvmCommonTest/resources`,
 * tests `LotBHostersTest`, sonde `HosterUrlsProbeTest` avant/après) :
 *
 * - **vidoza** (b, mort) : embeds en 404 nginx pour tout identifiant (4 relevés) ;
 *   la racine affiche « Access restricted. The site is not currently open to visitors ».
 *   Aucun extracteur.
 * - **darkibox** (b, mort) : chaque embed est un 301 vers hydracker.com, qui répond
 *   410 « Fermeture définitive ». Aucun extracteur.
 * - **mivalyo** (b, mort) : nom de domaine inexistant (NXDOMAIN, deux résolveurs).
 *   Aucun extracteur.
 * - **dsvplay** (b, mort) : délégation DNS défaillante (SERVFAIL, deux résolveurs).
 *   Alias dood déjà reconnu par [DoodStreamExtractor] (`ds[2v]play`) : rien à ajouter,
 *   l'échec qu'on voit est celui d'un domaine qui ne répond plus.
 * - **minochinos** (b, mort) : l'embed redirige vers callistanise.com, qui répond
 *   « File is no longer available as it expired or has been deleted ». Le domaine
 *   minochinos.com répond 522. Aucun extracteur.
 * - **kaydendown** (c + b) : plateforme Byse, lecture derrière une preuve de travail
 *   (contrôle d'accès, non contourné) ; les codes relevés répondent « video record
 *   missing ». Revendiqué par [kaydendownAccessGate], qui rend null.
 *
 * Aucun des six ne rend de lien lisible : aucun extracteur (a) n'est écrit, faute de
 * flux vérifiable à lire.
 */
@Suppress("UNUSED_PARAMETER")
internal fun hostersLotB(http: HttpGateway): List<SourceExtractor> = listOf(
    kaydendownAccessGate(),
)
