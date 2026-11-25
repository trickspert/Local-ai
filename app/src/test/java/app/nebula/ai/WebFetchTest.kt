package app.nebula.ai

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.net.InetAddress
import java.net.URL

class WebFetchTest {
    private fun ip(s: String) = InetAddress.getByName(s)   // literal IPs: no DNS involved

    @Test fun blocksPrivateAndLocalAddresses() {
        for (a in listOf("127.0.0.1", "10.0.0.5", "192.168.1.1", "172.16.4.4", "169.254.1.1", "100.64.0.1", "0.0.0.0", "::1", "fd00::1", "fe80::1", "224.0.0.1"))
            assertFalse(a, WebFetch.isPublic(ip(a)))
    }

    @Test fun allowsPublicAddresses() {
        for (a in listOf("93.184.215.14", "1.1.1.1", "2606:4700:4700::1111", "100.128.0.1")) assertTrue(a, WebFetch.isPublic(ip(a)))
    }

    @Test(expected = IOException::class) fun rejectsHostThatResolvesPrivate() {
        WebFetch.checkPublic(URL("https://evil.example/")) { arrayOf(ip("192.168.0.1")) }
    }

    @Test(expected = IOException::class) fun rejectsNonHttpSchemes() { WebFetch.checkPublic(URL("file:///etc/passwd")) { arrayOf(ip("1.1.1.1")) } }

    @Test fun charsetFromHeaderOrMeta() {
        assertEquals("ISO-8859-1", WebFetch.charsetOf("text/html; charset=iso-8859-1", ByteArray(0)).name())
        assertEquals("windows-1252", WebFetch.charsetOf("text/html", "<meta charset=\"windows-1252\">".toByteArray()).name())
        assertEquals("UTF-8", WebFetch.charsetOf("text/html", "<p>hi</p>".toByteArray()).name())
        assertEquals("UTF-8", WebFetch.charsetOf("text/html; charset=bogus-xyz", ByteArray(0)).name())
    }
}
