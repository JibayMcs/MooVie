package fr.moovie.tv.data.home

import kotlinx.serialization.KSerializer
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonDecoder

/**
 * Nature d'une rangée de l'accueil.
 *
 * **L'ordre de déclaration est la disposition par défaut** : c'est lui que voit
 * une installation qui n'a jamais rien réorganisé, et lui qu'on complète quand
 * une version ajoute une rangée. Le dire ici plutôt que dans une liste séparée
 * évite les deux sources de vérité qui divergent au premier ajout.
 *
 * [GENRE] est à part : elle ne décrit pas *une* rangée mais une famille, une par
 * genre épinglé, et n'a donc pas sa place dans la disposition par défaut.
 */
@Serializable
enum class HomeRowKind {
    /** Reprendre la lecture. */
    RESUME,

    /** À regarder plus tard. */
    WATCHLIST,

    /** « Parce que tu as regardé X ». */
    RECOMMENDATIONS,
    TRENDING_MOVIES,
    TRENDING_TV,
    TOP_MOVIES,

    /** Genre épinglé depuis le catalogue. Porte alors un [HomeLayoutEntry.genre]. */
    GENRE,
    ;

    companion object {
        /** Les rangées fournies par l'app, dans leur ordre d'origine. */
        val builtIn: List<HomeRowKind> get() = entries.filterNot { it == GENRE }
    }
}

/**
 * Genre épinglé sur l'accueil.
 *
 * [name] est stocké avec la clé, et non retrouvé à l'affichage : sans lui, le
 * titre de la rangée dépendrait d'un appel TMDB, et l'accueil afficherait une
 * rangée sans nom le temps de la réponse — voire rien du tout hors ligne.
 * C'est le même parti que [fr.moovie.tv.data.watch.WatchlistEntry], qui embarque
 * titre et affiche pour se dessiner dès la première image.
 */
@Serializable
data class PinnedGenre(
    val isTv: Boolean,
    val genreId: Int,
    val name: String,
) {
    /** Identifiant stable, indépendant du nom qui peut changer de langue. */
    val key: String get() = pinnedGenreKey(isTv, genreId)
}

/** La clé d'un genre, sans avoir à en fabriquer un pour la lire. */
fun pinnedGenreKey(isTv: Boolean, genreId: Int): String =
    "${if (isTv) "tv" else "movie"}:$genreId"

/**
 * Une entrée de la disposition de l'accueil.
 *
 * Le rang n'est **pas** un champ : c'est la place dans la liste. Un champ
 * `position` obligerait à renuméroter tout le monde à chaque déplacement, et
 * finirait par porter des trous et des doublons qu'il faudrait retrier au rendu.
 *
 * [visible] plutôt qu'une suppression pour les rangées intégrées : une rangée
 * retirée doit pouvoir revenir, et une rangée simplement absente du fichier est
 * indiscernable d'une rangée qu'une version ultérieure vient d'ajouter.
 */
@Serializable
data class HomeLayoutEntry(
    val kind: HomeRowKind,
    val genre: PinnedGenre? = null,
    val visible: Boolean = true,
    /**
     * Instant de l'épinglage, pour un genre ([MoovieClock][fr.moovie.tv.data.sync.MoovieClock]).
     *
     * C'est ce qui le rend comparable à un retrait venu d'ailleurs
     * ([HomeLayoutState.genresRemovedAt]) : un genre épinglé avant le retrait
     * est enterré, un genre réépinglé après revient. 0 sur une donnée d'avant,
     * qui ne gagne donc contre aucun retrait daté.
     */
    val pinnedAt: Long = 0,
) {
    /** Identifiant d'une entrée dans la disposition — sert d'ancre et de cible. */
    val id: String get() = genre?.let { "${HomeRowKind.GENRE.name}:${it.key}" } ?: kind.name

    companion object {
        fun of(genre: PinnedGenre, pinnedAt: Long = 0) =
            HomeLayoutEntry(HomeRowKind.GENRE, genre, pinnedAt = pinnedAt)
    }
}

