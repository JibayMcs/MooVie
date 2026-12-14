package fr.moovie.tv.data.sources

import fr.moovie.tv.core.sources.model.EmbedLink
import fr.moovie.tv.core.sources.port.HttpGateway
import fr.moovie.tv.core.sources.port.HttpRequest
import fr.moovie.tv.core.sources.port.HttpResponse
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Passerelle factice : répond par [route] et garde les URL demandées. */
private class PasserelleVerdictFactice(private val route: (HttpRequest) -> HttpResponse?) : HttpGateway {
    val demandees = mutableListOf<String>()

    override suspend fun fetch(request: HttpRequest): HttpResponse? {
        synchronized(demandees) { demandees += request.url }
        return route(request)
    }
}

private const val URL_PLAYMOGO = "https://playmogo.com/e/b5pqgnm2m5fq"

/** Ce que playmogo rend à un client sans navigateur : le défi Cloudflare, en 403. */
private fun defiCloudflare(url: String) = HttpResponse(
    status = 403,
    url = url,
    headers = mapOf("cf-mitigated" to "challenge", "content-type" to "text/html"),
    body = "<!DOCTYPE html><html><head><title>Just a moment...</title></head><body></body></html>",
)

/**
 * Le verdict `challenged` passe par le **registre réel** ([ExtractorRegistry], avec
 * DoodStreamExtractor qui revendique playmogo) : seule la passerelle est factice.
 */
class VerdictLienChallengeTest {

    private val lien = EmbedLink(url = URL_PLAYMOGO, hoster = "playmogo")

    @Test
    fun `un defi Cloudflare rendu a un lien revendique par le registre donne challenged`() = runBlocking {
        val passerelle = PasserelleVerdictFactice { defiCloudflare(it.url) }

        assertEquals("challenged", verdictLien(lien, passerelle))
        assertTrue(passerelle.demandees.isNotEmpty(), "la résolution doit passer par la passerelle")
        assertTrue(
            passerelle.demandees.all { hoteDe(it) == "playmogo.com" },
            "aucune requête ne doit partir ailleurs que vers le lien : ${passerelle.demandees}",
        )
    }

    @Test
    fun `un 403 sans marque de defi reste un echec`() = runBlocking {
        val passerelle = PasserelleVerdictFactice { HttpResponse(status = 403, url = it.url, body = "Forbidden") }

        assertEquals("failed", verdictLien(lien, passerelle))
    }

    @Test
    fun `aucune reponse de la passerelle reste un echec reseau, pas un defi`() = runBlocking {
        val passerelle = PasserelleVerdictFactice { null }

        assertEquals("failed", verdictLien(lien, passerelle))
    }

    @Test
    fun `la sonde de sante lit le meme defi dans la resolution`() = runBlocking {
        val enregistreur = EnregistreurHttp(PasserelleVerdictFactice { defiCloudflare(it.url) })

        resoudreEnregistree(lien, enregistreur)

        assertEquals(
            EtatPage.DEFI,
            HosterHealthProbeTest.etatDepuisResolution(enregistreur, URL_PLAYMOGO),
        )
    }
}
