package com.aardapeker.forklog

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The test vectors in PROTOCOL.md; the desktop app checks the same ones. */
class ProtocolTest {
    private fun hex(s: String) = ByteArray(s.length / 2) { s.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
    private fun ByteArray.hex() = joinToString("") { "%02x".format(it) }

    private val k = ByteArray(32) { it.toByte() }
    private val saltPhone = ByteArray(16) { (0xA0 + it).toByte() }
    private val saltPc = ByteArray(16) { (0xC0 + it).toByte() }

    @Test fun keys() {
        val (p2c, c2p) = Keys.derive(k, saltPhone, saltPc)
        assertEquals("88e47737c6b6517131a2e7e34e6f3912b2f7cd0281d17946b28b90a0047856a5", p2c.hex())
        assertEquals("e1998c0a56be98c4cb8fdf0b519e31a2518b10c74881d076117202c1cc5fe4dd", c2p.hex())
    }

    @Test fun frames() {
        val (p2c, c2p) = Keys.derive(k, saltPhone, saltPc)
        val hello = byteArrayOf(0) + """{"t":"hello","v":1,"device":"Test"}""".toByteArray()
        assertEquals(
            "958669c7018de725338dc232ba4f6bf585d8e569600b4d4d8f0cbaca782f8b24e5e0a0b62d66d962d2eacdd7f75465fdd4d54f85",
            Keys.seal(p2c, 0, hello).hex(),
        )
        val welcome = Keys.open(c2p, 0, hex("ae375273cd203b58bbf83bbbc657b43835926593c23541d6e3281eaf6297b5458eb76d2ee3c9"))
        assertEquals("""{"t":"welcome","v":1}""", String(welcome, 1, welcome.size - 1))
        assertArrayEquals(byteArrayOf(1, 0, 0, 0, 7) + "abc".toByteArray(), Keys.open(p2c, 1, hex("e194ebb6ab34a11b759736887448ca8ee672878d6788541c")))
    }

    @Test(expected = javax.crypto.AEADBadTagException::class)
    fun wrongCounterFails() {
        val (p2c, _) = Keys.derive(k, saltPhone, saltPc)
        Keys.open(p2c, 0, hex("e194ebb6ab34a11b759736887448ca8ee672878d6788541c"))
    }

    @Test fun pairing() {
        val p = Pairing.parse("forklog1://192.168.1.20:47100?k=AAECAwQFBgcICQoLDA0ODxAREhMUFRYXGBkaGxwdHh8&n=My%20Desk%27s%20PC")!!
        assertEquals("192.168.1.20", p.host)
        assertEquals(47100, p.port)
        assertArrayEquals(k, p.key)
        assertEquals("My Desk's PC", p.pcName)
        assertNull(Pairing.parse("forklog1://8.8.8.8:47100?k=AAECAwQFBgcICQoLDA0ODxAREhMUFRYXGBkaGxwdHh8"))
        assertNull(Pairing.parse("forklog1://192.168.1.20:47100?k=short"))
        assertNull(Pairing.parse("https://example.com"))
        assertTrue(Pairing.sameSubnet("192.168.1.20", "192.168.1.7", 24))
        assertTrue(!Pairing.sameSubnet("192.168.2.20", "192.168.1.7", 24))
    }

    @Test fun sources() {
        assertEquals("WhatsApp", Media.sourceOf("Android/media/com.whatsapp/WhatsApp/Media/WhatsApp Images/")!!.label)
        assertEquals("Camera", Media.sourceOf("DCIM/Camera/")!!.label)
        assertEquals("Downloads", Media.sourceOf("Download/")!!.label)
        val apps = Media.appFolders(listOf("Pictures/Telegram/", "Android/media/com.whatsapp/WhatsApp/Media/", "DCIM/Camera/", "Download/shift-brain/"))
        assertEquals(setOf("telegram", "whatsapp"), apps)
        assertEquals("Telegram", Media.sourceOf("Download/Telegram/", apps)!!.label)
        assertEquals("Downloads", Media.sourceOf("Download/shift-brain (1)/", apps)!!.label)
        assertEquals("Downloads", Media.sourceOf("Download/WhatsApp Chat with someone/", apps)!!.label)
        assertEquals(Media.sourceOf("Pictures/whatsapp/"), Media.sourceOf("Android/media/com.whatsapp/WhatsApp/Media/"))
        assertEquals("WhatsApp", Media.betterLabel("whatsapp", "WhatsApp"))
        assertEquals("Instagram", Media.sourceOf("Pictures/Instagram/")!!.label)
        assertEquals("Screenshots", Media.sourceOf("Pictures/Screenshots/")!!.label)
        assertNull(Media.sourceOf("Android/media/com.whatsapp/WhatsApp/Media/.Statuses/"))
        assertNull(Media.sourceOf("Android/media/com.whatsapp/WhatsApp/Media/WhatsApp Images/Private/"))
        assertNull(Media.sourceOf("Alarms/"))
        assertEquals("report.pdf", Media.safeName("../../etc/report.pdf"))
        assertEquals("file", Media.safeName("..."))
    }
}
