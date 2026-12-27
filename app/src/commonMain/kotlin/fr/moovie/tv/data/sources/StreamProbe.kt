package fr.moovie.tv.data.sources

import fr.moovie.tv.core.sources.model.PlayableStream
import fr.moovie.tv.core.sources.port.HttpGateway
import fr.moovie.tv.core.sources.port.HttpMethod
import fr.moovie.tv.core.sources.port.HttpRequest
import fr.moovie.tv.core.sources.usecase.isDurationAcceptable
import fr.moovie.tv.core.sources.model.StreamFormat
import fr.moovie.tv.core.sources.usecase.hlsHeights
import fr.moovie.tv.core.sources.usecase.mp4HeaderComplete
import fr.moovie.tv.core.sources.usecase.mp4Height
import fr.moovie.tv.core.sources.usecase.qualityLabel
import fr.moovie.tv.shared.dispatcherEs
import kotlinx.coroutines.withContext

/**
 * Vérifie qu'un flux résolu est réellement joignable.
 *
 * Sans ce contrôle, la cascade de sources s'arrêtait dès qu'un extracteur
 * rendait une URL non vide — même si l'hébergeur répondait 403 derrière, ou si
 * l'extracteur avait ramassé une URL de gabarit périmée laissée dans la page
 * (constaté sur waaw.to : jeton expiré en 2020, hôte qui ne résout plus). Le
 * lecteur s'ouvrait alors sur un lien mort et affichait « lecture impossible »,
 * en laissant l'utilisateur tester les sources une par une.
 *
 * Les en-têtes du flux (Referer / Origin / User-Agent) sont indispensables :
 * ces hébergeurs refusent toute requête qui n'en vient pas.
 *
 * Comme toutes les entrées publiques de ce fichier, s'exécute sur [dispatcherEs]
 * quel que soit l'appelant, qui reprend ensuite sur son propre dispatcher : voir
 * [ExtractorRegistry.resolve], qui dit pourquoi.
 */
suspend fun isStreamPlayable(
    stream: PlayableStream,
    expectedMinutes: Int? = null,
    http: HttpGateway = ExtractorRegistry.gateway,
): Boolean = withContext(dispatcherEs) {
    if (verifierFlux(stream, http) !is VerdictFlux.Jouable) return@withContext false

    // Joignable ne veut pas dire « c'est bien le média demandé ». Certaines
    // sources servent un logo animé ou une bande-annonce de quelques secondes à
    // la place du film : le lecteur s'ouvre, lit dix secondes et s'arrête.
    // Relevé sur Dune (155 min) : trois liens « premium » mesuraient moins
    // d'une minute. La durée n'est mesurable que sur HLS ; ailleurs on laisse
    // passer plutôt que d'écarter à l'aveugle.
    if (expectedMinutes == null) return@withContext true
    isDurationAcceptable(hlsDurationSeconds(http, stream), expectedMinutes)
}

/**
 * Durée totale d'un flux HLS, en secondes, ou null si non mesurable.
 *
 * Somme des `#EXTINF` de la playlist média. Une master playlist ne liste que des
 * variantes : on descend alors dans la première, qui suffit — toutes les
 * variantes d'un même média ont la même durée.
 */
private suspend fun hlsDurationSeconds(http: HttpGateway, stream: PlayableStream): Double? {
    // **Avant de télécharger quoi que ce soit.** Le corps est lu en entier, en
    // mémoire, pour vérifier ces sept caractères — anodin sur une playlist de
    // quelques kilo-octets, fatal sur un fichier. Un MP4 progressif de 1,24 Go a
    // tué l'application sur la box : `OutOfMemoryError` après avoir rempli les
    // 500 Mo du tas, pendant l'ouverture du lecteur.
    //
    // Le format était déjà la bonne garde — la fonction s'appelle « hls » et sa
    // documentation dit que la durée n'est mesurable que là — mais elle n'était
    // écrite nulle part. `streamQuality`, juste en dessous, la pose au même
    // endroit et pour la même raison.
    if (stream.format != StreamFormat.HLS) return null
    // Et **borné** comme `streamHeights` : la garde de format repose sur la
    // parole de l'appelant, qui s'est déjà trompé. Le master et la variante
    // passent tous deux par la même lecture plafonnée.
    val body = lisPlaylist(http, stream.url, stream.headers) ?: return null

    sumExtInf(body)?.let { return it }

    val variant = body.lineSequence()
        .map { it.trim() }
        .firstOrNull { it.isNotEmpty() && !it.startsWith("#") }
        ?: return null
    val absolute = if (variant.startsWith("http")) variant
    else stream.url.substringBefore('?').substringBeforeLast('/') + "/" + variant

    return lisPlaylist(http, avecJetonDuParent(stream.url, absolute), stream.headers)?.let { sumExtInf(it) }
}

