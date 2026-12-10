package fr.moovie.tv.data.sources

import fr.moovie.tv.core.sources.model.EmbedLink
import fr.moovie.tv.core.sources.model.MediaRef
import fr.moovie.tv.core.sources.port.HttpGateway
import fr.moovie.tv.core.sources.port.SourceProvider

/**
 * Provider wiflix - films et séries, indexés par ID TMDB, VF et VOSTFR.
 *
 * ## État au 09/12/2026 : liste vide, volontairement
 *
 * wiflix est derrière un bouclier anti-bot qui juge sur l'adresse IP : depuis une IP
 * ordinaire, toute requête répond une phrase de refus, quels que soient les en-têtes.
 * L'API publique d'origine répond 403, aucun chemin direct n'a été trouvé.
 *
 * Les seuls chemins connus qui exposent wiflix passent par un relais tiers, et
 * Moo-vie ne dépend d'aucune infrastructure de ce type, ni directement ni via un
 * relais. Ce provider ne fait donc aucune requête et rend une liste vide. Il reste
 * inscrit au registre, pour qu'un chemin direct vers l'origine puisse le remettre en
 * service sans toucher au reste.
 */
class WiflixProvider(@Suppress("unused") private val http: HttpGateway) : SourceProvider {

    override val name = "wiflix"

    override suspend fun sourcesFor(media: MediaRef): List<EmbedLink> = emptyList()
}
