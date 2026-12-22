package fr.moovie.tv.core.sources.usecase

import fr.moovie.tv.core.sources.model.EmbedLink

/**
 * Clé de dédoublonnage d'une URL : schéma et hôte en minuscules, sans fragment
 * ni barre finale. Le chemin et la requête restent tels quels (ils portent
 * l'identifiant du lien et peuvent être sensibles à la casse).
 */
internal fun normalizedLinkUrl(url: String): String {
    val sansFragment = url.trim().substringBefore('#')
    val m = ORIGINE_ET_RESTE.find(sansFragment)
        ?: return sansFragment.trimEnd('/')
    val reste = m.groupValues[2]
    val chemin = reste.substringBefore('?').trimEnd('/')
    val requete = if ('?' in reste) "?" + reste.substringAfter('?') else ""
    return m.groupValues[1].lowercase() + chemin + requete
}

/** Compilé une fois : il l'était pour chaque lien, à chaque catalogue qui répondait. */
private val ORIGINE_ET_RESTE = Regex("^([A-Za-z][A-Za-z0-9+.-]*://[^/?]*)(.*)$")

/**
 * Retire les liens qui désignent la même URL (normalisée) en gardant le
 * premier : la liste doit arriver triée par priorité de catalogue, le plus
 * prioritaire gagne. Plusieurs catalogues agrègent en effet les mêmes
 * hébergeurs et reproposent des liens déjà rendus par un autre.
 */
fun List<EmbedLink>.dedupeByUrl(): List<EmbedLink> = distinctBy { normalizedLinkUrl(it.url) }

/**
 * Prochain lien à tenter pour la langue demandée.
 *
 * **Aucune substitution entre langues.** Chaque étiquette désigne un montage
 * distinct, pas une approximation d'un autre :
 *
 * - `VF` est doublée ;
 * - `VO` est la piste d'origine, image nue ;
 * - `VOSTFR` est cette même piste **avec des sous-titres français incrustés** —
 *   ces catalogues les gravent dans l'image, on ne les retire pas.
 *
 * Jouer un VOSTFR à qui a demandé la VO lui impose donc des sous-titres dont il
 * ne peut pas se débarrasser. Le rapprochement paraît séduisant côté audio, il
 * ne tient pas à l'écran. Une langue qu'on n'a pas est une langue qu'on n'a
 * pas : la cascade s'arrête, le panneau montre le reste, et c'est à
 * l'utilisateur de choisir.
 *
 * Corollaire assumé : élargir la couverture d'une langue est un travail de
 * **sources**, jamais d'assouplissement du filtre. Voir VidapiProvider.
 *
 * Cette fonction ne connaît aucune langue en particulier — elle compare des
 * chaînes. En ajouter une (VES, VOSTA…) ne la touche pas.
 */
/**
 * @param heights hauteur d'image **déjà mesurée**, par URL de lien. Voir le
 *   classement ci-dessous ; une carte vide rend exactement le comportement
 *   d'avant, ce qui est le cas d'une fiche à peine ouverte.
 */
fun nextLinkFor(
    links: List<EmbedLink>,
    preferred: String,
    excluded: Set<String> = emptySet(),
    heights: Map<String, Int> = emptyMap(),
    trust: Map<String, HosterTrust> = emptyMap(),
): EmbedLink? = orderedLinksFor(links, preferred, excluded, heights, trust).firstOrNull()

/**
 * Ce que cet appareil a retenu d'un hébergeur, à force de l'essayer.
 *
 * ### Pourquoi une mémoire plutôt qu'une liste
 *
 * Certains hébergeurs sont proposés en permanence et ne jouent jamais — `netu`
 * a été mesuré 18 fois proposé, 0 fois jouable. La réponse évidente est une
 * liste d'exclusion, mais elle demande d'être tenue à jour à la main, elle est
 * la même pour tout le monde alors qu'un hébergeur peut être bloqué chez un
 * fournisseur d'accès et pas chez un autre, et elle ne pardonne pas : un
 * hébergeur qui revient reste banni jusqu'à ce que quelqu'un s'en aperçoive.
 *
 * Une mémoire locale n'a aucun de ces défauts. Elle se remplit toute seule, elle
 * décrit **cette** connexion, et elle se corrige d'elle-même dans les deux sens.
 */