/**
 * Somme des `#EXTINF:<secondes>` d'une playlist, ou null si elle n'en porte aucun.
 *
 * **Sans expression régulière, et ce n'est pas du zèle.** `Regex.findAll` de Kotlin
 * crée un `Matcher` neuf **par occurrence**, et sur Android chaque `Matcher` recopie
 * le texte entier dans le tas natif, que le ramasse-miettes ne voit pas grossir. Une
 * playlist de film compte un segment toutes les quatre secondes : mesuré le
 * 22/12/2026 sur l'émulateur mibox (API 28), 1 700 segments pour 204 Kc de texte
 * faisaient passer le tas natif de 1 à 764 Mo, et prenaient 0,7 à 2 s de processeur.
 * Une lecture linéaire ne copie rien. Même règle que l'ancien motif
 * `#EXTINF:\s*([\d.]+)`, que le test compare cas par cas.
 */
internal fun sumExtInf(playlist: String): Double? {
    var total = 0.0
    var trouve = false
    var i = playlist.indexOf(EXTINF)
    while (i >= 0) {
        var debut = i + EXTINF.length
        while (debut < playlist.length && playlist[debut] in BLANCS) debut++
        var fin = debut
        while (fin < playlist.length && (playlist[fin] in '0'..'9' || playlist[fin] == '.')) fin++
        if (fin > debut) {
            trouve = true
            // « 1.2.3 » n'est pas un nombre : ignoré, mais l'étiquette compte.
            playlist.substring(debut, fin).toDoubleOrNull()?.let { total += it }
        }
        i = playlist.indexOf(EXTINF, startIndex = fin)
    }
    return if (trouve) total else null
}

private const val EXTINF = "#EXTINF:"

/** Les blancs du `\s` des expressions régulières. */
private const val BLANCS = " \t\n\u000B\u000C\r"

/**
 * Qualité annoncée par un flux, ou null si illisible.
 *
 * Coûteuse par nature : aucun catalogue n'annonce la qualité en listant ses
 * liens, il faut donc résoudre l'embed puis lire la master playlist. À n'appeler
 * qu'en arrière-plan, et à mettre en cache — sans quoi on doublerait le trafic
 * vers les hébergeurs pour un simple libellé.
 */
suspend fun streamQuality(
    stream: PlayableStream,
    http: HttpGateway = ExtractorRegistry.gateway,
): String? = withContext(dispatcherEs) {
    qualityLabel(streamHeights(stream, http).firstOrNull())
}

/**
 * Les définitions annoncées par un flux, de la plus haute à la plus basse.
 *
 * La **hauteur** et non le seul libellé : c'est elle qui permet de comparer deux
 * sources — « 1080p » et « 720p » ne se trient pas comme des chaînes — et c'est
 * la liste entière, parce que le menu « Qualité » du lecteur les propose toutes.
 *
 * Vide hors HLS : un MP4 progressif n'annonce rien avant d'être ouvert, et un
 * manifeste DASH n'est pas dans le chemin des sources.
 */
suspend fun streamHeights(
    stream: PlayableStream,
    http: HttpGateway = ExtractorRegistry.gateway,
): List<Int> = withContext(dispatcherEs) {
    // Un MP4 n'annonce qu'une définition, celle de son unique piste vidéo : la
    // liste en compte donc zéro ou une, là où un HLS adaptatif en aligne
    // plusieurs. Les deux répondent pourtant à la même question, et sans ce
    // chemin la moitié des sources n'avait aucune qualité — ni affichée, ni
    // triable.
    if (stream.format == StreamFormat.MP4) {
        return@withContext listOfNotNull(mp4StreamHeight(stream, http))
    }
    if (stream.format != StreamFormat.HLS) return@withContext emptyList()
    lisPlaylist(http, stream.url, stream.headers)?.let { hlsHeights(it) } ?: emptyList()
}

