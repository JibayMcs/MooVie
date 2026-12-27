package fr.moovie.tv.data.sources

/**
 * Le jeton d'un master fsvid / vidzy, recopié sur ce que ce master désigne.
 *
 * **Mesuré le 27/12/2026.** Le CDN rend un master signé (`?s=…&e=…`) dont la
 * variante est relative et nue (`v_hd/index.m3u8`). Résolue selon la norme, elle
 * perd la requête du master, et le CDN répond 403 : master lu, sonde contente,
 * aucune image. Avec le jeton du master, variante et segments passent, du premier
 * au dernier. Quand le CDN signe lui-même ses adresses, elles portent déjà une
 * requête, et on n'y touche pas.
 *
 * La règle ne regarde que les deux adresses, sans état : une variante signée ici
 * transmet à son tour le jeton à ses segments. Qui suit une playlist en appliquant
 * cette fonction à chaque référence n'a donc rien d'autre à retenir.
 *
 * **Volontairement étroite**, un jeton n'ayant pas à partir ailleurs : hébergeurs
 * concernés seulement, même origine, et sous le dossier du parent.
 *
 * @param parent la playlist qui désigne [enfant] (ou le master du flux).
 * @param enfant une adresse **absolue**.
 */
fun avecJetonDuParent(parent: String, enfant: String): String {
    if ('?' in enfant || '#' in enfant) return enfant
    val requete = parent.substringBefore('#').substringAfter('?', "")
    if (requete.isEmpty()) return enfant
    if (!HOTE_A_JETON.containsMatchIn(parent)) return enfant
    val champs = requete.split('&').map { it.substringBefore('=') }
    if ("s" !in champs || "e" !in champs) return enfant
    // Le dossier porte le schéma et l'hôte : même origine et même vidéo d'un coup.
    val dossier = parent.substringBefore('?').substringBeforeLast('/') + "/"
    val reste = enfant.removePrefix(dossier)
    if (reste.length == enfant.length || ".." in reste.split('/')) return enfant
    return "$enfant?$requete"
}

private val HOTE_A_JETON =
    Regex("""^https://([a-z0-9-]+\.)*(vidzy|fsvid)\.[a-z]+/""", RegexOption.IGNORE_CASE)
