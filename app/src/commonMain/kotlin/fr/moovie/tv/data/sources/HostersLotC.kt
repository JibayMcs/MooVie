package fr.moovie.tv.data.sources

import fr.moovie.tv.core.sources.port.HttpGateway
import fr.moovie.tv.core.sources.port.SourceExtractor
import fr.moovie.tv.data.sources.lotC.EmbedOriginExtractor
import fr.moovie.tv.data.sources.lotC.controlesAccesLotC

/**
 * Lot C des extracteurs d'hébergeurs. Fichier réservé à une tâche parallèle :
 * chaque lot a le sien, pour que l'ajout d'un extracteur ne touche jamais
 * [ExtractorRegistry] (ni les deux autres lots).
 *
 * Contenu (relevé du 09/12/2026) :
 * - [EmbedOriginExtractor] : flux lisible, sans contrôle d'accès.
 * - [controlesAccesLotC] : bysebuho, revendiqué et rendu null. turboembed (turbovio)
 *   n'est pas revendiqué : non tranché au 09/12/2026.
 *
 * Restent hors de ce fichier, par décision :
 * - lecteurs coflix `coflix.upn.one`, `neocine.embedseek.com`, `mhd.seekplayer.me` :
 *   gérés par [CoflixPlayerExtractor] (en place), qui revendique les trois.
 * - vidmoly : [VidmolyExtractor] (en place).
 * - emmmmbed : volontairement non revendiqué, voir `ControlesAccesLotC`.
 */
internal fun hostersLotC(http: HttpGateway): List<SourceExtractor> =
    listOf<SourceExtractor>(EmbedOriginExtractor(http)) + controlesAccesLotC()
