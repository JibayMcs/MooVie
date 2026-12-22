package fr.moovie.tv.data.sources

import fr.moovie.tv.core.sources.model.EmbedLink
import fr.moovie.tv.core.sources.model.PlayableStream
import fr.moovie.tv.core.sources.port.HttpGateway
import fr.moovie.tv.core.sources.port.HttpRequest
import fr.moovie.tv.core.sources.port.HttpResponse
import fr.moovie.tv.core.sources.port.SourceExtractor
import fr.moovie.tv.core.sources.usecase.StreamResolution
import fr.moovie.tv.shared.dispatcherEs
import kotlin.concurrent.Volatile
import kotlinx.coroutines.withContext

/**
 * Passerelle réseau des extracteurs, fournie par la plateforme.
 *
 * C'est la seule chose qui distingue encore les cibles dans ce domaine : la JVM
 * la construit sur OkHttp avec son résolveur DoH, iOS sur Ktor/NSURLSession.
 * Tout ce qui est au-dessus (quel extracteur pour quel domaine, dans quel
 * ordre, avec quel repli) est commun et se teste sans réseau.
 *
 * Le plafond de temps par appel appartient à cette construction et non au
 * registre : c'est une propriété du client. Voir chaque `actual`.
 */
expect val passerelleSources: HttpGateway

/**
 * Passerelle que reçoivent les extracteurs : elle relaie vers [suivante] à chaque appel.
 *
 * Les extracteurs la reçoivent à la construction du registre, donc une sonde de
 * diagnostic ne peut pas en changer autrement que par ce relais. Dans l'application,
 * [suivante] reste [passerelleSources] : le relais est transparent.
 */
internal object PasserelleExtracteurs : HttpGateway {
    @Volatile
    internal var suivante: HttpGateway = passerelleSources

    override suspend fun fetch(request: HttpRequest): HttpResponse? = suivante.fetch(request)
}

/**
 * Câblage des adaptateurs concrets.
 *
 * Ce registre ne décide pas *comment* on résout : cette politique (par domaine,
 * puis par reniflage) vit dans [StreamResolution], côté domaine, où elle se
 * teste sans réseau. Ici on ne fait que fournir la liste des implémentations.
 */
object ExtractorRegistry {

    /** Seule porte de sortie réseau des extracteurs (relais transparent vers [passerelleSources]). */
    val gateway: HttpGateway get() = PasserelleExtracteurs

    private val voe = VoeExtractor(gateway)
    private val packed = PackedM3u8Extractor(gateway)

    /**
     * Lecteur intermédiaire de coflix. Il rappelle le registre pour le lien
     * qu'il obtient : la résolution est paresseuse, donc sans cycle à la construction.
     */
    private val coflix = CoflixPlayerExtractor(gateway) { link -> ExtractorRegistry.resolve(link) }

