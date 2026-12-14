package fr.moovie.tv.data.sources

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Détection pure d'un défi Cloudflare : aucun réseau. Les corps sont des
 * fixtures minimales écrites à la main, sans contenu réel.
 */
class CloudflareChallengeTest {

    /** Interstitiel Cloudflare, réduit à ce qui le désigne. */
    private val interstitiel = """
        <!DOCTYPE html>
        <html><head><title>Just a moment...</title></head>
        <body><div id="cf-chl-widget"></div></body></html>
    """.trimIndent()

    /** Page d'erreur ordinaire, sans aucune marque Cloudflare. */
    private val pageSimple = "<html><head><title>Erreur</title></head><body>Introuvable</body></html>"

    @Test
    fun `un 403 avec cf-mitigated challenge est un defi, en une seule lecture`() {
        assertTrue(CloudflareChallenge.estDefi(403, "challenge", null))
        assertEquals(EtatPage.DEFI, CloudflareChallenge.classePage(403, "challenge", null))
    }

    @Test
    fun `un 503 avec cf-mitigated challenge est un defi, et non une panne serveur`() {
        assertEquals(EtatPage.DEFI, CloudflareChallenge.classePage(503, "challenge", interstitiel))
    }

    @Test
    fun `un interstitiel Just a moment sans en-tete est un defi`() {
        assertTrue(CloudflareChallenge.estDefi(403, null, interstitiel))
        assertTrue(CloudflareChallenge.estDefi(503, null, interstitiel))
    }

    @Test
    fun `un marqueur cf-chl ou Turnstile dans le corps suffit`() {
        assertTrue(CloudflareChallenge.estDefi(403, null, "<script>window._cf_chl_opt={}</script>"))
        assertTrue(CloudflareChallenge.estDefi(403, null, "<script src=\"https://challenges.cloudflare.com/turnstile/v0/api.js\"></script>"))
    }

    @Test
    fun `une reponse 200 n est jamais un defi, meme avec la marque`() {
        assertFalse(CloudflareChallenge.estDefi(200, "challenge", interstitiel))
        assertFalse(CloudflareChallenge.estDefi(200, null, interstitiel))
    }

    @Test
    fun `un 403 sans marque Cloudflare reste un refus ordinaire, pas un defi`() {
        assertFalse(CloudflareChallenge.estDefi(403, null, pageSimple))
        assertEquals(EtatPage.AUTRE, CloudflareChallenge.classePage(403, null, pageSimple))
    }

    @Test
    fun `un 5xx sans marque Cloudflare reste une panne serveur`() {
        assertEquals(EtatPage.PANNE_SERVEUR, CloudflareChallenge.classePage(503, null, pageSimple))
        assertEquals(EtatPage.PANNE_SERVEUR, CloudflareChallenge.classePage(522, null, null))
    }

    @Test
    fun `la mention d un defi dans un texte ordinaire ne vaut que sur un code 403 ou 503`() {
        assertEquals(EtatPage.AUTRE, CloudflareChallenge.classePage(404, "challenge", null))
    }

    @Test
    fun `verdict toutes les pages sous defi donnent un hebergeur protege, pas en panne`() {
        val verdict = HosterHealthProbeTest.verdictHebergeur(
            resolus = 0, jouables = 0, injoignables = 0, pagesEnPanne = 0, testes = 3, defis = 3,
        )
        assertTrue(verdict.contains("défi Cloudflare"), verdict)
        assertFalse(verdict.contains("EN PANNE"), verdict)
    }

    @Test
    fun `verdict un defi melange a une vraie erreur ne compte que la vraie erreur`() {
        val verdict = HosterHealthProbeTest.verdictHebergeur(
            resolus = 0, jouables = 0, injoignables = 0, pagesEnPanne = 0, testes = 3, defis = 2,
        )
        assertFalse(verdict.contains("défi Cloudflare"), verdict)
        assertTrue(verdict.contains("AUCUN RESOLU"), verdict)
    }
}
