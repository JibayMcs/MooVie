package fr.moovie.tv.ui.player

import fr.moovie.tv.core.sources.model.EmbedLink
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class PlayerSourcePickerTest {

    private fun lien(
        url: String,
        hoster: String,
        language: String? = "VF",
        variant: String? = null,
    ) = EmbedLink(url = url, hoster = hoster, language = language, provider = "fstream", variant = variant)

    // ── Regroupement ─────────────────────────────────────────────────────

    /** La langue qui joue passe en tête, les autres suivent leur ordre d'apparition. */
    @Test
    fun `la langue preferee passe en tete`() {
        val liens = listOf(
            lien("a", "vidzy", language = "VF"),
            lien("b", "voe", language = "VOSTFR"),
        )
        val sections = sourcePickerSections(liens, emptyMap(), emptySet(), currentUrl = "", preferred = "VOSTFR")

        assertEquals(listOf("VOSTFR", "VF"), sections.map { it.language })
    }

    /** Sans langue préférée connue, l'ordre est celui des catalogues. */
    @Test
    fun `sans langue preferee on garde l'ordre d'apparition`() {
        val liens = listOf(
            lien("a", "vidzy", language = "VF"),
            lien("b", "voe", language = "VOSTFR"),
        )
        val sections = sourcePickerSections(liens, emptyMap(), emptySet(), currentUrl = "", preferred = "VO")

        assertEquals(listOf("VF", "VOSTFR"), sections.map { it.language })
    }

    /** Toutes les langues sont là : aucune source n'est filtrée par la langue du lecteur. */
    @Test
    fun `toutes les langues restent visibles`() {
        val liens = listOf(
            lien("a", "vidzy", language = "VF"),
            lien("b", "voe", language = "VOSTFR"),
            lien("c", "uqload", language = "VO"),
        )
        val sections = sourcePickerSections(liens, emptyMap(), emptySet(), currentUrl = "", preferred = "VF")

        assertEquals(3, sections.sumOf { it.entries.size })
    }

    /** Un lien sans langue déclarée va dans son propre groupe, sans être inventé dans une autre langue. */
    @Test
    fun `un lien sans langue va dans un groupe a part`() {
        val liens = listOf(lien("a", "vidzy", language = "VF"), lien("b", "voe", language = null))
        val sections = sourcePickerSections(liens, emptyMap(), emptySet(), currentUrl = "", preferred = "VF")

        assertEquals(listOf("VF", "?"), sections.map { it.language })
        assertEquals(listOf("b"), sections.last().entries.map { it.link.url })
    }

    /** Une même URL venue de deux catalogues n'apparaît qu'une fois. */
    @Test
    fun `une url en double n'apparait qu'une fois`() {
        val liens = listOf(lien("a", "vidzy"), lien("a", "vidzy"))
        val sections = sourcePickerSections(liens, emptyMap(), emptySet(), currentUrl = "", preferred = "VF")

        assertEquals(1, sections.single().entries.size)
    }

    // ── Ordre dans une langue ────────────────────────────────────────────

    /** La définition mesurée ordonne le groupe, pas l'ordre des catalogues. */
    @Test
    fun `une definition plus haute passe devant`() {
        val liens = listOf(lien("basse", "vidzy"), lien("haute", "voe"))
        val heights = mapOf("basse" to 480, "haute" to 1080)
        val entries = sourcePickerSections(liens, heights, emptySet(), currentUrl = "", preferred = "VF")
            .single().entries

        assertEquals(listOf("haute", "basse"), entries.map { it.link.url })
        assertEquals(1080, entries.first().height)
    }

    /** Une source vue morte descend en fin de groupe, mais reste dans la liste. */
    @Test
    fun `une source morte descend sans disparaitre`() {
        val liens = listOf(lien("haute", "voe"), lien("basse", "vidzy"))
        val heights = mapOf("haute" to 1080, "basse" to 480)
        val entries = sourcePickerSections(liens, heights, dead = setOf("haute"), currentUrl = "", preferred = "VF")
            .single().entries

        assertEquals(listOf("basse", "haute"), entries.map { it.link.url })
        assertTrue(entries.last().dead)
    }

    // ── Marquage et rangs ────────────────────────────────────────────────

    /** Seule la source en cours est marquée. */
    @Test
    fun `seule la source en cours est marquee`() {
        val liens = listOf(lien("a", "vidzy"), lien("b", "voe"))
        val entries = sourcePickerSections(liens, emptyMap(), emptySet(), currentUrl = "b", preferred = "VF")
            .single().entries

        assertEquals(1, entries.count { it.current })
        assertTrue(entries.single { it.link.url == "b" }.current)
        assertFalse(entries.single { it.link.url == "a" }.current)
    }

    /** Deux liens du même hébergeur et de la même variante reçoivent un rang pour se distinguer. */
    @Test
    fun `les liens indiscernables recoivent un rang`() {
        val liens = listOf(lien("a", "voe"), lien("b", "voe"), lien("c", "vidzy"))
        val entries = sourcePickerSections(liens, emptyMap(), emptySet(), currentUrl = "", preferred = "VF")
            .single().entries

        assertEquals(listOf(1, 2), entries.filter { it.link.hoster == "voe" }.map { it.rank })
        assertNull(entries.single { it.link.hoster == "vidzy" }.rank)
    }

    /** Une variante différente suffit à distinguer deux liens du même hébergeur : pas de rang. */
    @Test
    fun `une variante differente evite le rang`() {
        val liens = listOf(lien("a", "voe", variant = "VFF"), lien("b", "voe", variant = "VFQ"))
        val entries = sourcePickerSections(liens, emptyMap(), emptySet(), currentUrl = "", preferred = "VF")
            .single().entries

        assertTrue(entries.all { it.rank == null })
    }

    // ── Position après bascule ───────────────────────────────────────────

    /** La position est conservée telle quelle quand elle tient dans le film. */
    @Test
    fun `la position est conservee`() {
        assertEquals(754_000L, positionApresBascule(754_000L, 3_600_000L))
    }

    /** Une position négative ne peut pas être reprise. */
    @Test
    fun `une position negative revient a zero`() {
        assertEquals(0L, positionApresBascule(-120L, 3_600_000L))
    }

    /** Reprendre au-delà de la fin éteindrait le film : on s'arrête une seconde avant. */
    @Test
    fun `une position au-dela de la fin est ramenee avant elle`() {
        assertEquals(99_000L, positionApresBascule(120_000L, 100_000L))
    }

    /** Durée inconnue (le moteur la rend négative avant la première image) : position telle quelle. */
    @Test
    fun `une duree inconnue ne bride pas la position`() {
        assertEquals(42_000L, positionApresBascule(42_000L, Long.MIN_VALUE + 1))
        assertEquals(42_000L, positionApresBascule(42_000L, 0L))
    }

    // ── Garde de génération ──────────────────────────────────────────────

    /** Un choix plus récent rend le précédent périmé, même s'il finit après. */
    @Test
    fun `un choix plus recent rend le precedent perime`() {
        val garde = BasculeGarde()
        val premier = garde.ouvre()
        val second = garde.ouvre()

        assertFalse(garde.estCourant(premier))
        assertTrue(garde.estCourant(second))
    }

    /** Fermer la modale annule la résolution en vol. */
    @Test
    fun `annuler invalide la resolution en vol`() {
        val garde = BasculeGarde()
        val jeton = garde.ouvre()
        garde.annule()

        assertFalse(garde.estCourant(jeton))
    }

    // ── Repli après une bascule ─────────────────────────────────────────────

    /** Dans les 15 s qui suivent la bascule, une erreur est imputée au nouveau flux. */
    @Test
    fun `une erreur dans les 15 secondes suivant la bascule est imputee au nouveau flux`() {
        val debut = 1_000_000L

        assertTrue(dansFenetreBascule(debut, debut))
        assertTrue(dansFenetreBascule(debut, debut + BASCULE_FENETRE_ECHEC_MS))
    }

    /** Passé 15 s, une erreur n'est plus celle de la bascule : elle suit la cascade d'avant. */
    @Test
    fun `une erreur au-dela de 15 secondes n'est plus imputee a la bascule`() {
        val debut = 1_000_000L

        assertFalse(dansFenetreBascule(debut, debut + BASCULE_FENETRE_ECHEC_MS + 1))
    }

    /** Une horloge qui recule (erreur antérieure à la bascule) ne compte pas comme une bascule ratée. */
    @Test
    fun `une erreur anterieure a la bascule n'est pas imputee a la bascule`() {
        assertFalse(dansFenetreBascule(debutMs = 1_000_000L, maintenantMs = 999_999L))
    }

    // ── Résolution ───────────────────────────────────────────────────────

    @Test
    fun `une source sans extracteur ne se resout pas`() = kotlinx.coroutines.test.runTest {
        assertNull(resoudreBascule(lien("https://inconnu.invalid/e/x", "hebergeur-inexistant"), null))
    }
}
