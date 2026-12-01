package fr.moovie.tv.ui.navigation

import fr.moovie.tv.core.sources.model.EmbedLink
import fr.moovie.tv.ui.catalog.CatalogSelection

/** Destinations de l'app. Étendre au fur et à mesure (recherche, catalogue…). */
sealed interface Screen {
    data object Home : Screen

    /**
     * Accueil de première installation : restaurer une sauvegarde, ou saisir la
     * clé TMDB. C'est la racine de la pile tant qu'aucune clé n'est enregistrée —
     * sans elle l'accueil n'a rien à afficher, et y déposer l'utilisateur ne lui
     * apprend ni ce qui manque ni ce qu'il peut déjà récupérer.
     */
    data object Onboarding : Screen
    data object Settings : Screen
    data object Search : Screen
    data object History : Screen

    /**
     * Découverte : des propositions bâties sur l'historique, en mains de cartes.
     *
     * Distincte du catalogue et de la recherche, et pour une raison précise :
     * les deux autres répondent à « je cherche quelque chose », celle-ci à « je
     * ne sais pas quoi regarder ». Ce ne sont pas les mêmes gestes, et les
     * mélanger obligerait à traverser un champ de saisie pour arriver à des
     * propositions qu'on n'a rien à formuler pour obtenir.
     */
    data object Discovery : Screen

    /**
     * La file des téléchargements. Écran de premier niveau, comme l'historique :
     * on y va pour savoir où en est une opération longue, pas pour régler quoi
     * que ce soit.
     */
    data object Downloads : Screen

    /**
     * Télécommande virtuelle. Atteinte depuis le téléphone uniquement — sur un
     * téléviseur, piloter le téléviseur depuis lui-même n'a aucun sens, et
     * l'icône qui y mène n'y est jamais affichée.
     */
    data object Remote : Screen

    /**
     * Parcours du catalogue TMDB par genre (distinct de la recherche par texte).
     *
     * [select] est le genre à ouvrir d'emblée. C'est ce que veut dire « en voir
     * plus » depuis une rangée épinglée : elle **vient** de ce genre, elle sait
     * donc exactement où renvoyer. Null pour une ouverture normale, qui reprend
     * le dernier genre parcouru — présélectionner au hasard reviendrait à
     * inventer une intention que personne n'a exprimée.
     */
    data class Catalog(val select: CatalogSelection? = null) : Screen

    /**
     * Filmographie d'une personne, ouverte depuis le casting d'une fiche.
     *
     * [name] voyage avec l'identifiant plutôt que d'être rechargé : il est déjà
     * connu de la fiche d'où l'on vient, et l'écran peut donc afficher son titre
     * avant même la réponse de TMDB — plutôt qu'un en-tête vide le temps d'un
     * aller-retour réseau.
     */
    data class Person(val personId: Int, val name: String) : Screen

    /**
     * Fiche d'un titre. Si [autoSources] est vrai (reprise depuis l'accueil),
     * le panneau des sources s'ouvre directement — sur [resumeSeason]/[resumeEpisode]
     * pour une série.
     */
    /**
     * Écran d'attente d'une diffusion : l'affiche et le titre pendant que le
     * téléviseur cherche une source, puis le lecteur.
     *
     * ## Pourquoi une destination à elle
     *
     * La diffusion passait par [Details] avec `autoSources`, ce qui marchait mais
     * montrait la fiche quelques secondes — et surtout **ne se relançait pas** :
     * deux diffusions du même titre produisent une destination égale au sens des
     * data class, donc aucune recomposition et aucune relance. Recaster le même
     * épisode ne faisait plus rien.
     *
     * @param launchId rend chaque diffusion distincte des précédentes. C'est ce
     *   qui règle le recast : sans lui, deux demandes identiques sont le même
     *   écran.
     * @param positionMs point de départ, transmis au lecteur sans passer par le
     *   magasin — voir [Player.startAtMs].
     */
    data class CastLaunch(
        val tmdbId: Int,
        val isTv: Boolean,
        val season: Int = 0,
        val episode: Int = 0,
        val title: String = "",
        val subtitle: String = "",
        val artwork: String = "",
        val positionMs: Long = 0,
        val launchId: Long = 0,
    ) : Screen