/**
 * Lit une liste d'entrées **entrée par entrée**, en écartant celles qu'on ne
 * comprend pas.
 *
 * `ignoreUnknownKeys` ne protège pas d'une valeur d'énumération inconnue : un
 * fichier écrit par une version qui ajoute une rangée faisait échouer le
 * décodage de **tout** le fichier. La synchro ignorait alors l'appareil en
 * silence, et après un retour en arrière le magasin local retombait sur la
 * disposition par défaut. Une rangée qu'on ne sait pas dessiner ne vaut pas
 * qu'on perde le reste : elle est ignorée, et [mergeHomeLayout] la rajoutera
 * en fin le jour où la version qui la connaît relira le magasin.
 */
object LenientHomeLayoutSerializer : KSerializer<List<HomeLayoutEntry>> {
    private val delegate = ListSerializer(HomeLayoutEntry.serializer())
    override val descriptor = delegate.descriptor

    override fun serialize(encoder: Encoder, value: List<HomeLayoutEntry>) =
        delegate.serialize(encoder, value)

    override fun deserialize(decoder: Decoder): List<HomeLayoutEntry> {
        val json = decoder as? JsonDecoder ?: return delegate.deserialize(decoder)
        val array = json.decodeJsonElement() as? JsonArray ?: return emptyList()
        return array.mapNotNull { element ->
            runCatching { json.json.decodeFromJsonElement(HomeLayoutEntry.serializer(), element) }
                .getOrNull()
        }
    }
}

/**
 * La disposition **datée** : ce qui est écrit dans le magasin et ce qui voyage
 * dans une sauvegarde.
 *
 * Sans date, la fusion ne pouvait que donner raison au fichier : l'ordre distant
 * s'imposait à chaque synchro, et un genre désépinglé ici revenait tant qu'un
 * autre appareil l'avait encore. Même défaut, même remède que pour les « vus »
 * (voir `TombstoneMergeTest`) : la décision la plus récente gagne, et un retrait
 * est une décision.
 *
 * Les champs ajoutés ont tous une valeur par défaut : un magasin ou un fichier
 * d'avant se lit à 0, c'est-à-dire « ne sait rien dater ».
 */
@Serializable
data class HomeLayoutState(
    @Serializable(with = LenientHomeLayoutSerializer::class)
    val entries: List<HomeLayoutEntry> = emptyList(),
    /** Dernière décision locale sur l'ordre ou la visibilité. 0 = jamais datée. */
    val updatedAt: Long = 0,
    /** Clé de genre ([PinnedGenre.key]) vers l'instant de son désépinglage. */
    val genresRemovedAt: Map<String, Long> = emptyMap(),
)

/** Disposition d'une installation qui n'a jamais rien réorganisé. */
val defaultHomeLayout: List<HomeLayoutEntry>
    get() = HomeRowKind.builtIn.map { HomeLayoutEntry(it) }

/**
 * Complète une disposition lue du magasin.
 *
 * Deux cas, et un seul comportement raisonnable pour chacun :
 * - rien de stocké → la disposition par défaut, sinon l'accueil d'une
 *   installation existante se viderait à la mise à jour ;
 * - une rangée intégrée absente du fichier → **ajoutée en fin**. Elle ne peut
 *   venir que d'une version plus récente que celle qui a écrit le fichier : une
 *   rangée que l'utilisateur a retirée, elle, y figure avec `visible = false`.
 *
 * Les entrées de genre sans genre sont écartées : c'est un fichier abîmé, et une
 * rangée sans titre ni contenu ne vaut mieux que rien.
 */
