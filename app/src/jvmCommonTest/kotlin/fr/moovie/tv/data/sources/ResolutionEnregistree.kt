package fr.moovie.tv.data.sources

import fr.moovie.tv.core.sources.model.EmbedLink
import fr.moovie.tv.core.sources.model.PlayableStream
import fr.moovie.tv.core.sources.port.HttpGateway
import fr.moovie.tv.core.sources.port.HttpRequest
import fr.moovie.tv.core.sources.port.HttpResponse
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.coroutineContext
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Enregistrement porté par le contexte d'une résolution : la passerelle des
 * extracteurs y écrit ce qu'elle reçoit, pendant que la résolution tourne.
 */
internal class EnregistrementResolution(val enregistreur: EnregistreurHttp) :
    AbstractCoroutineContextElement(EnregistrementResolution) {
    companion object Key : CoroutineContext.Key<EnregistrementResolution>
}

/**
 * Relais posé sous [PasserelleExtracteurs] : une résolution qui porte un
 * enregistreur voit ses réponses comptées, les autres passent telles quelles.
 * Il ne fait lui-même aucune requête de plus.
 */
internal class RelaisEnregistrement(private val suivant: HttpGateway) : HttpGateway {
    override suspend fun fetch(request: HttpRequest): HttpResponse? =
        (coroutineContext[EnregistrementResolution]?.enregistreur ?: suivant).fetch(request)
}

/**
 * Pose le relais **une seule fois** (initialisation de l'objet, à la première
 * résolution enregistrée) : le relais est toujours le même et transparent hors
 * d'une sonde, il n'y a donc rien à réaffecter ensuite.
 */
private object InstallationRelais {
    init {
        PasserelleExtracteurs.suivante = RelaisEnregistrement(passerelleSources)
    }

    fun assure() = Unit
}

/**
 * Résout un lien, et compte dans [enregistreur] les réponses que les extracteurs
 * reçoivent au passage. Sert aux sondes : le défi Cloudflare ou le 5xx d'un lien
 * non résolu se lisent dans ces réponses, sans requête vers la page. Le résultat
 * est celui de [ExtractorRegistry.resolve], sans changement.
 */
internal suspend fun resoudreEnregistree(lien: EmbedLink, enregistreur: EnregistreurHttp): PlayableStream? {
    InstallationRelais.assure()
    return withContext(EnregistrementResolution(enregistreur)) {
        runCatching { ExtractorRegistry.resolve(lien) }.getOrNull()
    }
}

/** Vrai si l'enregistreur a vu au moins une réponse de ce statut (`defi`, `5xx`, `429`...). */
internal fun EnregistreurHttp.recu(statut: String): Boolean =
    resume().values.any { (it[statut] ?: 0) > 0 }

/**
 * Comme [recu], mais pour les seules réponses de l'hôte du lien ou de son domaine
 * enregistrable : un défi reçu d'une autre origine pendant la résolution (extracteur
 * qui renifle, domaine intermédiaire) n'est pas celui de ce lien.
 */
internal fun EnregistreurHttp.recuDe(statut: String, urlLien: String): Boolean {
    val domaine = domaineDe(hoteDe(urlLien))
    return resume().any { (hote, par) -> domaineDe(hote) == domaine && (par[statut] ?: 0) > 0 }
}

/**
 * Vrai si la requête de l'URL du lien elle-même a rendu une page « fichier
 * supprimé » ([PageSupprimee]), redirections de cette requête comprises. Une
 * sous-requête du même domaine (fichier de flux absent, par exemple) ne compte pas :
 * sinon un extracteur cassé passerait pour un lien mort et ne serait plus signalé.
 */
internal fun EnregistreurHttp.pageSupprimeeDe(urlLien: String): Boolean = urlLien in urlsSupprimees()

/**
 * Vrai si au moins une requête (réussie ou non) est partie vers l'hôte du lien
 * ou son domaine enregistrable pendant la résolution.
 */
internal fun EnregistreurHttp.aRequete(urlLien: String): Boolean {
    val domaine = domaineDe(hoteDe(urlLien))
    return hotesRequetes().any { domaineDe(it) == domaine }
}

/**
 * Vrai si l'hôte du lien ou son domaine enregistrable a rendu au moins une
 * réponse HTTP (2xx, 3xx, 4xx, 5xx, défi) pendant la résolution, même si d'autres
 * requêtes vers ce domaine ont échoué côté réseau.
 */
internal fun EnregistreurHttp.aReponseDe(urlLien: String): Boolean {
    val domaine = domaineDe(hoteDe(urlLien))
    return hotesRepondus().any { domaineDe(it) == domaine }
}

/**
 * Les deux derniers libellés de l'hôte (approximation du domaine enregistrable).
 *
 * Limite acceptée : sous un suffixe à deux niveaux (`co.uk`, `com.br`), deux
 * domaines distincts se confondent (`a.co.uk` et `b.co.uk` donnent `co.uk`). Les
 * hébergeurs sondés n'en utilisent pas, et une liste des suffixes publics serait
 * une dépendance de plus pour une sonde. Verrouillé par [ResolutionEnregistreeTest].
 */
internal fun domaineDe(hote: String): String = hote.removePrefix("www.").split('.').takeLast(2).joinToString(".")

/**
 * Le verdict d'un lien d'après **une seule** résolution, passée par le registre réel
 * ([ExtractorRegistry]) sur la passerelle donnée. C'est la logique de la sonde
 * [HosterUrlsProbeTest] ; elle vit ici pour être testée avec une passerelle factice.
 *
 * - `claimed` : un extracteur revendique le domaine et rend un flux ;
 * - `sniffed` : aucun domaine revendiqué, mais le reniflage réussit ;
 * - `none` : aucun extracteur, et le reniflage ne donne rien ;
 * - `challenged` : extracteur revendiqué sans flux, et l'hôte du lien a rendu un
 *   défi Cloudflare pendant la résolution ;
 * - `deleted` : extracteur revendiqué sans flux, sans défi, et la requête du lien
 *   lui-même a rendu une page « fichier supprimé » ([PageSupprimee]) : le lien est
 *   mort chez l'hébergeur, rien à corriger dans l'app ;
 * - `failed` : extracteur revendiqué sans flux, sans défi ni page supprimée reçus
 *   (réponse d'erreur, ou aucune réponse : `reseau`).
 *
 * Aucune requête ajoutée : la résolution tourne sous un enregistreur, qui compte
 * les réponses que les extracteurs reçoivent de toute façon.
 */
internal suspend fun verdictLien(lien: EmbedLink, passerelle: HttpGateway): String {
    val enregistreur = EnregistreurHttp(passerelle)
    val flux = withTimeoutOrNull(30_000) { resoudreEnregistree(lien, enregistreur) }
    return when {
        !ExtractorRegistry.canResolve(lien.url) -> if (flux != null) "sniffed" else "none"
        flux != null -> "claimed"
        enregistreur.recuDe("defi", lien.url) -> "challenged"
        enregistreur.pageSupprimeeDe(lien.url) -> "deleted"
        else -> "failed"
    }
}
