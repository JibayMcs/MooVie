package fr.moovie.tv.data.sources

import fr.moovie.tv.core.sources.model.EmbedLink
import fr.moovie.tv.core.sources.port.HttpGateway
import fr.moovie.tv.core.sources.port.HttpRequest
import fr.moovie.tv.core.sources.port.HttpResponse
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** Passerelle factice : répond par [route] et garde les URL demandées. */
private class PasserelleSupprimeeFactice(private val route: (HttpRequest) -> HttpResponse?) : HttpGateway {
    val demandees = mutableListOf<String>()

    override suspend fun fetch(request: HttpRequest): HttpResponse? {
        synchronized(demandees) { demandees += request.url }
        return route(request)
    }
}

private const val URL_LIEN_MORT = "https://playmogo.com/e/b5pqgnm2m5fq"

/**
 * Ce que playmogo rend pour un fichier supprimé : 200, avec le titre « Video not
 * found » de DoodStream et aucun `pass_md5`. Fixture écrite à la main.
 */
private fun fichierSupprime(url: String) = HttpResponse(
    status = 200,
    url = url,
    headers = mapOf("content-type" to "text/html"),
    body = "<!DOCTYPE html><html><head><title>Video not found | DoodStream</title></head>" +
        "<body><h1>Video not found</h1></body></html>",
)

class VerdictLienSupprimeTest {

    private val lien = EmbedLink(url = URL_LIEN_MORT, hoster = "playmogo")

    @Test
    fun `une page video introuvable rendue a un lien revendique par le registre donne deleted`() = runBlocking {
        // Registre réel (DoodStreamExtractor revendique le domaine) ; seule la passerelle est factice.
        val passerelle = PasserelleSupprimeeFactice { fichierSupprime(it.url) }

        assertEquals("deleted", verdictLien(lien, passerelle))
        assertTrue(passerelle.demandees.isNotEmpty(), "la résolution doit passer par la passerelle")
        assertTrue(
            passerelle.demandees.all { hoteDe(it) == "playmogo.com" },
            "aucune requête ne doit partir ailleurs que vers le lien : ${passerelle.demandees}",
        )
    }

    @Test
    fun `un defi Cloudflare seul reste challenged, et non deleted`() = runBlocking {
        val passerelle = PasserelleSupprimeeFactice {
            HttpResponse(
                status = 403,
                url = it.url,
                headers = mapOf("cf-mitigated" to "challenge"),
                body = "<html><head><title>Just a moment...</title></head></html>",
            )
        }

        assertEquals("challenged", verdictLien(lien, passerelle))
    }

    @Test
    fun `une erreur 403 sans page de suppression reste un echec`() = runBlocking {
        val passerelle = PasserelleSupprimeeFactice { HttpResponse(status = 403, url = it.url, body = "Forbidden") }

        assertEquals("failed", verdictLien(lien, passerelle))
    }

    @Test
    fun `une sous-requete du meme domaine en file not found ne rend pas le lien deleted`() = runBlocking {
        // La page du lien est un lecteur ordinaire, qui renvoie vers une sous-requête du même
        // domaine : c'est cette sous-requête qui répond « fichier introuvable ».
        val passerelle = PasserelleSupprimeeFactice { requete ->
            if (requete.url == URL_LIEN_MORT) {
                HttpResponse(
                    status = 200,
                    url = requete.url,
                    headers = mapOf("content-type" to "text/html"),
                    body = "<html><head><title>Lecteur</title></head>" +
                        "<body><iframe src=\"https://playmogo.com/e/fichier-de-flux\"></iframe></body></html>",
                )
            } else {
                fichierSupprime(requete.url)
            }
        }

        assertEquals("failed", verdictLien(lien, passerelle), "la page du lien n'est pas supprimée : échec, pas deleted")
        assertTrue(
            passerelle.demandees.any { it != URL_LIEN_MORT && hoteDe(it) == "playmogo.com" },
            "la sous-requête doit bien partir : ${passerelle.demandees}",
        )
    }

    @Test
    fun `la page du lien rendue fichier supprime se classe SUPPRIME dans la sonde`() = runBlocking {
        val enregistreur = EnregistreurHttp(PasserelleSupprimeeFactice { fichierSupprime(it.url) })

        resoudreEnregistree(lien, enregistreur)

        assertEquals(EtatPage.SUPPRIME, HosterHealthProbeTest.etatDepuisResolution(enregistreur, URL_LIEN_MORT))
    }

    @Test
    fun `la page supprimee est enregistree par hote sans requete de plus`() = runBlocking {
        val factice = PasserelleSupprimeeFactice { fichierSupprime(it.url) }
        val enregistreur = EnregistreurHttp(factice)

        val rendue = enregistreur.fetch(HttpRequest(url = URL_LIEN_MORT))

        assertEquals(200, rendue?.status, "la réponse part telle quelle")
        assertEquals(listOf(URL_LIEN_MORT), factice.demandees, "une seule requête, la même")
        assertTrue(enregistreur.pageSupprimeeDe(URL_LIEN_MORT))
        assertFalse(enregistreur.recuDe("defi", URL_LIEN_MORT))
        // Hors du relevé d'échecs : une page 200 n'est pas un échec HTTP.
        assertEquals(emptyMap(), enregistreur.resume())
    }
}
