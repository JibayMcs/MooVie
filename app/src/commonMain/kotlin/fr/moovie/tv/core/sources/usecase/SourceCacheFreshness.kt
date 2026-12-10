package fr.moovie.tv.core.sources.usecase

import fr.moovie.tv.core.sources.model.EmbedLink

/**
 * Une entrée de cache de sources est-elle encore représentative ?
 *
 * Le critère n'est pas l'âge — ça, c'est le TTL — mais la **couverture** : une
 * entrée écrite alors que trois catalogues existaient ne dit rien de ce qu'un
 * quatrième aurait rendu. La resservir revient à figer la redondance d'une
 * version antérieure sur toutes les fiches déjà visitées, exactement là où
 * l'utilisateur revient le plus.
 *
 * Un catalogue **retiré** des attentes (désactivé dans les réglages) ne périme
 * rien : l'entrée en sait alors plus que nécessaire, on la garde et la cascade
 * filtrera. Seul un catalogue attendu mais jamais interrogé invalide.
 *
 * Une entrée sans liste de catalogues vient d'une version qui ne l'écrivait pas :
 * on la considère incomplète dès qu'on attend quoi que ce soit, plutôt que de
 * parier qu'elle couvrait déjà tout.
 */
fun isCacheComplete(consulted: Collection<String>, expected: Collection<String>): Boolean {
    if (expected.isEmpty()) return true
    return consulted.toSet().containsAll(expected.toSet())
}

/**
 * Une **mesure jouable** se garde longtemps : la définition d'un fichier est une
 * propriété du fichier, elle ne bouge pas tant que le lien vit.
 */
const val MEASURE_OK_TTL_MS = 24L * 60 * 60 * 1000

/**
 * Un **verdict d'échec** se garde peu. Voir [isMeasureFresh] : ce n'est pas de la
 * prudence, c'est la seule chose qui empêche un faux négatif de devenir définitif.
 */
const val MEASURE_DEAD_TTL_MS = 20L * 60 * 1000

/**
 * Peut-on resservir une mesure de qualité déjà faite, au lieu de re-résoudre ?
 *
 * ## Pourquoi la question se pose
 *
 * Mesurer la définition oblige à résoudre l'embed puis à lire la master playlist.
 * Rien n'était gardé d'un lancement à l'autre : rouvrir une fiche de quinze
 * sources relançait quinze extractions pour retrouver des hauteurs déjà connues,
 * au moment précis où l'application doit paraître prompte.
 *
 * ## Deux péremptions, et surtout pas une
 *
 * C'est le seul choix de conception ici, et le faire symétrique serait un défaut.
 *
 * Une mesure **réussie** décrit le fichier : `1080` restera `1080`. On la garde
 * un jour ([MEASURE_OK_TTL_MS]), et c'est [version] qui la périme vraiment —
 * changer de build, c'est changer le code d'extraction, donc possiblement la
 * variante retenue.
 *
 * Un **échec** ne décrit que l'instant : le Wi-Fi, le DoH, un hébergeur qui a une
 * mauvaise minute, un `HEAD` refusé venu d'un contexte inhabituel. La sonde a des
 * faux négatifs connus et assumés — c'est pour ça qu'une source morte est grisée
 * et non masquée. Garder ce verdict un jour le rendrait **définitif à l'écran** :
 * la source resterait grise au lancement suivant, et le seul recours serait de
 * vider tout le cache des sources depuis les réglages, en supposant qu'on ait
 * deviné le rapport. D'où [MEASURE_DEAD_TTL_MS], vingt minutes : assez pour ne
 * pas re-sonder un lien mort à chaque ouverture du panneau, assez peu pour qu'un
 * incident de réseau s'oublie de lui-même.
 *
 * @param playable ce que la mesure a conclu.
 * @param version version de l'app qui a écrit la mesure. Vide = d'avant ce champ.
 */
fun isMeasureFresh(
    savedAt: Long,
    playable: Boolean,
    version: String,
    runningVersion: String,
    now: Long,
): Boolean {
    if (version.isBlank() || version != runningVersion) return false
    val age = now - savedAt
    // Une mesure datée du futur vient d'une horloge qui a reculé depuis : on ne
    // la croit pas plutôt que de la garder pour l'éternité.
    if (age < 0) return false
    return age <= if (playable) MEASURE_OK_TTL_MS else MEASURE_DEAD_TTL_MS
}

/**
 * Plafond d'un essai de lien : résolution de l'embed **et** sonde du flux.
 *
 * Chaque requête peut durer jusqu'à trente secondes, et un hébergeur peut en
 * enchaîner plusieurs (redirections, page relue par les renifleurs). Sans borne
 * propre, un seul hébergeur muet tenait la cascade des dizaines de secondes,
 * l'utilisateur devant un écran d'attente, alors que le lien suivant aurait
 * répondu en deux. Neuf secondes laissent passer un hébergeur lent mais vivant :
 * une résolution saine prend une à trois secondes, la sonde une de plus.
 */
const val LINK_ATTEMPT_TIMEOUT_MS = 9_000L

