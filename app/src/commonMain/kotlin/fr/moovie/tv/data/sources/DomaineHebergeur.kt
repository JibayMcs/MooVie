package fr.moovie.tv.data.sources

/**
 * Domaine d'un hébergeur et de ses miroirs, quel que soit le TLD : `(sous-domaine.)nom.tld`.
 * Source unique : les contrôles d'accès et les extracteurs s'en servent tous.
 */
internal fun domaineHebergeur(nom: String): Regex =
    Regex("""^https?://(?:[^/?#]*\.)?$nom\.[a-z]{2,}(?:[/:?#]|$)""", RegexOption.IGNORE_CASE)
