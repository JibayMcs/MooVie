package fr.moovie.tv.data.sources

import okhttp3.Response

/**
 * Reconnaît un **défi Cloudflare** (contrôle d'accès) dans la réponse d'une page d'hébergeur.
 *
 * Sonde de diagnostic, pas un contournement : on constate le défi d'**une seule**
 * requête, on le marque dans le rapport, et on n'insiste pas. Aucun en-tête, cookie,
 * empreinte TLS ni navigateur n'est imité pour le franchir.
 *
 * Un défi se reconnaît à l'en-tête `cf-mitigated: challenge`, ou à l'interstitiel
 * (titre « Just a moment… », marqueurs `_cf_chl_…`, Turnstile), servi en 403 ou 503.
 * Un 5xx sans ces marques reste une panne serveur ([EtatPage.PANNE_SERVEUR]).
 */
internal object CloudflareChallenge {

    /** Le corps ne sert qu'à reconnaître l'interstitiel : inutile d'en lire plus. */
    const val LIMITE_CORPS = 64L * 1024

    private val CODES_DEFI = setOf(403, 503)

    private val MARQUEURS = listOf(
        "Just a moment",
        "_cf_chl_opt",
        "cf-chl-",
        "challenges.cloudflare.com/turnstile",
    )

    /** Vrai si la réponse est un défi : 403 ou 503, et l'en-tête ou l'interstitiel. */
    fun estDefi(code: Int, cfMitigated: String?, corps: String?): Boolean {
        if (code !in CODES_DEFI) return false
        if (cfMitigated?.trim().equals("challenge", ignoreCase = true)) return true
        return corps != null && MARQUEURS.any { corps.contains(it, ignoreCase = true) }
    }

    /** Le défi d'abord : un 503 de défi n'est pas une panne de l'hébergeur. */
    fun classePage(code: Int, cfMitigated: String?, corps: String?): EtatPage = when {
        estDefi(code, cfMitigated, corps) -> EtatPage.DEFI
        code in 500..599 -> EtatPage.PANNE_SERVEUR
        else -> EtatPage.AUTRE
    }

    /** Lit une réponse déjà reçue, sans rien redemander. */
    fun classeReponse(reponse: Response): EtatPage {
        val code = reponse.code
        val corps = if (code in CODES_DEFI) {
            runCatching { reponse.peekBody(LIMITE_CORPS).string() }.getOrNull()
        } else {
            null
        }
        return classePage(code, reponse.header("cf-mitigated"), corps)
    }
}

/** Ce qu'une page d'hébergeur répond à une requête simple. */
internal enum class EtatPage { DEFI, PANNE_SERVEUR, SUPPRIME, AUTRE }