/**
 * Une playlist HLS, lue sous plafond, ou null si ce n'en est pas une.
 *
 * Seule porte d'entrée des manifestes dans la sonde : la durée comme les
 * définitions passent par ici, pour que la borne ne puisse pas manquer à l'une
 * des deux.
 *
 * **Borné, et pas seulement gardé par le format.** L'appelant peut se
 * tromper : l'écran du lecteur desktop a longtemps déclaré HLS une URL de film
 * en `.mp4`, et la garde de format le laissait alors charger le film entier
 * dans une chaîne. Le prix n'était pas une lenteur : le fil restait à
 * télécharger des gigaoctets, sans expirer puisque les octets arrivaient, et le
 * pool de coroutines partagé finissait saturé. Tout ce qui en dépend gelait
 * derrière, DataStore compris, donc l'application.
 *
 * Une plage change la nature du risque : sur une playlist, quelques
 * kilo-octets, on la reçoit entière ; sur un fichier, on s'arrête net.
 */
private suspend fun lisPlaylist(
    http: HttpGateway,
    url: String,
    headers: Map<String, String>,
): String? {
    val response = http.fetch(
        HttpRequest(url = url, headers = headers + ("Range" to "bytes=0-$MAX_PLAYLIST_BYTES")),
    ) ?: return null
    if (!response.isSuccessful) return null
    val body = response.body ?: return null
    // Un manifeste commence par cette ligne. Sans ce contrôle, les octets d'un
    // MP4 mal étiqueté partiraient dans l'analyseur de playlist.
    return body.takeIf { it.trimStart().startsWith("#EXTM3U") }
}

/**
 * Plafond d'une playlist lue pour ses définitions. Un master HLS pèse quelques
 * kilo-octets ; 256 Ko laissent une marge considérable tout en rendant
 * impossible le téléchargement accidentel d'un média.
 */
private const val MAX_PLAYLIST_BYTES = 262_143

/**
 * Définition d'un MP4, lue dans son en-tête.
 *
 * Deux requêtes au plus, et seulement si la première ne suffit pas : un fichier
 * « faststart » range son `moov` avant les données, les autres le mettent à la
 * fin. Mesuré sur les hébergeurs servis aujourd'hui, la tête suffit toujours —
 * la queue est un filet, pas le cas courant, et c'est pourquoi elle n'est
 * demandée qu'à défaut plutôt que systématiquement.
 *
 * L'appel est **binaire** : décodé en texte, l'en-tête perdrait tout octet
 * invalide en UTF-8, ce qui décale les tailles de boîte et fait lire la hauteur
 * n'importe où. Voir [HttpRequest.binary].
 */
private suspend fun mp4StreamHeight(stream: PlayableStream, http: HttpGateway): Int? {
    suspend fun lis(plage: String): ByteArray? = http.fetch(
        HttpRequest(
            url = stream.url,
            headers = stream.headers + ("Range" to plage),
            binary = true,
        ),
    )?.takeIf { it.isSuccessful }?.bytes

    val tete = lis("bytes=0-$MAX_MP4_HEADER_BYTES")
    if (tete != null) {
        mp4Height(tete)?.let { return it }
        // `moov` lu et pourtant pas de hauteur : le fichier a répondu, il n'y a
        // rien de plus à en tirer. Insister sur la queue coûterait une requête
        // pour le même résultat.
        if (mp4HeaderComplete(tete)) return null
    }

    // Ni hauteur ni `moov` : il est probablement à la fin. Une plage suffixe
    // (« les N derniers octets ») évite d'avoir à connaître la taille du fichier.
    return lis("bytes=-$MAX_MP4_HEADER_BYTES")?.let { mp4Height(it) }
}

/**
 * Ce qu'on accepte de lire d'un MP4 pour en connaître la définition.
 *
 * Un `moov` de long métrage pèse quelques centaines de kilo-octets — il contient
 * la table des échantillons de tout le film. 512 Ko couvrent les cas observés
 * sans jamais approcher le poids du média lui-même.
 */
private const val MAX_MP4_HEADER_BYTES = 524_287

/**
 * Ce que l'hébergeur répond réellement à une lecture du flux rendu.
 *
 * La distinction compte : [Injoignable] (aucune réponse du tout, timeout, réseau)
 * n'est pas [Refuse] (l'hébergeur a répondu et refuse). Les confondre a fait
 * afficher « résolu mais refusé » pour veev alors que la passerelle n'avait
 * jamais reçu de réponse du CDN.
 */
sealed interface VerdictFlux {
    /** Le lecteur obtiendra des octets de vidéo. */
    data object Jouable : VerdictFlux

    /** L'URL est vide : rien à tester. */
    data object SansUrl : VerdictFlux

