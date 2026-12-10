package fr.moovie.tv.data.net

import okhttp3.Dns
import java.io.IOException
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketAddress
import java.net.UnknownHostException
import javax.net.SocketFactory

/**
 * Filtre d'adresses du mode « publicOnly » des sondes lancées par le MCP.
 *
 * Le tableau de bord tourne sur un Raspberry Pi, dans le réseau de la maison :
 * une URL donnée par un client MCP ne doit pas pouvoir servir à visiter le
 * routeur ou un service local, y compris par une redirection. Les redirections
 * restent suivies (certains hébergeurs en enchaînent plus de vingt), mais
 * chaque saut repasse par la résolution de nom, donc par [DnsPublic], et par la
 * connexion, donc par [FabriqueSocketsPublics] (seule à voir les IP littérales,
 * qu'OkHttp ne fait pas résoudre).
 *
 * Aucun effet sans `-Dmoovie.publicOnly` : l'application ne passe jamais par ici.
 */
internal const val PROPRIETE_PUBLIC_ONLY = "moovie.publicOnly"

internal fun publicOnlyActif(): Boolean = System.getProperty(PROPRIETE_PUBLIC_ONLY) != null

/**
 * Vrai si l'adresse est routable sur l'Internet public. Sont refusées :
 * non spécifiée, bouclage, lien local, site local, privée (RFC 1918 et
 * fc00::/7), CGNAT (100.64.0.0/10), réservée, documentation, multicast,
 * IPv6 portant une IPv4 non publique (mappée, compatible, NAT64), NAT64 local
 * (64:ff9b:1::/48), 6to4, et le
 * relais 6to4 IPv4 (192.88.99.0/24).
 */
internal fun adressePublique(adresse: InetAddress): Boolean = when (adresse) {
    is Inet4Address -> ipv4Publique(adresse.address)
    is Inet6Address -> ipv6Publique(adresse.address)
    else -> false
}

private fun octet(b: Byte): Int = b.toInt() and 0xff

private fun ipv4Publique(a: ByteArray): Boolean {
    val o0 = octet(a[0])
    val o1 = octet(a[1])
    val o2 = octet(a[2])
    val o3 = octet(a[3])
    return when {
        o0 == 0 || o0 == 10 || o0 == 127 -> false
        o0 == 100 && o1 in 64..127 -> false
        o0 == 169 && o1 == 254 -> false
        o0 == 172 && o1 in 16..31 -> false
        o0 == 192 && o1 == 0 && o2 == 0 -> o3 == 9 || o3 == 10 // 192.0.0.0/24 sauf PCP et TURN anycast (RFC 7723, 8155)
        o0 == 192 && o1 == 0 && o2 == 2 -> false
        o0 == 192 && o1 == 88 && o2 == 99 -> false // relais 6to4 anycast (RFC 7526)
        o0 == 192 && o1 == 168 -> false
        o0 == 198 && (o1 == 18 || o1 == 19) -> false
        o0 == 198 && o1 == 51 && o2 == 100 -> false
        o0 == 203 && o1 == 0 && o2 == 113 -> false
        o0 >= 224 -> false // multicast, réservé, diffusion
        else -> true
    }
}

private fun ipv6Publique(a: ByteArray): Boolean {
    val g = IntArray(8) { (octet(a[2 * it]) shl 8) or octet(a[2 * it + 1]) }
    val debutNul = (0..4).all { g[it] == 0 }
    val mappee = debutNul && g[5] == 0xffff
    val compatible = debutNul && g[5] == 0
    val nat64 = g[0] == 0x64 && g[1] == 0xff9b && (2..5).all { g[it] == 0 }
    if (g[0] == 0x64 && g[1] == 0xff9b && g[2] == 1) return false // 64:ff9b:1::/48, NAT64 local (RFC 8215)
    // `::` et `::1` tombent ici aussi (compatible, 0.0.0.0 et 0.0.0.1).
    if (mappee || compatible || nat64) return ipv4Publique(a.copyOfRange(12, 16))
    return when {
        g[0] and 0xfe00 == 0xfc00 -> false // fc00::/7
        g[0] and 0xffc0 == 0xfe80 -> false // lien local
        g[0] and 0xffc0 == 0xfec0 -> false // site local, obsolète
        g[0] and 0xff00 == 0xff00 -> false // multicast
        g[0] == 0x0100 && g[1] == 0 && g[2] == 0 && g[3] == 0 -> false // 100::/64
        g[0] == 0x2001 && g[1] == 0x0db8 -> false // documentation
        g[0] == 0x2002 -> false // 6to4 : l'IPv4 embarquée n'est pas vérifiable ici
        else -> true
    }
}

/** Résolveur qui refuse tout nom dont une adresse n'est pas publique. */
internal class DnsPublic(private val delegue: Dns) : Dns {
    override fun lookup(hostname: String): List<InetAddress> {
        val adresses = delegue.lookup(hostname)
        val refusee = adresses.firstOrNull { !adressePublique(it) }
        if (refusee != null) {
            throw UnknownHostException("$hostname résout vers une adresse non publique")
        }
        return adresses
    }
}

/**
 * Fabrique de sockets qui refuse de se connecter à une adresse non publique.
 * Couvre ce que le résolveur ne voit pas : une IP littérale dans l'URL, ou dans
 * une redirection, est passée telle quelle à la connexion par OkHttp.
 */
internal class FabriqueSocketsPublics(
    private val base: SocketFactory = SocketFactory.getDefault(),
) : SocketFactory() {

    override fun createSocket(): Socket = object : Socket() {
        override fun connect(endpoint: SocketAddress, timeout: Int) {
            controle(endpoint)
            super.connect(endpoint, timeout)
        }

        override fun connect(endpoint: SocketAddress) {
            controle(endpoint)
            super.connect(endpoint)
        }
    }

    private fun controle(endpoint: SocketAddress) {
        val adresse = (endpoint as? InetSocketAddress)?.address
        if (adresse == null || !adressePublique(adresse)) {
            throw IOException("connexion refusée : adresse non publique")
        }
    }

    // OkHttp n'utilise que la forme sans argument ; les autres délèguent.
    override fun createSocket(host: String, port: Int): Socket = base.createSocket(host, port)
    override fun createSocket(host: String, port: Int, local: InetAddress, localPort: Int): Socket =
        base.createSocket(host, port, local, localPort)
    override fun createSocket(host: InetAddress, port: Int): Socket = base.createSocket(host, port)
    override fun createSocket(address: InetAddress, port: Int, local: InetAddress, localPort: Int): Socket =
        base.createSocket(address, port, local, localPort)
}
