package fr.moovie.tv.data.sources

import fr.moovie.tv.core.sources.usecase.isHosterSupported
import java.io.File
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Pourquoi franime n'a **pas** de provider - verrouillé sur fixtures réelles,
 * sans réseau.
 *
 * Relevé du 21/12/2026 (rapport d'audit t2-franime) : le catalogue JSON est
 * public, mais il ne nomme que les hébergeurs, jamais leurs URL. Les URL
 * viennent d'une route qui rend un **leurre** (la racine du site) à tout client
 * qui ne se fait pas passer pour le site par son Referer, puis passe au défi
 * Cloudflare. Ni l'un ni l'autre ne se contourne ici.
 *
 * Les deux fixtures sont des captures sans cookie ni Referer, UA navigateur :
 * - `anime_by_id_reduit.json` : `GET /api/anime-by-id/{id}`, réduit à une
 *   saison de deux épisodes ;
 * - `lecteur_sans_referer.txt` : `GET /api/anime/{id}/0/0/vf/0`, corps brut.
 *
 * Si un jour ces tests tombent (le catalogue se met à porter des URL, ou la
 * route des lecteurs rend un vrai embed sans contrôle), c'est le signal qu'un
 * provider redevient possible : refaire le relevé avant de l'écrire.
 */
class FranimeCatalogueAuditTest {

    private fun fixture(name: String): String {
        val f = File("src/jvmCommonTest/resources/franime/$name")
        assertTrue(f.exists(), "fixture absente : ${f.path}")
        return f.readText()
    }

    private val fiche: JsonObject by lazy {
        Json.parseToJsonElement(fixture("anime_by_id_reduit.json")).jsonObject
    }

    /** Toutes les listes `lecteurs` de la fiche, par clé de langue. */
    private fun lecteursParLangue(): Map<String, List<String>> {
        val out = mutableMapOf<String, MutableList<String>>()
        for (saison in fiche["saisons"]!!.jsonArray) {
            for (ep in saison.jsonObject["episodes"]!!.jsonArray) {
                val langues = ep.jsonObject["lang"]?.jsonObject ?: continue
                for ((cle, v) in langues) {
                    val noms = (v.jsonObject["lecteurs"] as? JsonArray).orEmpty()
                        .mapNotNull { (it as? JsonPrimitive)?.content }
                    out.getOrPut(cle) { mutableListOf() } += noms
                }
            }
        }
        return out
    }

    @Test
    fun `la fiche est indexee par id Kitsu, pas par id TMDB`() {
        val id = fiche["id"]!!.jsonPrimitive.content
        assertEquals("https://kitsu.io/api/edge/anime/$id", fiche["source_url"]!!.jsonPrimitive.content)
    }

    @Test
    fun `les cles de langue sont vf et vo, et rien d'autre`() {
        assertEquals(setOf("vf", "vo"), lecteursParLangue().keys)
    }

    @Test
    fun `le catalogue ne nomme que des hebergeurs, jamais une URL`() {
        val noms = lecteursParLangue().values.flatten()
        assertTrue(noms.isNotEmpty())
        // Aucun lien d'embed ne peut donc se construire depuis le catalogue seul.
        assertTrue(noms.none { "://" in it || "/" in it }, "une URL est apparue : $noms")
    }

    @Test
    fun `sans Referer du site, la route des lecteurs rend un leurre`() {
        val corps = fixture("lecteur_sans_referer.txt").trim()
        // La racine du site, pas un embed d'hébergeur : la prendre pour un lien,
        // c'est servir une page d'accueil au lecteur vidéo.
        assertEquals("https://franime.fr", corps)
        assertEquals("franime", hosterOf(corps))
    }

    @Test
    fun `les hebergeurs annonces sont ceux qu'on lit deja, ou un controle d'acces`() {
        val noms = lecteursParLangue().values.flatten().map { it.lowercase() }.toSet()
        // Aucun hébergeur nouveau : franime n'apporterait qu'une redondance de
        // catalogue sur des CDN déjà couverts.
        assertEquals(setOf("filemoon", "sibnet", "uqload", "vidmoly"), noms)
        assertTrue(listOf("sibnet", "uqload", "vidmoly").all(::isHosterSupported))
        // filemoon est un contrôle d'accès (AccessGatedExtractor), écarté d'office.
        assertTrue(!isHosterSupported("filemoon"))
    }
}
