package fr.moovie.tv.data.sources

import fr.moovie.tv.core.sources.model.EmbedLink
import fr.moovie.tv.core.sources.model.PlayableStream
import fr.moovie.tv.core.sources.model.StreamFormat
import fr.moovie.tv.core.sources.port.SourceExtractor

/**
 * Résout un lien [VixsrcProvider] : le master est déjà jouable, il suffit d'en
 * retirer le fragment `#audio=xx` et de transmettre la piste au lecteur.
 *
 * Avant DirectStream dans le registre, comme PurStream : sans cela le fragment
 * resterait collé à l'URL.
 */
class VixsrcExtractor : SourceExtractor {

    override val hoster = VixsrcProvider.HOSTER

    override fun canHandle(url: String): Boolean = AUDIO.containsMatchIn(url)

    override suspend fun extract(link: EmbedLink): PlayableStream? {
        val lang = AUDIO.find(link.url)?.groupValues?.get(1) ?: return null
        val url = link.url.substringBefore('#')
        // Un manifeste DASH ne se lit pas ici (le lecteur attend du HLS), et un leurre
        // planté dans la page n'est jamais une source : même refus que vidmoly.
        if (url.substringBefore('?').endsWith(".mpd") || PackedJs.isDecoy(url)) return null
        return PlayableStream(
            url = url,
            format = StreamFormat.HLS,
            headers = mapOf("User-Agent" to Ua.BROWSER, "Referer" to "${VixsrcProvider.BASE}/"),
            language = link.language,
            audioLanguage = lang,
        )
    }

    private companion object {
        val AUDIO = Regex("""vixsrc\.to/playlist/[^#]*#audio=([a-z]{2})$""")
    }
}
