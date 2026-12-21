package fr.moovie.tv.data.sources

import fr.moovie.tv.core.sources.port.HttpGateway
import fr.moovie.tv.core.sources.port.HttpRequest
import fr.moovie.tv.core.sources.port.HttpResponse
import fr.moovie.tv.core.sources.port.SourceProvider

/**
 * Relevé des réponses **non réussies** d'un catalogue, pour la sonde de santé.
 *
 * Un catalogue qui tombe n'est pas toujours un code à corriger : il peut être
 * limité en débit (429), protégé par un défi Cloudflare ou un 403, en panne
 * chez lui (5xx, réseau), ou ses pages de contenu peuvent être en 404 alors que
 * son accueil répond. Le relevé le dit, par hôte et par statut, pour que le
 * diagnostic n'accuse pas le code par défaut.
 *
 * ## Ce qu'il ne fait pas
 *
 * Il **délègue** chaque requête à la passerelle réelle et rend la réponse
 * telle quelle : aucune requête ajoutée, aucune modifiée, aucune lecture de
 * corps de plus. Il ne compte que ce qui revient. Un défi se reconnaît comme
 * dans [CloudflareChallenge] : une seule lecture, sans rien tenter pour le
 * franchir.
 *
 * Une redirection (3xx) n'est pas un échec : les providers qui ne suivent pas
 * les redirections déroulent la chaîne eux-mêmes.
 */
internal class EnregistreurHttp(private val suivant: HttpGateway) : HttpGateway {

    /** hôte -> statut -> nombre. Protégé par le verrou de l'instance. */
    private val compteurs = mutableMapOf<String, MutableMap<String, Int>>()

    /**
     * Tous les hôtes requêtés, réponse réussie ou non. Hors du [resume] : il dit
     * seulement si une requête est partie vers un hôte, pour distinguer « la page
     * a répondu 2xx/3xx » de « personne ne l'a jamais demandée ». Verrou de l'instance.
     */
    private val hotesRequetes = mutableSetOf<String>()

    /**
     * Les hôtes qui ont rendu une réponse HTTP, de quelque statut que ce soit
     * (2xx, 3xx, 4xx, 5xx, défi). Hors du [resume] : il distingue « l'hôte a
     * répondu » de « seulement des échecs réseau ». Verrou de l'instance.
     */
    private val hotesRepondus = mutableSetOf<String>()

    /**
     * Les **URL demandées** qui ont rendu une page « fichier supprimé » ([PageSupprimee]).
     * Une sous-requête du même domaine qui rend une page introuvable n'est pas le
     * verdict du lien : seule la requête de l'URL du lien compte (ses redirections
     * font partie de cette même requête). Lu dans la réponse déjà reçue : aucune
     * requête de plus. Hors du [resume], comme les défis : ce n'est pas un échec
     * HTTP, c'est un lien mort chez l'hébergeur. Verrou de l'instance.
     */
    private val urlsSupprimees = mutableSetOf<String>()

    override suspend fun fetch(request: HttpRequest): HttpResponse? {
        val reponse = suivant.fetch(request)
        val statut = classeEchec(reponse)
        val hote = hoteDe(request.url)
        val supprime = reponse != null && PageSupprimee.estPageSupprimee(reponse.status, reponse.body)
        synchronized(this) {
            hotesRequetes += hote
            if (reponse != null) hotesRepondus += hote
            if (supprime) urlsSupprimees += request.url
        }
        if (statut != null) {
            synchronized(this) {
                val par = compteurs.getOrPut(hote) { mutableMapOf() }
                par[statut] = (par[statut] ?: 0) + 1
            }
        }
        // La réponse part telle quelle : l'appelant voit exactement ce qu'il aurait vu sans nous.
        return reponse
    }

    /** Les hôtes vers lesquels au moins une requête est partie. Une copie. */
    fun hotesRequetes(): Set<String> = synchronized(this) { hotesRequetes.toSet() }

    /** Les hôtes qui ont rendu au moins une réponse HTTP, quel qu'en soit le statut. Une copie. */
    fun hotesRepondus(): Set<String> = synchronized(this) { hotesRepondus.toSet() }

    /** Les URL demandées qui ont rendu une page « fichier supprimé ». Une copie. */
    fun urlsSupprimees(): Set<String> = synchronized(this) { urlsSupprimees.toSet() }

    /** Le résumé trié par hôte puis par statut. Une copie : le relevé peut continuer. */
    fun resume(): Map<String, Map<String, Int>> = synchronized(this) {
        compteurs.toSortedMap().mapValues { (_, par) -> par.toSortedMap().toMap() }
    }
}

