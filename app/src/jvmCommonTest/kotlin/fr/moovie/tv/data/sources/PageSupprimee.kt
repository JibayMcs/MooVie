package fr.moovie.tv.data.sources

/**
 * Reconnaît une page « fichier introuvable » d'hébergeur : le fichier a été
 * **supprimé chez l'hébergeur**, donc le lien que le catalogue rend est mort.
 * Ce n'est ni une panne de notre extracteur, ni un contrôle d'accès (défi), et il
 * n'y a rien à corriger dans l'app.
 *
 * Lecture seule d'une réponse déjà reçue : aucune requête. La détection est
 * prudente par construction :
 *
 * - statut **200 ou 404** seulement (un 403, un 5xx ou un défi ne sont pas une
 *   page de suppression) ;
 * - le motif doit viser un **fichier** ou une **vidéo** (« Video not found »,
 *   « File was deleted »), dans le `<title>` **uniquement**, et **tout le segment** doit être ce motif : un titre qui parle d'un fichier
 *   supprimé (« Comment récupérer un fichier supprimé ») ne compte pas. Le corps
 *   de la page n'est pas lu : un avis « Vidéo supprimée » dans un `<h1>` peut être un retrait temporaire ou un géoblocage, pas une suppression.
 *
 * Le `<title>` lui-même ne prouve pas la suppression : un hébergeur peut servir
 * la même page « Video not found » pour un retrait temporaire ou un géoblocage.
 * D'où un verdict **sans alerte** (ni panne d'extracteur, ni release de l'app),
 * libellé « fichier introuvable chez l'hébergeur » : le constat est sûr, la cause
 * définitive ne l'est pas.
 */
internal object PageSupprimee {

    /** Le titre et les titres de tête suffisent : inutile de lire plus de corps. */
    const val LIMITE_CORPS = 64 * 1024

    /** Un libellé de titre au-delà de cette longueur est une phrase, pas un titre. */
    private const val LIMITE_LIBELLE = 160

    private val STATUTS = setOf(200, 404)

    /**
     * Un nom de fichier ou de vidéo suivi d'un motif de suppression, sur un segment
     * entier (ancré aux deux bouts, insensible à la casse).
     */
    private val MOTIF = Regex(
        "(?:file|video|vidéo|fichier)\\s+(?:" +
            "not found|was deleted|has been deleted|is no longer available|no longer available|" +
            "has been removed|was removed|introuvable|supprim[ée]e?|n'existe plus|a été supprim[ée]e?" +
            ")",
        RegexOption.IGNORE_CASE,
    )

    /** Séparateurs usuels d'un titre de page : `Video not found | DoodStream`, `… - Site`. */
    private val SEPARATEUR = Regex("\\s*\\|\\s*|\\s+-\\s+")

    private val TITRE = Regex("<title[^>]*>(.*?)</title>", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))

    private val BALISE = Regex("<[^>]+>")

    private val ESPACES = Regex("\\s+")

    /** Vrai si la réponse est une page « fichier supprimé » : statut 200 ou 404, et un motif dans le <title>. */
    fun estPageSupprimee(statut: Int, corps: String?): Boolean {
        if (statut !in STATUTS || corps.isNullOrBlank()) return false
        val tete = corps.take(LIMITE_CORPS)
        val titre = TITRE.find(tete)?.groupValues?.get(1) ?: return false
        return motifDansLibelle(titre)
    }

    /** Vrai si un segment du libellé, débarrassé de ses balises, est exactement le motif. */
    private fun motifDansLibelle(brut: String): Boolean {
        val libelle = ESPACES.replace(BALISE.replace(brut, " "), " ").trim()
        if (libelle.isEmpty() || libelle.length > LIMITE_LIBELLE) return false
        return libelle.split(SEPARATEUR).any { segment ->
            MOTIF.matches(segment.trim().trimEnd('.', '!'))
        }
    }
}
