package fr.moovie.tv.data.net

import java.net.InetAddress
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

class DnsCacheTest {

    private val ip = listOf(InetAddress.getByName("104.26.11.203"))

    @Test
    fun `une entrée expire après le TTL`() {
        var t = 0L
        val cache = DnsCache(ttlMs = 1000, maxEntries = 10, now = { t })
        cache.put("a.test", ip)
        t = 999
        assertEquals(ip, cache.get("a.test"))
        t = 1000
        assertNull(cache.get("a.test"))
        assertEquals(0, cache.size())
    }

    @Test
    fun `le cache est borné et évince la plus ancienne`() {
        val cache = DnsCache(ttlMs = 1000, maxEntries = 3, now = { 0L })
        for (i in 1..5) cache.put("h$i.test", ip)
        assertEquals(3, cache.size())
        assertNull(cache.get("h1.test"))
        assertNull(cache.get("h2.test"))
        assertNotNull(cache.get("h5.test"))
    }

    @Test
    fun `une liste vide n'est pas mémorisée`() {
        val cache = DnsCache(now = { 0L })
        cache.put("a.test", emptyList())
        assertNull(cache.get("a.test"))
    }
}