    data class Details(
        val tmdbId: Int,
        val isTv: Boolean,
        val autoSources: Boolean = false,
        val resumeSeason: Int = 0,
        val resumeEpisode: Int = 0,
    ) : Screen

    /**
     * Lecture d'un flux. [title]/[subtitle] ne servent qu'à l'affichage dans le
     * lecteur (« Film », « Série » + « S1 · E3 — Nom de l'épisode »).
     */
    data class Player(
        val streamUrl: String,
        val headers: Map<String, String> = emptyMap(),
        val mediaKey: String = "",
        val subtitles: Map<String, String> = emptyMap(),
        val title: String = "",
        val subtitle: String = "",
        /** Épisode à enchaîner en fin de lecture (0 = aucun : film ou fin de série). */
        val nextSeason: Int = 0,
        val nextEpisode: Int = 0,
        /** Affiche du titre, utilisée par l'écran de veille. */
        val posterUrl: String = "",
        /**
         * Position de départ imposée, en millisecondes. 0 = lire la reprise
         * dans le magasin, comme d'habitude.
         *
         * Existe pour la **diffusion depuis un téléphone**, où la position vient
         * d'un autre appareil et ne doit pas forcément être écrite ici : passer
         * par le magasin pour transmettre un point de départ liait la reprise à
         * la persistance, si bien qu'un téléviseur qui n'a pas le droit
         * d'enregistrer repartait du début.
         */
        val startAtMs: Long = 0,
        /**
         * Durée annoncée par TMDB, en minutes (0 = inconnue).
         *
         * Sert au garde-fou du lecteur : une source qui rend un flux bien plus
         * court que le média n'est pas le média. La cascade filtre déjà ce
         * qu'elle peut mesurer avant d'ouvrir, mais elle ne sait le faire que
         * sur du HLS — le lecteur, lui, connaît la durée quel que soit le format.
         */
        val expectedMinutes: Int = 0,
        /**
         * Le lien d'embed qui a produit ce flux, pour que le lecteur puisse
         * proposer le téléchargement.
         *
         * Le flux lui-même ne suffirait pas : son jeton expire en deux heures,
         * alors qu'un téléchargement dure plus longtemps et devra être
         * re-résolu. Vide quand la lecture vient d'un fichier local — il n'y a
         * alors plus rien à télécharger.
         */
        val sourceUrl: String = "",
        val hoster: String = "",
        val language: String = "",
        /**
         * Les autres sources de la même langue, avec la définition qu'on leur
         * connaît. Elles alimentent le menu « Qualité » : quand l'hébergeur
         * courant ne sert que du 480p et qu'un autre a du 1080p, il faut bien
         * que le lecteur sache que l'autre existe.
         *
         * Portées par la navigation plutôt que relues depuis un dépôt : le
         * lecteur ne connaît ni TMDB ni les catalogues, et c'est très bien
         * ainsi. Vide quand la lecture vient du disque.
         */
        val alternatives: List<AltSource> = emptyList(),
        /**
         * Toutes les sources connues du titre, toutes langues confondues : c'est
         * la modale « Changer de source » du lecteur. Vide hors streaming.
         */
        val sourceLinks: List<EmbedLink> = emptyList(),
        /** Hauteur mesurée par URL d'embed (zéro ou absente = inconnue). */
        val sourceHeights: Map<String, Int> = emptyMap(),
        /** URL d'embed dont la sonde a conclu qu'elle ne répond pas. */
        val sourceDead: Set<String> = emptySet(),
        /** Piste audio préférée du flux (ISO 639-1), voir `PlayableStream.audioLanguage`. Null = défaut. */
        val audioLanguage: String? = null,
    ) : Screen
}

/**
 * Une source de rechange, telle que le lecteur la voit : un lien d'embed, le nom
 * de qui le sert, et la hauteur d'image mesurée.
 *
 * [height] vaut zéro quand la source n'a pas encore été mesurée — elle est alors
 * proposée sans promesse de définition, ce qui reste plus utile que de la taire.
 */
data class AltSource(val url: String, val hoster: String, val height: Int = 0)
