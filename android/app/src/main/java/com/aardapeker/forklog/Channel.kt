package com.aardapeker.forklog

import java.io.DataInputStream
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.ByteBuffer
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/** Keys and frame sealing of PROTOCOL.md. Pure JVM, so it is unit-tested against the vectors. */
object Keys {
    const val MAGIC = "FKL1"

    fun hmac(key: ByteArray, msg: ByteArray): ByteArray =
        Mac.getInstance("HmacSHA256").run { init(SecretKeySpec(key, "HmacSHA256")); doFinal(msg) }

    /** (phone→PC, PC→phone) */
    fun derive(k: ByteArray, saltPhone: ByteArray, saltPc: ByteArray): Pair<ByteArray, ByteArray> {
        val prk = hmac(saltPhone + saltPc, k)
        return hmac(prk, "forklog1 phone->pc".toByteArray() + 1) to hmac(prk, "forklog1 pc->phone".toByteArray() + 1)
    }

    fun nonce(counter: Long): ByteArray = ByteBuffer.allocate(12).putInt(0).putLong(counter).array()

    fun seal(key: ByteArray, counter: Long, plain: ByteArray): ByteArray = gcm(Cipher.ENCRYPT_MODE, key, counter).doFinal(plain)

    fun open(key: ByteArray, counter: Long, sealed: ByteArray): ByteArray = gcm(Cipher.DECRYPT_MODE, key, counter).doFinal(sealed)

    private fun gcm(mode: Int, key: ByteArray, counter: Long) = Cipher.getInstance("AES/GCM/NoPadding").apply {
        init(mode, SecretKeySpec(key, "AES"), GCMParameterSpec(128, nonce(counter)))
    }
}

private operator fun ByteArray.plus(b: Int): ByteArray = this + byteArrayOf(b.toByte())

/** One encrypted, framed connection. Writes are thread-safe; reads happen on one thread. */
class Channel private constructor(
    private val input: DataInputStream,
    private val output: OutputStream,
    private val sendKey: ByteArray,
    private val recvKey: ByteArray,
) {
    private var sendCounter = 0L
    private var recvCounter = 0L

    sealed interface Frame
    class Json(val text: String) : Frame
    class Chunk(val id: Int, val data: ByteArray) : Frame

    fun sendJson(text: String) = send(byteArrayOf(0) + text.toByteArray(Charsets.UTF_8))

    fun sendChunk(id: Int, data: ByteArray, len: Int = data.size) {
        val plain = ByteBuffer.allocate(5 + len).put(1).putInt(id).put(data, 0, len).array()
        send(plain)
    }

    private fun send(plain: ByteArray) = synchronized(this) {
        val sealed = Keys.seal(sendKey, sendCounter++, plain)
        output.write(ByteBuffer.allocate(4).putInt(sealed.size).array())
        output.write(sealed)
        output.flush()
    }

    /** Blocks for the next frame. Any tampering throws, and the caller closes the connection. */
    fun read(): Frame {
        val len = input.readInt()
        if (len < 17 || len > MAX_FRAME) throw IOException("bad frame length")
        val sealed = ByteArray(len).also { input.readFully(it) }
        val plain = Keys.open(recvKey, recvCounter++, sealed)
        return when (plain[0].toInt()) {
            0 -> Json(String(plain, 1, plain.size - 1, Charsets.UTF_8))
            1 -> {
                if (plain.size < 5) throw IOException("bad chunk")
                Chunk(ByteBuffer.wrap(plain, 1, 4).int, plain.copyOfRange(5, plain.size))
            }
            else -> throw IOException("bad frame kind")
        }
    }

    companion object {
        const val MAX_FRAME = 1024 * 1024 + 64
        const val MAX_CHUNK = 256 * 1024

        /** The phone's side of the handshake. */
        fun phone(input: InputStream, output: OutputStream, k: ByteArray, random: SecureRandom = SecureRandom()): Channel {
            val saltPhone = ByteArray(16).also(random::nextBytes)
            output.write(Keys.MAGIC.toByteArray() + saltPhone)
            output.flush()
            val data = DataInputStream(input)
            val reply = ByteArray(20)
            try { data.readFully(reply) } catch (e: EOFException) { throw IOException("PC closed the handshake") }
            if (String(reply, 0, 4) != Keys.MAGIC) throw IOException("not a Forklog PC")
            val (p2c, c2p) = Keys.derive(k, saltPhone, reply.copyOfRange(4, 20))
            return Channel(data, output, sendKey = p2c, recvKey = c2p)
        }
    }
}
