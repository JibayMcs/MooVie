package fr.moovie.tv.core.sources.port

import fr.moovie.tv.core.sources.model.EmbedLink
import fr.moovie.tv.core.sources.model.PlayableStream

/**
 * Renifleur capable de travailler sur une page **déjà lue**.
 *
 * Plusieurs renifleurs s'enchaînent sur le même lien, et chacun demandait la page
 * d'embed pour son propre compte : jusqu'à trois téléchargements de la même page
 * par lien mort, multipliés par la longueur de la cascade. Un renifleur qui
 * implémente cette interface sépare la lecture ([firstHop]) de l'analyse
 * ([sniff]) : la résolution lit la page une fois et la passe à tous.
 *
 * La page partagée est le **premier saut**, redirections non suivies : c'est la
 * seule forme commune à tous. Un hébergeur à alias tournants fait rebondir le
 * client bien au-delà du plafond de redirections du client HTTP, si bien qu'une
 * lecture « redirections suivies » échouerait là où la marche manuelle aboutit.
 * À chaque renifleur de poursuivre depuis ce premier saut comme il l'entend.
 *
 * Contrat : [extract] reste équivalent à `firstHop` puis `sniff`.
 */
interface PageSniffer : SourceExtractor {

    /**
     * Première réponse de la page d'embed, **sans suivre** les redirections, ou
     * null si l'hôte ne répond pas. Tous les renifleurs d'une même résolution
     * doivent la demander de la même façon : elle n'est faite qu'une fois.
     */
    suspend fun firstHop(link: EmbedLink): HttpResponse?

    /** Résout à partir de [firstHop], sans redemander cette page-là. */
    suspend fun sniff(link: EmbedLink, firstHop: HttpResponse): PlayableStream?
}

/**
 * Hébergeur revendiqué mais délibérément non lu (contrôle d'accès, restriction
 * par domaine). La résolution n'essaie aucun renifleur derrière lui : ce serait
 * télécharger une page dont on sait déjà qu'elle ne livre rien, et chercher à y
 * lire un flux revient à contourner le contrôle qu'on a choisi de respecter.
 */
interface AccessControlledHost