    /** Aucune réponse de l'hébergeur, ni au HEAD ni au GET. */
    data object Injoignable : VerdictFlux

    /** L'hébergeur répond, mais refuse (statut HTTP) ou sert autre chose qu'un flux (type de contenu). */
    data class Refuse(val statut: Int, val contentType: String?) : VerdictFlux
}

/**
 * Teste un flux résolu **comme le lecteur le fait** : mêmes en-têtes que le
 * [PlayableStream] (Referer, Origin, Accept-Language, User-Agent), suivi des
 * redirections par la passerelle, puis un GET borné si le HEAD ne suffit pas.
 */
suspend fun verifierFlux(
    stream: PlayableStream,
    http: HttpGateway = ExtractorRegistry.gateway,
): VerdictFlux = withContext(dispatcherEs) {
    if (stream.url.isBlank()) return@withContext VerdictFlux.SansUrl

    // HEAD d'abord : rien à télécharger si l'hôte le supporte.
    // Certains hôtes répondent 405/501/403 à HEAD, ou l'ignorent : on retombe sur
    // un GET borné aux deux premiers octets, assez pour valider l'accès.
    probe(http, stream, head = true) ?: probe(http, stream, head = false) ?: VerdictFlux.Injoignable
}

/** Retourne null quand le HEAD est refusé ou sans réponse : c'est au GET de trancher. */
private suspend fun probe(http: HttpGateway, stream: PlayableStream, head: Boolean): VerdictFlux? {
    val resp = http.fetch(
        HttpRequest(
            url = stream.url,
            method = if (head) HttpMethod.HEAD else HttpMethod.GET,
            headers = if (head) stream.headers else stream.headers + ("Range" to "bytes=0-1"),
            // Binaire, donc lu sous plafond. Le `Range` n'est qu'une demande :
            // le proxy de SwiftFlow le perd, le serveur répond 200 avec le film
            // entier, et un corps texte le chargeait **en entier** en mémoire
            // pour n'en lire que les en-têtes. Mesuré le 23/10/2026 sur
            // l'émulateur mibox : 1,35 Go à l'ouverture des sources, et le
            // lowmemorykiller emportait l'application. Le retour au GET sur un
            // 403 (1.26.0) a rendu ce chemin courant.
            binary = !head,
        ),
    ) // Aucune réponse : sur un HEAD on laisse sa chance au GET, sinon c'est injoignable.
        ?: return if (head) null else VerdictFlux.Injoignable

    // 405 / 501 : la méthode est refusée, pas la ressource.
    //
    // 403 aussi. Certains CDN refusent le HEAD mais servent le même GET avec un
    // `Range` (206) : lu comme un verdict, ce 403 écartait la source sans qu'un
    // GET ait jamais été tenté. Une ressource réellement interdite refusera
    // aussi le GET, qui rendra Refuse : on ne paie donc qu'une requête de plus,
    // et seulement sur les 403.
    if (head && (resp.status == 405 || resp.status == 501 || resp.status == 403)) return null
    val type = resp.header("Content-Type")
    if (!resp.isSuccessful) return VerdictFlux.Refuse(resp.status, type)

    // Un 200 ne suffit pas. Un extracteur peut produire une URL bien formée que
    // l'hébergeur sert en page d'erreur HTML : ExoPlayer la refuse ensuite en
    // UnrecognizedInputFormatException, et l'utilisateur voit « lecture
    // impossible » sur une source annoncée bonne. Constaté sur DoodStream, dont
    // l'URL calculée renvoie du text/html.
    return if (isPlayableContentType(type)) VerdictFlux.Jouable else VerdictFlux.Refuse(resp.status, type)
}

/**
 * Un type de contenu compatible avec un flux vidéo.
 *
 * Volontairement permissif sur l'absence d'en-tête : beaucoup de CDN n'en
 * envoient pas sur un HEAD, et refuser par défaut écarterait des sources
 * valides. On ne rejette que ce qui est *manifestement* autre chose.
 */
internal fun isPlayableContentType(contentType: String?): Boolean {
    val type = contentType?.substringBefore(';')?.trim()?.lowercase() ?: return true
    if (type.isEmpty()) return true
    return when {
        type.startsWith("video/") || type.startsWith("audio/") -> true
        type.startsWith("application/") -> "html" !in type && "json" !in type && "xhtml" !in type
        type.startsWith("binary/") -> true
        // text/html, text/plain… : page d'erreur, jamais un flux.
        else -> false
    }
}
