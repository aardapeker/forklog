package com.aardapeker.forklog

import java.net.URLDecoder
import java.util.Base64

/** What the PC's QR code says: forklog1://<ipv4>:<port>?k=<base64url 32 bytes>&n=<PC name> */
data class Pairing(val host: String, val port: Int, val key: ByteArray, val pcName: String) {
    override fun toString() = "Pairing($pcName)" // never print the key

    companion object {
        private val PATTERN = Regex("""^forklog1://(\d{1,3}(?:\.\d{1,3}){3}):(\d{1,5})\?(.+)$""")

        fun parse(text: String): Pairing? {
            val m = PATTERN.matchEntire(text.trim()) ?: return null
            val host = m.groupValues[1]
            val octets = host.split('.').map { it.toInt() }
            if (octets.any { it > 255 } || !isPrivate(octets)) return null
            val port = m.groupValues[2].toInt().takeIf { it in 1024..65535 } ?: return null
            val params = m.groupValues[3].split('&').mapNotNull {
                val i = it.indexOf('=')
                if (i <= 0) null else it.substring(0, i) to URLDecoder.decode(it.substring(i + 1), "UTF-8")
            }.toMap()
            val key = try { Base64.getUrlDecoder().decode(params["k"] ?: return null) } catch (e: IllegalArgumentException) { return null }
            if (key.size != 32) return null
            val name = (params["n"] ?: "PC").filter { !it.isISOControl() }.take(40).ifBlank { "PC" }
            return Pairing(host, port, key, name)
        }

        /** Only home-network addresses: never a public IP from a stray QR code. */
        fun isPrivate(o: List<Int>) = o[0] == 10 || (o[0] == 172 && o[1] in 16..31) || (o[0] == 192 && o[1] == 168)

        fun ipv4(host: String): Int = host.split('.').fold(0) { acc, part -> (acc shl 8) or part.toInt() }

        fun sameSubnet(a: String, b: String, prefix: Int): Boolean {
            if (prefix !in 8..32) return false
            val mask = if (prefix == 32) -1 else (-1 shl (32 - prefix))
            return (ipv4(a) and mask) == (ipv4(b) and mask)
        }
    }
}
