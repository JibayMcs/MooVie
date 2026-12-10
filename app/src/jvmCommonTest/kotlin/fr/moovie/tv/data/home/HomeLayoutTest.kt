package fr.moovie.tv.data.home

import kotlinx.serialization.json.Json
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class HomeLayoutTest {

    private fun genre(id: Int, name: String = "Genre $id") =
        HomeLayoutEntry.of(PinnedGenre(isTv = false, genreId = id, name = name))

    private fun ids(layout: List<HomeLayoutEntry>) = layout.map { it.id }

    /**
     * Le cas de la mise à jour : une installation existante n'a rien de stocké,
     * et son accueil ne doit pas se vider.
     */
    @Test
    fun `sans rien de stocke, la disposition par defaut`() {
        assertEquals(defaultHomeLayout, mergeHomeLayout(null))
        assertEquals(defaultHomeLayout, mergeHomeLayout(emptyList()))
    }

    /**
     * Une rangée ajoutée par une version ultérieure doit apparaître, sans quoi
     * elle resterait invisible pour tous ceux qui ont déjà réorganisé.
     */
    @Test
    fun `une rangee integree absente est ajoutee en fin`() {
        val stored = listOf(HomeLayoutEntry(HomeRowKind.TOP_MOVIES), genre(16))

        val merged = mergeHomeLayout(stored)

        assertEquals(HomeRowKind.TOP_MOVIES, merged.first().kind)
        assertEquals("GENRE:movie:16", merged[1].id)
        assertTrue(merged.map { it.kind }.containsAll(HomeRowKind.builtIn))
    }

    /**
     * La distinction qui justifie `visible` : une rangée retirée par
     * l'utilisateur est stockée masquée, et ne doit surtout pas être « rendue »
     * par la complétion à la mise à jour suivante.
     */
    @Test
    fun `une rangee masquee le reste apres fusion`() {
        val stored = HomeRowKind.builtIn.map {
            HomeLayoutEntry(it, visible = it != HomeRowKind.TRENDING_TV)
        }

        val merged = mergeHomeLayout(stored)

        assertEquals(1, merged.count { !it.visible })
        assertEquals(HomeRowKind.TRENDING_TV, merged.first { !it.visible }.kind)
    }

    /** Un fichier abîmé ne doit pas produire une rangée sans titre ni contenu. */
    @Test
    fun `une entree de genre sans genre est ecartee`() {
        val stored = listOf(HomeLayoutEntry(HomeRowKind.GENRE), genre(16))

        assertEquals(1, mergeHomeLayout(stored).count { it.kind == HomeRowKind.GENRE })
    }

    @Test
    fun `sans ancre, on epingle en fin`() {
        val layout = defaultHomeLayout

        val after = insertHomeEntry(layout, genre(16))

        assertEquals("GENRE:movie:16", after.last().id)
        assertEquals(layout.size + 1, after.size)
    }

    @Test
    fun `avant et apres une ancre`() {
        val layout = listOf(
            HomeLayoutEntry(HomeRowKind.RESUME),
            HomeLayoutEntry(HomeRowKind.TRENDING_TV),
        )

        val before = insertHomeEntry(layout, genre(16), anchorId = "TRENDING_TV", after = false)
        val andAfter = insertHomeEntry(layout, genre(16), anchorId = "TRENDING_TV", after = true)

        assertEquals(listOf("RESUME", "GENRE:movie:16", "TRENDING_TV"), ids(before))
        assertEquals(listOf("RESUME", "TRENDING_TV", "GENRE:movie:16"), ids(andAfter))
    }

    /** Ancre disparue entre l'ouverture de la modale et la validation. */
    @Test
    fun `une ancre inconnue renvoie en fin`() {
        val after = insertHomeEntry(defaultHomeLayout, genre(16), anchorId = "GENRE:tv:42")

        assertEquals("GENRE:movie:16", after.last().id)
    }

    /** Réépingler exprime une position, pas une envie de doublon. */
    @Test
    fun `reepingler deplace au lieu de dupliquer`() {
        val layout = insertHomeEntry(defaultHomeLayout, genre(16))

        val moved = insertHomeEntry(layout, genre(16), anchorId = "RESUME", after = false)

        assertEquals(1, moved.count { it.id == "GENRE:movie:16" })
        assertEquals("GENRE:movie:16", moved.first().id)
    }

    /**
     * Le mode fusion promet que rien n'est perdu : un genre épinglé seulement
     * sur l'appareil doit survivre à l'import d'une sauvegarde qui l'ignore.
     */
    @Test
    fun `la fusion garde les genres propres a l'appareil`() {
        val current = HomeLayoutState(insertHomeEntry(defaultHomeLayout, genre(16)))
        val incoming = HomeLayoutState(listOf(HomeLayoutEntry(HomeRowKind.TOP_MOVIES), genre(28)), updatedAt = 10)

        val merged = mergeHomeLayouts(current, incoming).entries

        assertEquals("TOP_MOVIES", merged.first().id)
        assertTrue(merged.any { it.id == "GENRE:movie:28" })
        assertTrue(merged.any { it.id == "GENRE:movie:16" })
    }

    private val topFirst = listOf(HomeLayoutEntry(HomeRowKind.TOP_MOVIES), HomeLayoutEntry(HomeRowKind.RESUME))
    private val resumeFirst = listOf(HomeLayoutEntry(HomeRowKind.RESUME), HomeLayoutEntry(HomeRowKind.TOP_MOVIES))

    /** L'ordre ne se fusionne pas : le plus récemment modifié l'emporte. */
    @Test
    fun `la fusion reprend l'ordre du fichier s'il est plus recent`() {
        val merged = mergeHomeLayouts(
            HomeLayoutState(topFirst, updatedAt = 100),
            HomeLayoutState(resumeFirst, updatedAt = 200),
        )

        assertEquals(listOf("RESUME", "TOP_MOVIES"), ids(merged.entries).take(2))
        assertEquals(200, merged.updatedAt)
    }

    /** Le défaut d'origine : l'ordre distant s'imposait à chaque synchro. */
    @Test
    fun `l'ordre local plus recent est preserve`() {
        val merged = mergeHomeLayouts(
            HomeLayoutState(topFirst, updatedAt = 300),
            HomeLayoutState(resumeFirst, updatedAt = 200),
        )

        assertEquals(listOf("TOP_MOVIES", "RESUME"), ids(merged.entries).take(2))
        assertEquals(300, merged.updatedAt)
    }

    /** Égalité, typiquement deux données d'avant : l'appareil garde son ordre. */
    @Test
    fun `a egalite l'ordre local est garde`() {
        val merged = mergeHomeLayouts(HomeLayoutState(topFirst), HomeLayoutState(resumeFirst))

        assertEquals(listOf("TOP_MOVIES", "RESUME"), ids(merged.entries).take(2))
    }

    /** La visibilité suit l'ordre : elle vient de la disposition la plus récente. */
    @Test
    fun `une rangee masquee plus recemment reste masquee`() {
        val hidden = defaultHomeLayout.map { if (it.kind == HomeRowKind.TRENDING_TV) it.copy(visible = false) else it }

        val merged = mergeHomeLayouts(
            HomeLayoutState(hidden, updatedAt = 300),
            HomeLayoutState(defaultHomeLayout, updatedAt = 200),
        )

        assertFalse(merged.entries.first { it.kind == HomeRowKind.TRENDING_TV }.visible)
    }

    /**
     * Une rangée d'une version plus récente ne doit pas faire rejeter tout le
     * fichier : elle est ignorée, et le reste se lit.
     */
    @Test
    fun `une rangee inconnue est ignoree sans rejeter le reste`() {
        val raw = """
            {"entries": [
              {"kind": "TOP_MOVIES"},
              {"kind": "SOMETHING_NEW", "visible": false},
              {"kind": "GENRE", "genre": {"isTv": false, "genreId": 16, "name": "Animation"}}
            ], "updatedAt": 42}
        """.trimIndent()

        val state = Json { ignoreUnknownKeys = true }.decodeFromString<HomeLayoutState>(raw)

        assertEquals(listOf("TOP_MOVIES", "GENRE:movie:16"), ids(state.entries))
        assertEquals(42, state.updatedAt)
    }

    /** Un magasin d'avant les dates se relit, à 0. */
    @Test
    fun `un magasin d'avant les dates se relit`() {
        val state = Json { ignoreUnknownKeys = true }
            .decodeFromString<HomeLayoutState>("""{"entries": [{"kind": "RESUME"}]}""")

        assertEquals(listOf("RESUME"), ids(state.entries))
        assertEquals(0, state.updatedAt)
        assertTrue(state.genresRemovedAt.isEmpty())
    }

    /** L'ordre de déclaration de l'enum *est* la disposition par défaut. */
    @Test
    fun `la disposition par defaut couvre toutes les rangees integrees`() {
        assertEquals(HomeRowKind.builtIn, defaultHomeLayout.map { it.kind })
        assertTrue(defaultHomeLayout.all { it.visible })
        assertTrue(defaultHomeLayout.none { it.kind == HomeRowKind.GENRE })
    }
}
