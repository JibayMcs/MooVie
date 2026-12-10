package fr.moovie.tv.core.sources.usecase

import fr.moovie.tv.core.sources.model.EmbedLink
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Les trois règles qui bornent la cascade : un flux validé se resservant
 * quelques minutes, un catalogue en panne répétée dispensé un temps de la
 * couverture du cache, et les liens vus morts relégués en fin d'ordre.
 */
class CascadeFreshnessTest {

    private val minute = 60_000L

    // ── Flux résolu resservi ────────────────────────────────────────────────

    @Test
    fun `un flux tout juste valide se resservit`() {
        assertTrue(isResolvedStreamFresh(resolvedAt = 1_000, now = 1_000))
        assertTrue(isResolvedStreamFresh(resolvedAt = 0, now = RESOLVED_STREAM_TTL_MS))
    }

    @Test
    fun `un flux trop ancien se re-resout`() {
        assertFalse(isResolvedStreamFresh(resolvedAt = 0, now = RESOLVED_STREAM_TTL_MS + 1))
    }

    @Test
    fun `une date dans le futur ne vaut rien`() {
        assertFalse(isResolvedStreamFresh(resolvedAt = 10 * minute, now = minute))
    }

    @Test
    fun `la reutilisation reste courte devant la duree de vie d'une URL signee`() {
        assertTrue(RESOLVED_STREAM_TTL_MS <= 10 * minute)
    }

    @Test
    fun `le plafond par lien reste dans la fourchette voulue`() {
        assertTrue(LINK_ATTEMPT_TIMEOUT_MS in 8_000L..10_000L)
    }

    // ── Catalogue en panne ──────────────────────────────────────────────────

    @Test
    fun `un seul echec ne dispense pas un catalogue`() {
        assertFalse(isProviderFailing(consecutiveFailures = 1, lastFailureAt = 0, now = minute))
    }

    @Test
    fun `des echecs repetes recents le dispensent`() {
        assertTrue(isProviderFailing(PROVIDER_FAILURE_THRESHOLD, lastFailureAt = 0, now = minute))
        assertTrue(isProviderFailing(5, lastFailureAt = 0, now = PROVIDER_FAILURE_TTL_MS))
    }

    @Test
    fun `la dispense expire d'elle-meme`() {
        assertFalse(isProviderFailing(5, lastFailureAt = 0, now = PROVIDER_FAILURE_TTL_MS + 1))
    }

    @Test
    fun `un echec date du futur ne dispense pas`() {
        assertFalse(isProviderFailing(5, lastFailureAt = 10 * minute, now = minute))
    }

    @Test
    fun `le cache est complet malgre un catalogue mort`() {
        val expected = setOf("a", "b", "mort")
        val consulted = setOf("a", "b")
        assertFalse(isCacheComplete(consulted, expected))
        assertTrue(isCacheComplete(consulted, expected, failing = setOf("mort")))
    }

    @Test
    fun `la dispense ne couvre que les catalogues en panne`() {
        val expected = setOf("a", "b", "mort")
        assertFalse(isCacheComplete(setOf("a"), expected, failing = setOf("mort")))
    }

    @Test
    fun `sans catalogue en panne la regle reste celle d'avant`() {
        assertTrue(isCacheComplete(setOf("a", "b"), setOf("a", "b"), failing = emptySet()))
        assertFalse(isCacheComplete(setOf("a"), setOf("a", "b"), failing = emptySet()))
        assertTrue(isCacheComplete(emptySet(), emptySet(), failing = setOf("x")))
    }

    // ── Liens morts relégués ────────────────────────────────────────────────

    private fun link(url: String, lang: String = "VF") =
        EmbedLink(url = url, hoster = "h-$url", language = lang)

    @Test
    fun `un lien vu mort passe en dernier`() {
        val liens = listOf(link("a"), link("b"), link("c"))
        assertEquals(
            listOf("b", "c", "a"),
            orderedLinksPreferringLive(liens, "VF", dead = setOf("a")).map { it.url },
        )
        assertEquals("b", nextLinkPreferringLive(liens, "VF", dead = setOf("a"))?.url)
    }

    @Test
    fun `releguer n'est pas ecarter`() {
        val liens = listOf(link("a"), link("b"))
        assertEquals("a", nextLinkPreferringLive(liens, "VF", excluded = setOf("b"), dead = setOf("a"))?.url)
    }

    @Test
    fun `l'ordre de definition tient parmi les vivants et parmi les morts`() {
        val liens = listOf(link("a"), link("b"), link("c"), link("d"))
        val h = mapOf("a" to 480, "b" to 1080, "c" to 1080, "d" to 360)
        assertEquals(
            listOf("c", "a", "b", "d"),
            orderedLinksPreferringLive(liens, "VF", heights = h, dead = setOf("b", "d")).map { it.url },
        )
    }

    @Test
    fun `sans lien mort l'ordre est celui de nextLinkFor`() {
        val liens = listOf(link("a"), link("b", "VO"), link("c"))
        val h = mapOf("c" to 1080)
        assertEquals(orderedLinksFor(liens, "VF", heights = h), orderedLinksPreferringLive(liens, "VF", heights = h))
        assertEquals(nextLinkFor(liens, "VF", heights = h), nextLinkPreferringLive(liens, "VF", heights = h))
    }

    @Test
    fun `la langue reste un filtre strict meme quand tout est mort`() {
        val liens = listOf(link("a"), link("b", "VO"))
        assertNull(nextLinkPreferringLive(liens, "VOSTFR", dead = setOf("a", "b")))
        assertEquals("a", nextLinkPreferringLive(liens, "VF", dead = setOf("a", "b"))?.url)
    }
}
