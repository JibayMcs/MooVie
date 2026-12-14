package fr.moovie.tv.data.sources

import fr.moovie.tv.core.sources.model.EmbedLink
import fr.moovie.tv.core.sources.port.HttpGateway
import fr.moovie.tv.core.sources.port.HttpRequest
import fr.moovie.tv.core.sources.port.HttpResponse
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

/** Passerelle factice : répond par [route] et garde les requêtes reçues. */
private class Factice(private val route: (HttpRequest) -> HttpResponse?) : HttpGateway {
    val recues = mutableListOf<HttpRequest>()

    override suspend fun fetch(request: HttpRequest): HttpResponse? {
        synchronized(recues) { recues += request }
        return route(request)
    }
}

private fun rep(code: Int, corps: String? = null) =
    HttpResponse(status = code, url = "https://x.test/", headers = emptyMap(), body = corps)

/** Enregistreur pré-rempli : une requête par URL, avec la réponse donnée. */
private fun enregistreurAvec(vararg reponses: Pair<String, HttpResponse?>): EnregistreurHttp {
    val table = reponses.toMap()
    val enregistreur = EnregistreurHttp(Factice { table[it.url] })
    runBlocking { table.keys.forEach { enregistreur.fetch(HttpRequest(url = it)) } }
    return enregistreur
}

class ResolutionEnregistreeTest {

    @Test
    fun `sans enregistreur, le relais passe la requete telle quelle`() = runBlocking {
        val attendue = rep(200, "ok")
        val suivant = Factice { attendue }
        val demandee = HttpRequest(url = "https://a.test/page", headers = mapOf("Referer" to "https://a.test/"))

        val rendue = RelaisEnregistrement(suivant).fetch(demandee)

        assertSame(attendue, rendue)
        assertSame(demandee, suivant.recues.single(), "une seule requête, la même instance")
    }

    @Test
    fun `avec un enregistreur dans le contexte, le relais compte les reponses sans requete de plus`() = runBlocking {
        val suivantApp = Factice { rep(200) }
        val reseauSonde = Factice { rep(429) }
        val enregistreur = EnregistreurHttp(reseauSonde)

        val rendue = withContext(EnregistrementResolution(enregistreur)) {
            RelaisEnregistrement(suivantApp).fetch(HttpRequest(url = "https://a.test/1"))
        }

        assertEquals(429, rendue?.status)
        assertTrue(suivantApp.recues.isEmpty(), "la requête ne part qu'une fois, par l'enregistreur")
        assertEquals(1, reseauSonde.recues.size)
        assertEquals(mapOf("a.test" to mapOf("429" to 1)), enregistreur.resume())
    }

    @Test
    fun `une resolution enregistree compte les reponses de ses extracteurs`() = runBlocking {
        val url = "https://uqload.net/embed-abcdef123456.html"
        val reseau = Factice { rep(503, "<title>Just a moment...</title>") }
        val enregistreur = EnregistreurHttp(reseau)

        val flux = resoudreEnregistree(EmbedLink(url = url, hoster = "uqload"), enregistreur)

        assertNull(flux, "une page sous défi ne se résout pas")
        assertTrue(reseau.recues.isNotEmpty(), "les requêtes de la résolution passent par l'enregistreur")
        assertTrue(enregistreur.recuDe("defi", url), "le défi reçu par la résolution est lu sans requête de plus")
        assertFalse(enregistreur.recu("5xx"), "un 503 de défi n'est pas une panne")
    }

    @Test
    fun `recuDe ne retient que l'hote du lien ou son domaine`() {
        val enregistreur = enregistreurAvec(
            "https://autre.test/x" to rep(403, "<title>Just a moment...</title>"),
            "https://cdn.hebergeur.test/y" to rep(502),
        )

        assertTrue(enregistreur.recu("defi"))
        assertFalse(enregistreur.recuDe("defi", "https://hebergeur.test/e/1"), "défi d'une autre origine")
        assertTrue(enregistreur.recuDe("5xx", "https://www.hebergeur.test/e/1"), "même domaine, autre sous-domaine")
        assertFalse(enregistreur.recuDe("5xx", "https://autre.test/e/1"))
    }

    @Test
    fun `domaineDe confond deux domaines sous un suffixe a deux niveaux, limite acceptee`() {
        assertEquals("hebergeur.test", domaineDe("www.cdn.hebergeur.test"))
        // Limite documentée sur domaineDe : pas de liste des suffixes publics.
        assertEquals("co.uk", domaineDe("a.co.uk"))
        assertEquals(domaineDe("a.co.uk"), domaineDe("b.co.uk"))
        assertEquals(domaineDe("x.com.br"), domaineDe("y.com.br"))
    }

    @Test
    fun `la page se classe d'apres la resolution, la requete longue seulement sans reponse`() {
        val url = "https://hebergeur.test/e/1"
        val classe = { e: EnregistreurHttp -> HosterHealthProbeTest.etatDepuisResolution(e, url) }

        assertEquals(EtatPage.DEFI, classe(enregistreurAvec(url to rep(503, "<title>Just a moment...</title>"))))
        assertEquals(EtatPage.PANNE_SERVEUR, classe(enregistreurAvec(url to rep(522))))
        assertEquals(EtatPage.AUTRE, classe(enregistreurAvec(url to rep(404))))
        assertEquals(EtatPage.AUTRE, classe(enregistreurAvec(url to rep(200))), "la page a répondu")
        assertNull(classe(enregistreurAvec(url to null)), "aucune réponse : seule exception, la requête longue")
        assertNull(
            classe(enregistreurAvec(url to null, "https://autre.test/x" to rep(503, "<title>Just a moment...</title>"))),
            "un défi d'une autre origine ne compte pas pour ce lien",
        )
    }

    @Test
    fun `aucune requete enregistree vers le lien n'est pas une reponse, la page est tentee une fois`() {
        val url = "https://hebergeur.test/e/1"
        val classe = { e: EnregistreurHttp -> HosterHealthProbeTest.etatDepuisResolution(e, url) }

        assertNull(classe(enregistreurAvec()), "rien requêté : la page n'a jamais été interrogée")
        assertNull(
            classe(enregistreurAvec("https://autre.test/x" to rep(200))),
            "seul un autre domaine a répondu : ce lien reste jamais interrogé",
        )
        assertEquals(
            EtatPage.AUTRE,
            classe(enregistreurAvec("https://cdn.hebergeur.test/y" to rep(200))),
            "une réponse 2xx du domaine du lien : la page répond, pas de nouvelle requête",
        )
    }

    @Test
    fun `reseau et 2xx sur le meme domaine, pas de nouvelle requete`() {
        val url = "https://hebergeur.test/e/1"
        val classe = { e: EnregistreurHttp -> HosterHealthProbeTest.etatDepuisResolution(e, url) }

        assertEquals(
            EtatPage.AUTRE,
            classe(enregistreurAvec(url to null, "https://cdn.hebergeur.test/y" to rep(200))),
            "un timeout et une réponse 2xx du même domaine : la page a répondu, pas de requête longue",
        )
        assertEquals(
            EtatPage.AUTRE,
            classe(enregistreurAvec(url to null, "https://cdn.hebergeur.test/y" to rep(302))),
            "un timeout et une redirection du même domaine : c'est une réponse",
        )
        assertEquals(
            EtatPage.PANNE_SERVEUR,
            classe(enregistreurAvec(url to null, "https://cdn.hebergeur.test/y" to rep(522))),
            "un timeout et un 5xx du même domaine : classé d'après le 5xx",
        )
    }
}