    /*
     * Hébergeurs relevés sans extracteur, et pourquoi. À relire avant d'en écrire un :
     * aucun lien vivant n'était disponible à ces dates. Chaque décision est verrouillée
     * par HosterNonLusTest (aucun extracteur ne doit les revendiquer).
     *  - darkibox.com (relevé du 08/12/2026) : chaque embed est redirigé en 301 vers hydracker.com (site tiers).
     *  - mivalyo.com (relevé du 08/12/2026) : domaine injoignable (aucune réponse TCP/TLS).
     *  - vidoza.net (relevé du 08/12/2026) : 404 de 564 o pour tout identifiant, y compris inventé.
     *  - vidhide / vidhideplus (relevé du 09/12/2026) : aucun lien servi (10 épisodes de la
     *    série 83135 et le film 550). Sans lien observé, aucun format à lire : à écrire
     *    dès qu'un lien apparaît.
     */
    private val resolution = StreamResolution(
        extractors = listOf(
            // **Avant** DirectStream, et pas par préférence : les liens
            // SwiftFlow sont des `.mp4`, donc DirectStream les revendiquerait le
            // premier et repartirait sans le `Referer` que le CDN exige : 403
            // garanti. Voir SwiftFlowExtractor.
            SwiftFlowExtractor(),
            // Avant DirectStream : le fragment `#audio=` doit être retiré et la
            // piste transmise, ce que DirectStream ne ferait pas.
            PurStreamExtractor(),
            VixsrcExtractor(),
            // Avant DirectStream pour la même raison que SwiftFlow : le CDN
            // exige un Referer. Choisi par nom d'hébergeur (CDN partagé).
            NakiosExtractor(),
            // En tête : un lien déjà jouable ne doit traverser aucune autre
            // règle, et la reconnaissance ne coûte qu'un test d'extension.
            DirectStreamExtractor(),
            // Lecteur intermédiaire : il ne rend pas de flux lui-même, il rend celui
            // de l'hébergeur qu'il nomme. Pas de domaine de flux en jeu, donc aucun
            // ordre à respecter avec DirectStream.
            coflix,
            FsvidExtractor(gateway),
            VidzyExtractor(gateway),
            UqloadExtractor(gateway),
            // Avant dood : doods.to est un domaine veev que DoodStream ne sait pas lire.
            VeevExtractor(gateway),
            VidaraExtractor(gateway),
            VidmolyExtractor(gateway),
            DoodStreamExtractor(gateway),
            SibnetExtractor(gateway),
            SeekStreamingExtractor(gateway),
            AnsembedExtractor(gateway),
            voe,
            LuluExtractor(gateway),
            // Contrôles d'accès : revendiqués pour que la sonde les classe en
            // « échec » documenté, rendus null sans requête. Voir AccessGatedExtractor.
            AccessGatedExtractor.FILEMOON,
            AccessGatedExtractor.WISHONLY,
            AccessGatedExtractor.LISTEAMED,
            // Lots d'extracteurs ajoutés en parallèle (voir HostersLot*.kt). Ils
            // précèdent le renifleur générique ci-dessous : un hébergeur nommé doit
            // être reconnu avant qu'une simple forme de page ne le revendique.
            *hostersLotA(gateway).toTypedArray(),
            *hostersLotB(gateway).toTypedArray(),
            *hostersLotC(gateway).toTypedArray(),
            // En dernier : il ne revendique que les hébergeurs reniflés connus.
            packed,
        ),
        // Du plus spécifique au plus générique : VOE se reconnaît à une charge
        // utile qui n'appartient qu'à lui, PackedM3u8Extractor à une simple forme
        // de page, donc en dernier.
        //
        // Le reniflage s'applique à **tout** lien dont l'extracteur a échoué, y
        // compris sur des pages qu'aucun extracteur ne connaît : c'est là qu'un
        // leurre ou un gabarit commenté serait le plus facilement pris pour une
        // source. PackedJs.findM3u8 en est le garde-fou commun (leurre rejeté sur
        // toutes les passes, commentaires retirés, motif fourre-tout réservé au
        // script dé-empaqueté) : le renifleur n'a donc rien à filtrer lui-même.
        sniffers = listOf(voe, packed),
    )

    fun extractorFor(url: String): SourceExtractor? = resolution.extractorFor(url)

    /**
     * true si le catalogue peut **proposer** ce lien : un extracteur le revendique, et
     * ce n'est ni un contrôle d'accès ni un lecteur qui n'aboutit qu'à eux.
     *
     * Ces hébergeurs restent revendiqués pour la sonde ([extractorFor]), qui les classe
     * en « échec documenté ». Les proposer, en revanche, reviendrait à afficher une
     * source qui échoue à coup sûr. Le lecteur coflix est exclu pour la même raison :
     * tous les ids vivants relevés le 09/12/2026 aboutissent à turboembed, que nous
     * ne lisons pas. À réintégrer dès que turboembed aura un extracteur.
     *
     * Le reniflage peut réussir sans revendication : il n'entre pas ici.
     */
    fun canResolve(url: String): Boolean {
        val extracteur = extractorFor(url) ?: return false
        return extracteur !is AccessGatedExtractor && extracteur !is CoflixPlayerExtractor
    }

    /**
     * Résout un lien, **sans jamais travailler sur le fil de l'appelant**.
     *
     * La passerelle est asynchrone : après chaque réponse, la coroutine reprend sur
     * le dispatcher de l'appelant. Appelée depuis un ViewModel, toute l'analyse des
     * pages (ksoup, expressions régulières, dé-empaquetage) tournait donc sur le fil
     * de l'interface : 7,2 s de processeur en 40 s, mesurées le 22/12/2026 sur
     * l'émulateur mibox, à l'ouverture d'un panneau de 28 sources. Le changement de
     * dispatcher est posé ici et non chez les appelants, pour qu'aucun ne puisse l'oublier.
     *
     * - L'appelant **reprend sur son propre dispatcher** : les états que
     *   `DetailsViewModel` modifie autour de cet appel (`resolvedStreams`, ses
     *   `MutableStateFlow` lus puis réécrits) restent confinés au fil principal.
     *   Rien de ce qui s'exécute ici ne doit donc y toucher.
     * - L'imbrication est sans danger : [CoflixPlayerExtractor] rappelle cette fonction
     *   depuis [dispatcherEs], et un `withContext` vers le même dispatcher ne change
     *   pas de fil. Attendre une réponse suspend sans tenir de fil du pool.
     * - L'annulation traverse `withContext` et remonte, voir [StreamResolution].
     */
    suspend fun resolve(link: EmbedLink): PlayableStream? = withContext(dispatcherEs) {
        resolution.resolve(link)
    }
}