/**
 * Le statut d'une réponse non réussie, tel que le relevé le compte, ou null si
 * elle a réussi (2xx) ou redirigé (3xx).
 *
 * `null` d'une passerelle (réseau, timeout, URL invalide) est un échec réseau.
 * Un défi se voit avant le code : un 503 de défi n'est pas une panne.
 */
internal fun classeEchec(reponse: HttpResponse?): String? {
    if (reponse == null) return "reseau"
    val code = reponse.status
    if (code in 200..399) return null
    if (CloudflareChallenge.estDefi(code, reponse.header("cf-mitigated"), reponse.body)) return "defi"
    return when (code) {
        429 -> "429"
        403 -> "403"
        404 -> "404"
        in 500..599 -> "5xx"
        else -> "autre"
    }
}

/** L'hôte d'une URL, en minuscules ; `inconnu` si elle ne se lit pas. */
internal fun hoteDe(url: String): String =
    runCatching { java.net.URI(url).host?.lowercase() }.getOrNull() ?: "inconnu"

/**
 * Le résumé en JSON, sous la forme `{"hôte":{"statut":n}}`. Vide : `{}`, jamais
 * absent, pour que le champ soit toujours émis.
 */
internal fun echecsVersJson(resume: Map<String, Map<String, Int>>): String =
    resume.entries.joinToString(prefix = "{", postfix = "}", separator = ",") { (hote, par) ->
        ProbeReport.texte(hote) + par.entries.joinToString(prefix = ":{", postfix = "}", separator = ",") { (s, n) ->
            ProbeReport.texte(s) + ":" + n
        }
    }

/**
 * Comment rebâtir chaque catalogue sur une passerelle donnée.
 *
 * Les catalogues reçoivent leur passerelle à la construction et ne la rendent
 * pas : pour l'enregistrer, la sonde les reconstruit avec un enregistreur. Cette
 * table les liste ; [EnregistreurEchecsTest] vérifie qu'elle couvre le registre,
 * pour qu'un nouveau catalogue ne passe pas sans relevé.
 *
 * Chaque catalogue est construit **avec les mêmes arguments que dans
 * [ProviderRegistry]** : le registre ne leur passe que la passerelle
 * (`ExtractorRegistry.gateway`), leurs autres paramètres éventuels gardent leur
 * valeur par défaut (`PurStreamProvider.audioTrackSelection`,
 * `FstreamProvider` et son attente, `FrVideoSrcProvider.imdbOf`). La sonde mesure
 * donc le même objet que l'application. Si le registre passe un jour un autre
 * argument à un catalogue, il faut le reporter ici à l'identique.
 * [EnregistreurEchecsTest] compare l'ordre et le type des catalogues des deux
 * listes.
 *
 * Les extracteurs partagés (ExtractorRegistry) ne sont pas comptés : les
 * catalogues ne s'en servent que pour *reconnaître* un lien (canResolve), jamais
 * pour l'ouvrir.
 *
 * Exception : [WiflixProvider] est listé pour couvrir le registre, mais il ne se
 * sert pas de la passerelle qu'il reçoit (catalogue vide et documenté, son site
 * est fermé aux clients sans navigateur). Son relevé d'échecs reste donc
 * toujours `{}`, et une chute de wiflix ne peut nommer aucun code HTTP.
 */
internal val CONSTRUCTEURS_CATALOGUES: List<(HttpGateway) -> SourceProvider> = listOf(
    { http -> PurStreamProvider(http) },
    { http -> SwiftFlowProvider(http) },
    { http -> NakiosProvider(http) },
    { http -> FstreamProvider(http) },
    { http -> AnimeSamaProvider(http) },
    { http -> VoirDramaProvider(http) },
    { http -> CinestreamProvider(http) },
    { http -> FrembedProvider(http) },
    { http -> CoflixProvider(http) },
    { http -> WiflixProvider(http) },
    { http -> FrVideoSrcProvider(http) },
    { http -> VostfreeProvider(http) },
    { http -> AdkamiProvider(http) },
    { http -> VixsrcProvider(http) },
)

/** Les constructeurs indexés par le nom du catalogue. */
internal fun constructeursParNom(): Map<String, (HttpGateway) -> SourceProvider> {
    // Une passerelle factice suffit : construire un catalogue ne touche pas le réseau.
    val factice = object : HttpGateway {
        override suspend fun fetch(request: HttpRequest): HttpResponse? = null
    }
    return CONSTRUCTEURS_CATALOGUES.associateBy { it(factice).name }
}
