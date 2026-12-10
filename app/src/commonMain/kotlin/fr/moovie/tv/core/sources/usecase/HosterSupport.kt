package fr.moovie.tv.core.sources.usecase

import fr.moovie.tv.core.sources.model.EmbedLink

/**
 * Les hébergeurs qu'on ne sait pas lire, et qu'on cesse donc d'afficher.
 *
 * ## Le défaut que ça corrige
 *
 * Un panneau de sources annonçait « 20 sources · 5 catalogues » dont dix-neuf
 * marquées « Ne répond pas ». L'application avait l'air cassée - et elle l'était,
 * pour dix-neuf lignes sur vingt. Or **la plupart n'ont jamais fonctionné** : ce
 * ne sont pas des régressions mais des hébergeurs pour lesquels aucun extracteur
 * n'a jamais existé, apparus au fil des catalogues ajoutés.
 *
 * Lister une source qu'on ne sait pas lire ne rend service à personne : elle ne
 * se distingue pas d'une source cassée, elle noie les bonnes, et elle fait
 * douter de celles qui marchent.
 *
 * ## Comment cette liste a été établie, et comment la refaire
 *
 * Elle est **mesurée**, pas devinée. `HosterHealthProbeTest` résout un
 * échantillon de liens par hébergeur sur un panier de titres et compte ceux qui
 * sont réellement jouables :
 *
 * ```
 * ./gradlew :app:desktopTest --tests '*HosterHealthProbeTest' -Dmoovie.probe=1
 * ```
 *
 * Relevé initial du **24/08/2026** : 14 hébergeurs vivants sur 32. Les noms
 * ci-dessous sont ceux dont aucun lien n'a abouti.
 *
 * Revu le **09/12/2026** (`--rerun-tasks`, sinon Gradle répond depuis son cache) :
 * vidzy 3/3 liens jouables, voe 1/1. Retirés en conséquence : `vidzy`, et les
 * alias VOE `bryantenunder`, `jefferycontrolmodel`, `jessicayeahcatch`, que
 * [VoeExtractor][fr.moovie.tv.data.sources.VoeExtractor] revendique depuis la
 * réparation de son décodage. Ils étaient écartés avant la cascade, si bien que
 * des extracteurs qui marchent ne servaient jamais.
 *
 * `HosterSupportTest` (jvmCommonTest) verrouille désormais la cohérence : aucun
 * nom d'ici ne doit être revendiqué par un extracteur actif. Les contrôles
 * d'accès, revendiqués mais jamais lus, y restent.
 *
 * ## Ce que cette liste coûte
 *
 * Elle vieillit. Un hébergeur qui redevient lisible - parce qu'on lui écrit un
 * extracteur, ou parce qu'il cesse de filtrer - restera masqué tant que personne
 * ne l'aura retiré d'ici. C'est le prix assumé d'une liste explicite plutôt que
 * d'une détection à l'exécution : cette dernière suppose de sonder pour savoir,
 * donc d'afficher d'abord et de faire disparaître ensuite, ce qui est pire à
 * l'usage. **Relancer la sonde après chaque ajout d'extracteur.**
 */
val UNSUPPORTED_HOSTERS: Set<String> = setOf(
    // Aucun extracteur, aucun renifleur ne les ramasse : rien n'est résolu.
    "flemmix",
    "hgcloud",
    "netu",
    "oneupload",
    "savefiles",
    "sendvid",
    "serix",
    "ssblongvu",
    "vido",
    "vidsonic",
    "xshotcok",
    // Contrôles d'accès (AccessGatedExtractor) : rendus null, jamais lisibles sans
    // contournement. Écartés ici aussi, et pas seulement de canResolve : une source
    // d'un autre fournisseur porte le même nom d'hébergeur.
    "bysebuho",
    "filemoon",
    "kaydendown",
    "listeamed",
    "wishonly",
    // Lecteur derrière un défi hCaptcha, sans extracteur, volontairement (voir
    // HostersLotA). Le seul `.m3u8` de sa page est un gabarit commenté.
    "waaw",
    // Étiquette générique de certains catalogues, jamais jouable telle quelle.
    "video",
)

/**
 * Vrai si cet hébergeur vaut d'être proposé.
 *
 * Insensible à la casse : les catalogues n'ont aucune convention commune, et le
 * même hébergeur s'y écrit `Netu`, `netu` ou `NETU`.
 */
fun isHosterSupported(hoster: String): Boolean =
    hoster.trim().lowercase() !in UNSUPPORTED_HOSTERS

/**
 * Ne garde que les liens qu'on a une chance de lire.
 *
 * Appliqué **à l'agrégation**, donc avant le cache : un lien écarté ici ne coûte
 * ni sonde de jouabilité, ni ligne à l'écran, ni requête vers un hôte qui va de
 * toute façon refuser.
 *
 * Un hébergeur vide n'est pas écarté : il n'affirme rien, et le reniflage par
 * structure de page reste sa chance.
 */
fun keepSupportedHosters(links: List<EmbedLink>): List<EmbedLink> =
    links.filter { it.hoster.isBlank() || isHosterSupported(it.hoster) }