enum class HosterTrust {
    /** A déjà servi un flux jouable ici. */
    GOOD,

    /** Jamais essayé, ou trop peu pour conclure. */
    UNKNOWN,

    /** Essayé plusieurs fois, jamais jouable. */
    BAD,
}

/**
 * Les liens jouables pour cette langue, du plus souhaitable au moins.
 *
 * La cascade descend cette liste : le premier qui échoue laisse la place au
 * suivant, jusqu'à la plus modeste des sources. C'est ce qui donne « la
 * meilleure qualité si elle marche, une qualité moindre sinon » sans jamais
 * renoncer à lire.
 *
 * ## L'ordre, et pourquoi celui-là
 *
 * On trie par définition décroissante, et **un lien non mesuré compte pour
 * [UNKNOWN_HEIGHT]** — ni le meilleur, ni le pire.
 *
 * Les deux réglages extrêmes sont faux, et chacun d'une façon différente :
 *
 * - traiter l'inconnu comme **mauvais** (tout à la fin) ferait dégringoler le
 *   meilleur catalogue pour la seule raison qu'on ne l'a pas encore interrogé.
 *   Mesurer coûte une résolution complète, une à trois secondes par lien, et la
 *   fiche vient parfois de s'ouvrir : à cet instant *tout* est inconnu ;
 * - traiter l'inconnu comme **excellent** (tout au début) rendrait la mesure
 *   inutile, puisqu'aucun lien mesuré ne remonterait jamais devant un lien qui
 *   ne l'est pas.
 *
 * Au milieu, la mesure fait exactement son office : elle **promeut** ce qui
 * s'avère meilleur que la moyenne, **relègue** ce qui s'avère pire, et laisse
 * l'ordre des providers décider du reste. À définition égale — deux liens
 * mesurés à la même hauteur, ou deux inconnus — c'est cet ordre d'origine qui
 * départage, le tri étant stable.
 *
 * Corollaire visible : plus on reste sur une fiche, meilleur est le choix, les
 * mesures arrivant en fond. C'est voulu, et sans effet de bord — le classement
 * ne change pas une lecture déjà lancée.
 */
fun orderedLinksFor(
    links: List<EmbedLink>,
    preferred: String,
    excluded: Set<String> = emptySet(),
    heights: Map<String, Int> = emptyMap(),
    trust: Map<String, HosterTrust> = emptyMap(),
): List<EmbedLink> = links
    .filter { it.language == preferred && it.url !in excluded }
    .sortedWith(
        compareByDescending<EmbedLink> { note(it, heights, trust) }
            // À note égale, ce qui a déjà marché ici passe devant. Départage
            // seulement : la définition reste maîtresse, sans quoi un hébergeur
            // fidèle en 480p passerait devant un 1080p jamais essayé.
            .thenByDescending { (trust[it.hoster] ?: HosterTrust.UNKNOWN) == HosterTrust.GOOD },
    )

/**
 * La note d'un lien : sa définition, sauf s'il est connu pour ne jamais jouer.
 *
 * Un hébergeur [HosterTrust.BAD] tombe **en dernier**, sous les liens les plus
 * modestes, plutôt que d'être écarté. La nuance compte : il reste jouable si
 * tout le reste échoue, et le jour où il remarche, la première réussite le
 * ramène dans le rang. Une exclusion sèche demanderait qu'on pense à l'annuler.
 *
 * Il n'est pas non plus mesuré, donc il siégeait jusqu'ici au pivot des 720
 * — devant des liens réellement moins bons, mais qui, eux, jouent.
 */
private fun note(
    link: EmbedLink,
    heights: Map<String, Int>,
    trust: Map<String, HosterTrust>,
): Int = if (trust[link.hoster] == HosterTrust.BAD) {
    Int.MIN_VALUE
} else {
    heights[link.url] ?: UNKNOWN_HEIGHT
}

/**
 * Ce que vaut un lien dont on ne sait rien encore.
 *
 * 720p : ce que rend une source correcte sans être remarquable. Le chiffre n'a
 * pas à être juste, seulement à séparer « nettement mieux que l'ordinaire » de
 * « nettement moins bien » — c'est un pivot, pas une estimation.
 */
const val UNKNOWN_HEIGHT = 720
