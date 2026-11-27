package com.paperstar.notes.data

import java.io.EOFException
import java.io.InputStream
import java.io.OutputStream
import java.nio.ByteBuffer
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

/**
 * The Secret jar's encryption, in plain Java so it can be tested without a phone.
 * Everything uses AES-256-GCM, which also detects any change to the encrypted bytes
 * (and a wrong key or PIN).
 */
object SecretCrypto {
    private const val TAG_BITS = 128
    private const val TAG = 16
    private const val IV = 12
    private val random = SecureRandom()

    /** Magic bytes at the start of a sealed blob and of an encrypted file. */
    private val BLOB = byteArrayOf('P'.code.toByte(), 'S'.code.toByte(), 'B'.code.toByte(), '1'.code.toByte())
    private val FILE = byteArrayOf('P'.code.toByte(), 'S'.code.toByte(), 'F'.code.toByte(), '1'.code.toByte())

    /** Plain bytes per chunk in an encrypted file, so big PDFs never need to fit in memory. */
    const val CHUNK = 64 * 1024

    const val PBKDF2_ROUNDS = 120_000

    fun randomBytes(n: Int): ByteArray = ByteArray(n).also { random.nextBytes(it) }

    fun newKey(): ByteArray = randomBytes(32)

    /** Turns a PIN into a key. Slow on purpose, so each guess costs time. */
    fun keyFromPin(pin: String, salt: ByteArray, rounds: Int = PBKDF2_ROUNDS): ByteArray {
        val spec = PBEKeySpec(pin.toCharArray(), salt, rounds, 256)
        try {
            return SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded
        } finally {
            spec.clearPassword()
        }
    }

    private fun gcm(mode: Int, key: ByteArray, iv: ByteArray, aad: ByteArray? = null): Cipher =
        Cipher.getInstance("AES/GCM/NoPadding").apply {
            init(mode, SecretKeySpec(key, "AES"), GCMParameterSpec(TAG_BITS, iv))
            if (aad != null) updateAAD(aad)
        }

    /** Encrypts a small piece of data: magic + IV + ciphertext. */
    fun seal(key: ByteArray, plain: ByteArray): ByteArray {
        val iv = randomBytes(IV)
        return BLOB + iv + gcm(Cipher.ENCRYPT_MODE, key, iv, BLOB).doFinal(plain)
    }

    /** Opens what [seal] made. Throws if the key is wrong or the data was changed. */
    fun open(key: ByteArray, blob: ByteArray): ByteArray {
        require(blob.size >= BLOB.size + IV + TAG && blob.copyOfRange(0, BLOB.size).contentEquals(BLOB)) { "Not a sealed blob" }
        val iv = blob.copyOfRange(BLOB.size, BLOB.size + IV)
        return gcm(Cipher.DECRYPT_MODE, key, iv, BLOB).doFinal(blob, BLOB.size + IV, blob.size - BLOB.size - IV)
    }

    fun isEncryptedFile(head: ByteArray): Boolean = head.size >= FILE.size && head.copyOfRange(0, FILE.size).contentEquals(FILE)

    /**
     * Encrypts a stream in chunks. Each chunk has its own IV (a random file prefix plus the
     * chunk number) and is marked as last or not, so chunks can't be reordered, dropped
     * or cut off without it being noticed. The last chunk is the one shorter than [CHUNK],
     * and may be empty.
     */
    fun encryptStream(key: ByteArray, input: InputStream, output: OutputStream) {
        val prefix = randomBytes(8)
        output.write(FILE); output.write(prefix)
        val buf = ByteArray(CHUNK)
        var index = 0
        while (true) {
            val n = readFully(input, buf)
            val last = n < CHUNK
            output.write(gcm(Cipher.ENCRYPT_MODE, key, chunkIv(prefix, index), aad(last)).doFinal(buf, 0, n))
            if (last) break
            index++
        }
        output.flush()
    }

    /** Decrypts what [encryptStream] made. Throws if anything was changed, cut off or the key is wrong. */
    fun decryptStream(key: ByteArray, input: InputStream, output: OutputStream) {
        val head = ByteArray(FILE.size + 8)
        if (readFully(input, head) != head.size || !isEncryptedFile(head)) throw IllegalArgumentException("Not an encrypted file")
        val prefix = head.copyOfRange(FILE.size, head.size)
        val buf = ByteArray(CHUNK + TAG)
        var index = 0
        while (true) {
            val n = readFully(input, buf)
            if (n < TAG) throw EOFException("The encrypted file is cut off")
            // A full chunk is never the last one, so a file cut right after one fails on the next read.
            val last = n < buf.size
            output.write(gcm(Cipher.DECRYPT_MODE, key, chunkIv(prefix, index), aad(last)).doFinal(buf, 0, n))
            if (last) break
            index++
        }
        output.flush()
    }

    private fun chunkIv(prefix: ByteArray, index: Int): ByteArray =
        ByteBuffer.allocate(IV).put(prefix).putInt(index).array()

    private fun aad(last: Boolean) = FILE + byteArrayOf(if (last) 1 else 0)

    private fun readFully(input: InputStream, buf: ByteArray): Int {
        var off = 0
        while (off < buf.size) {
            val r = input.read(buf, off, buf.size - off)
            if (r < 0) break
            off += r
        }
        return off
    }
}