/**
 * Durée pendant laquelle un flux résolu **et sondé jouable** se resservira tel
 * quel, sans re-résolution.
 *
 * Le cas visé est très précis : le panneau vient de mesurer un lien « OK », et
 * la lecture rapide (ou un choix manuel) le re-résolvait puis le re-sondait
 * quelques secondes plus tard. Quelques minutes suffisent à couvrir ce
 * va-et-vient ; au-delà, on retombe sur la résolution normale, parce qu'une URL
 * de flux extraite est signée, expire souvent en moins de deux heures et se lie
 * parfois à l'IP. Rien de ceci n'est écrit sur disque.
 */
const val RESOLVED_STREAM_TTL_MS = 5L * 60 * 1000

/** Le flux résolu à [resolvedAt] peut-il encore être resservi sans re-résolution ? */
fun isResolvedStreamFresh(resolvedAt: Long, now: Long): Boolean {
    val age = now - resolvedAt
    // Horloge qui a reculé : on ne croit pas la date.
    if (age < 0) return false
    return age <= RESOLVED_STREAM_TTL_MS
}

/**
 * Nombre d'échecs **consécutifs** à partir duquel un catalogue est tenu pour en
 * panne. Un seul échec peut n'être qu'une mauvaise minute du Wi-Fi ; deux de
 * suite, sans réussite entre eux, décrivent un domaine coupé ou une IP filtrée.
 */
const val PROVIDER_FAILURE_THRESHOLD = 2

/**
 * Durée pendant laquelle un catalogue en panne est **dispensé** de la
 * couverture du cache. Voir [isProviderFailing].
 */
const val PROVIDER_FAILURE_TTL_MS = 30L * 60 * 1000

/**
 * Ce catalogue est-il en panne, au point de ne plus exiger qu'une entrée de
 * cache l'ait interrogé ?
 *
 * ## Pourquoi
 *
 * [isCacheComplete] exige que tout catalogue attendu ait répondu. Un catalogue
 * mort (domaine coupé, filtrage par IP) ne répond jamais : aucune entrée n'était
 * alors jamais complète, sur aucune fiche, et chaque ouverture relançait tous
 * les catalogues puis attendait le délai du mort avant d'afficher quoi que ce
 * soit de neuf.
 *
 * ## Pourquoi une courte validité
 *
 * On ne fige pas son absence : la dispense expire d'elle-même après
 * [PROVIDER_FAILURE_TTL_MS], et la première réponse du catalogue remet le
 * compteur à zéro. Dès qu'il revient, les entrées écrites sans lui redeviennent
 * incomplètes et la fiche le réinterroge, ce qui est exactement ce qu'on veut
 * d'un catalogue qui n'était qu'en panne passagère.
 *
 * @param consecutiveFailures échecs d'affilée depuis la dernière réponse.
 * @param lastFailureAt date du dernier échec.
 */
fun isProviderFailing(consecutiveFailures: Int, lastFailureAt: Long, now: Long): Boolean {
    if (consecutiveFailures < PROVIDER_FAILURE_THRESHOLD) return false
    val age = now - lastFailureAt
    if (age < 0) return false
    return age <= PROVIDER_FAILURE_TTL_MS
}

/**
 * [isCacheComplete], en dispensant les catalogues [failing] : ceux que
 * [isProviderFailing] tient pour en panne à l'instant de la lecture.
 *
 * La dispense est évaluée à la **lecture**, pas à l'écriture : une entrée écrite
 * pendant la panne ne devient pas complète pour toujours, elle ne l'est que tant
 * que le catalogue reste en panne.
 */
fun isCacheComplete(
    consulted: Collection<String>,
    expected: Collection<String>,
    failing: Collection<String>,
): Boolean = isCacheComplete(consulted, expected.toSet() - failing.toSet())

/**
 * Prochain lien à tenter, les liens que la sonde a vus **morts** en dernier.
 *
 * Même ordre que [nextLinkFor] (langue, définition, confiance dans
 * l'hébergeur), à ceci près qu'un lien du panneau mesuré mort quelques secondes
 * plus tôt ne passe plus devant ceux qui n'ont pas encore été regardés. Relégué
 * et non écarté : la sonde a des faux négatifs connus, il reste donc tenté
 * quand tout le reste a échoué.
 *
 * @param dead URL d'embed que la sonde a jugées mortes.
 */
fun nextLinkPreferringLive(
    links: List<EmbedLink>,
    preferred: String,
    excluded: Set<String> = emptySet(),
    heights: Map<String, Int> = emptyMap(),
    trust: Map<String, HosterTrust> = emptyMap(),
    dead: Set<String> = emptySet(),
): EmbedLink? = orderedLinksPreferringLive(links, preferred, excluded, heights, trust, dead).firstOrNull()

/** L'ordre complet derrière [nextLinkPreferringLive]. Le tri est stable. */
fun orderedLinksPreferringLive(
    links: List<EmbedLink>,
    preferred: String,
    excluded: Set<String> = emptySet(),
    heights: Map<String, Int> = emptyMap(),
    trust: Map<String, HosterTrust> = emptyMap(),
    dead: Set<String> = emptySet(),
): List<EmbedLink> = orderedLinksFor(links, preferred, excluded, heights, trust)
    .sortedBy { it.url in dead }
