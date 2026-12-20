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
 * **Page sans titre** (cas relevé le 20/12/2026) : la page d'embed d'un fichier
 * supprimé chez lulustream, servie après redirection sous un autre domaine,
 * n'a **aucun** `<title>`, seulement un `<div>` « File is no longer available as
 * it expired or has been deleted. ». Lue par le titre seul, elle passait pour un
 * extracteur cassé et déclenchait une fausse alerte « extracteur à vérifier ».
 * Quand le `<title>` est absent ou vide (et seulement dans ce cas : un titre non
 * vide garde la règle ci-dessus), on lit donc le texte visible, mais sous
 * conditions strictes :
 *
 * - la page est **minuscule** : HTML de moins de [LIMITE_HTML_SANS_TITRE]
 *   caractères et texte visible (scripts et styles retirés, balises ôtées,
 *   espaces normalisés) de moins de [LIMITE_TEXTE_SANS_TITRE] caractères. Une
 *   page de lecteur, même sans titre, dépasse ces seuils de loin ;
 * - le texte entier, ou **une phrase entière**, est le motif, éventuellement
 *   suivi d'une cause de suppression (« as it expired or has been deleted ») :
 *   une simple occurrence au milieu d'une phrase ne compte pas.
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

    /** Au-delà, une page sans titre n'est pas une simple page d'erreur : on ne lit pas son texte. */
    const val LIMITE_HTML_SANS_TITRE = 2 * 1024

    /** Texte visible maximal d'une page sans titre pour qu'on y cherche le motif. */
    const val LIMITE_TEXTE_SANS_TITRE = 200

    /** Un libellé de titre au-delà de cette longueur est une phrase, pas un titre. */
    private const val LIMITE_LIBELLE = 160

    private val STATUTS = setOf(200, 404)

    /** Cause de suppression admise après le motif dans une page sans titre. */
    private const val CAUSE = "(?:has\\s+)?(?:expired|been\\s+(?:deleted|removed))"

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

    /**
     * Le motif en phrase entière, éventuellement suivi de sa cause, pour une page
     * sans titre : « File is no longer available as it expired or has been deleted ».
     * La cause est une liste fermée : une suite quelconque après le motif ne passe pas.
     */
    private val PHRASE = Regex(
        "(?:${MOTIF.pattern})" +
            "(?:\\s+(?:as|because|since)\\s+it\\s+$CAUSE(?:\\s+or\\s+$CAUSE)?)?",
        RegexOption.IGNORE_CASE,
    )

    /** Fin de phrase : ponctuation forte suivie d'un espace ou de la fin du texte. */
    private val FIN_PHRASE = Regex("(?<=[.!?])\\s+")

    /** Contenu jamais affiché : un « not found » dans un script n'est pas un message. */
    private val INVISIBLE = Regex(
        "<(script|style|noscript|template)\\b[^>]*>.*?</\\1\\s*>",
        setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL),
    )

    private val COMMENTAIRE = Regex("<!--.*?-->", RegexOption.DOT_MATCHES_ALL)

    /** Séparateurs usuels d'un titre de page : `Video not found | DoodStream`, `… - Site`. */
    private val SEPARATEUR = Regex("\\s*\\|\\s*|\\s+-\\s+")

    private val TITRE = Regex("<title[^>]*>(.*?)</title>", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))

    private val BALISE = Regex("<[^>]+>")

    private val ESPACES = Regex("\\s+")

    /**
     * Vrai si la réponse est une page « fichier supprimé » : statut 200 ou 404, et
     * un motif dans le <title>, ou, faute de titre, une page minuscule dont le texte
     * visible se réduit au motif.
     */
    fun estPageSupprimee(statut: Int, corps: String?): Boolean {
        if (statut !in STATUTS || corps.isNullOrBlank()) return false
        val tete = corps.take(LIMITE_CORPS)
        val titre = TITRE.find(tete)?.groupValues?.get(1)
        if (titre != null && texte(titre).isNotEmpty()) return motifDansLibelle(titre)
        return pageMinusculeSupprimee(corps)
    }

    /** Page sans titre : minuscule, et dont le texte entier ou une phrase entière est le motif. */
    private fun pageMinusculeSupprimee(corps: String): Boolean {
        if (corps.length >= LIMITE_HTML_SANS_TITRE) return false
        val visible = texte(INVISIBLE.replace(COMMENTAIRE.replace(corps, " "), " "))
        if (visible.isEmpty() || visible.length >= LIMITE_TEXTE_SANS_TITRE) return false
        return (sequenceOf(visible) + visible.split(FIN_PHRASE).asSequence()).any { phrase ->
            PHRASE.matches(phrase.trim().trimEnd('.', '!'))
        }
    }

    private val ENTITE = Regex("&(#[0-9]+|#[xX][0-9a-fA-F]+|[a-zA-Z]+);")

    private val ENTITES_NOMMEES = mapOf(
        "amp" to "&", "apos" to "'", "quot" to "\"", "lt" to "<", "gt" to ">", "nbsp" to " ",
        "eacute" to "é", "egrave" to "è", "ecirc" to "ê", "euml" to "ë",
        "agrave" to "à", "acirc" to "â", "icirc" to "î", "iuml" to "ï",
        "ocirc" to "ô", "ugrave" to "ù", "ucirc" to "û", "ccedil" to "ç",
        "Eacute" to "É", "Egrave" to "È", "Agrave" to "À", "Ccedil" to "Ç",
    )

    /** Décode les entités HTML courantes, nommées ou numériques ; une inconnue reste telle quelle. */
    private fun decoderEntites(brut: String): String = ENTITE.replace(brut) { m ->
        val corps = m.groupValues[1]
        if (corps.startsWith("#")) {
            val code = if (corps.length > 1 && (corps[1] == 'x' || corps[1] == 'X')) {
                corps.substring(2).toIntOrNull(16)
            } else {
                corps.substring(1).toIntOrNull()
            }
            if (code != null && code in 1..0xFFFF) code.toChar().toString() else m.value
        } else {
            ENTITES_NOMMEES[corps] ?: m.value
        }
    }

    /** Texte d'un fragment HTML : balises ôtées, entités décodées, espaces normalisés (insécables compris). */
    private fun texte(brut: String): String =
        ESPACES.replace(decoderEntites(BALISE.replace(brut, " ")).replace('\u00A0', ' '), " ").trim()

    /** Vrai si un segment du libellé, débarrassé de ses balises, est exactement le motif. */
    private fun motifDansLibelle(brut: String): Boolean {
        val libelle = texte(brut)
        if (libelle.isEmpty() || libelle.length > LIMITE_LIBELLE) return false
        return libelle.split(SEPARATEUR).any { segment ->
            MOTIF.matches(segment.trim().trimEnd('.', '!'))
        }
    }
}