fun mergeHomeLayout(stored: List<HomeLayoutEntry>?): List<HomeLayoutEntry> {
    if (stored.isNullOrEmpty()) return defaultHomeLayout

    val clean = stored
        .filterNot { it.kind == HomeRowKind.GENRE && it.genre == null }
        .distinctBy { it.id }
    val known = clean.mapTo(mutableSetOf()) { it.kind }
    val added = HomeRowKind.builtIn.filterNot { it in known }.map { HomeLayoutEntry(it) }

    return clean + added
}

/**
 * Fusionne la disposition d'une sauvegarde avec celle de l'appareil.
 *
 * **L'ordre et la visibilité** ne se fusionnent pas : deux dispositions rangent
 * les mêmes rangées différemment, et il n'existe aucun ordre « moyen » qui ait
 * du sens. C'est donc la disposition **la plus récemment modifiée** qui
 * l'emporte en bloc, et à égalité (deux zéros, donc des données d'avant) celle
 * de l'appareil : un fichier qui ne sait pas dater son ordre ne doit pas
 * l'imposer à chaque synchro.
 *
 * **Les genres épinglés**, eux, se fusionnent un par un : ce sont du contenu.
 * Un genre survit s'il a été épinglé (le plus tard des deux côtés) au moins
 * aussi tard que son dernier retrait connu. Sans date de part et d'autre, on
 * refait l'union d'autrefois. Ceux que seule l'autre disposition porte se
 * rajoutent en fin : le mode fusion promet que rien n'est perdu.
 */
fun mergeHomeLayouts(current: HomeLayoutState, incoming: HomeLayoutState): HomeLayoutState {
    val removedAt = stampUnion(current.genresRemovedAt, incoming.genresRemovedAt)
    val newer = if (incoming.updatedAt > current.updatedAt) incoming else current
    val older = if (newer === incoming) current else incoming

    val olderPins = older.entries.filter { it.genre != null }.associate { it.id to it.pinnedAt }
    fun alive(entry: HomeLayoutEntry): Boolean {
        val genre = entry.genre ?: return true
        return entry.pinnedAt >= (removedAt[genre.key] ?: 0L)
    }

    val fromNewer = newer.entries
        .map { e -> if (e.genre == null) e else e.copy(pinnedAt = maxOf(e.pinnedAt, olderPins[e.id] ?: 0L)) }
    val newerIds = fromNewer.mapTo(mutableSetOf()) { it.id }
    val fromOlder = older.entries.filter { it.kind == HomeRowKind.GENRE && it.id !in newerIds }

    return HomeLayoutState(
        entries = mergeHomeLayout((fromNewer + fromOlder).filter(::alive)),
        updatedAt = maxOf(current.updatedAt, incoming.updatedAt),
        genresRemovedAt = removedAt,
    )
}

/** Union de deux tables d'horodatage : la plus récente date pour chaque clé. */
private fun stampUnion(a: Map<String, Long>, b: Map<String, Long>): Map<String, Long> =
    (a.keys + b.keys).associateWith { maxOf(a[it] ?: 0L, b[it] ?: 0L) }

/**
 * Insère [entry] **avant** ou **après** l'ancre [anchorId].
 *
 * Ancre inconnue ou absente : on ajoute en fin. C'est le cas d'un premier
 * épinglage sans choix de position, et celui d'une ancre retirée entre
 * l'ouverture de la modale et la validation — mieux vaut en fin qu'échouer.
 *
 * Une entrée déjà présente est **déplacée**, pas dupliquée : l'utilisateur qui
 * réépingle un genre depuis le catalogue exprime un choix de position, pas une
 * envie de le voir deux fois.
 */
fun insertHomeEntry(
    layout: List<HomeLayoutEntry>,
    entry: HomeLayoutEntry,
    anchorId: String? = null,
    after: Boolean = true,
): List<HomeLayoutEntry> {
    val without = layout.filterNot { it.id == entry.id }
    val anchor = without.indexOfFirst { it.id == anchorId }
    if (anchorId == null || anchor < 0) return without + entry

    return without.toMutableList().apply { add(if (after) anchor + 1 else anchor, entry) }
}
