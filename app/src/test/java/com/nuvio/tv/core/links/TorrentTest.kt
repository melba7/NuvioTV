package com.nuvio.tv.core.links

import java.security.MessageDigest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class TorrentTest {
    private val hash = "8107871b0e79e0fd9b67a1162c1da71a7e1320f9"

    @Test
    fun `a magnet tells the hash and the trackers`() {
        val torrent = Torrent.ofMagnet("magnet:?xt=urn:btih:${hash.uppercase()}&dn=a+b&tr=http%3A%2F%2Fone.invalid%2Fannounce&tr.1=udp%3A%2F%2Ftwo.invalid%3A80")
        assertEquals(Torrent(hash, listOf("http://one.invalid/announce", "udp://two.invalid:80")), torrent)
    }

    @Test
    fun `a hash in the short spelling is the same hash`() {
        val bits = hash.map { it.digitToInt(16).toString(2).padStart(4, '0') }.joinToString("")
        val short = bits.chunked(5).joinToString("") { "ABCDEFGHIJKLMNOPQRSTUVWXYZ234567"[it.toInt(2)].toString() }
        assertEquals(hash, Torrent.ofMagnet("magnet:?xt=urn:btih:$short")?.infoHash)
    }

    @Test
    fun `what is no magnet of a torrent is none`() {
        listOf(null, "", "magnet:?dn=a", "magnet:?xt=urn:btih:123", "https://site.invalid/?xt=urn:btih:$hash").forEach { assertNull(it, Torrent.ofMagnet(it)) }
        assertNull(Torrent.ofHash("0"))
    }

    @Test
    fun `the hash of a file is that of its part info, as it stands there`() {
        val info = "d6:lengthi734003200e4:name5:a.mkv12:piece lengthi1048576e6:pieces3:".toByteArray() + byteArrayOf(-1, 0, 101) + "e".toByteArray()
        val file = "d8:announce14:http://a.test/13:announce-listll14:http://a.test/el14:http://b.test/ee4:info".toByteArray() + info +
            "8:url-listle1:zi-1ee".toByteArray()
        val expected = MessageDigest.getInstance("SHA-1").digest(info).joinToString("") { "%02x".format(it) }
        assertEquals(Torrent(expected, listOf("http://a.test/", "http://b.test/")), Torrent.ofFile(file))
    }

    @Test
    fun `other and broken files are no torrents`() {
        val broken = listOf(
            "", "<html></html>", "d", "de", "d4:info", "d4:infod", "d4:infoe", "d4:info999999999999:ae", "d4:infoi1", "d99:infode", "i5e", "le", "d3:abc",
            "d4:infoi" + "1".repeat(99) + "ee", "d-1:ae",
        )
        broken.forEach { assertNull(it, Torrent.ofFile(it.toByteArray())) }
    }

    @Test
    fun `lists within lists without an end do not stop the app`() {
        assertNull(Torrent.ofFile(("d1:a" + "l".repeat(200_000)).toByteArray()))
    }
}
