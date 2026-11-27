package com.paperstar.notes.secret

import android.os.Build
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyPermanentlyInvalidatedException
import android.security.keystore.KeyProperties
import android.util.AtomicFile
import android.util.Base64
import com.paperstar.notes.data.Note
import com.paperstar.notes.data.SecretCrypto
import com.paperstar.notes.data.SecretData
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import java.io.File
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * The Secret jar's locked box. It lives in the app's no-backup folder, so Android never copies
 * it off the phone.
 *
 * One random data key encrypts the notes and files. That key is stored twice:
 *  - locked with the PIN (PBKDF2) and then again with a key kept in the Android Keystore,
 *    so the PIN only works on this phone and guesses can't be tried on a copy of the files;
 *  - optionally, locked with a second Keystore key that only a fingerprint can unlock.
 * The data key is kept in memory only while the jar is open.
 */
class Vault(private val dir: File, private val openDir: File) {

    @Serializable
    private data class Keys(
        val salt: String,
        val rounds: Int,
        val pinWrapped: String,
        val bioIv: String? = null,
        val bioWrapped: String? = null,
    )

    @Serializable
    private data class Tries(val failures: Int = 0, val waitUntil: Long = 0)

    sealed interface PinResult {
        data object Ok : PinResult
        data class Wrong(val triesBeforeWait: Int, val waitUntil: Long) : PinResult
        data class Wait(val until: Long) : PinResult
    }

    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    private val keysFile = AtomicFile(File(dir, "keys.json"))
    private val triesFile = AtomicFile(File(dir, "tries.json"))
    private val notesFile = AtomicFile(File(dir, "notes.bin"))
    private val filesDir = File(dir, "files")

    @Volatile private var key: ByteArray? = null
    @Volatile var lastActive: Long = System.currentTimeMillis()
        private set

    val isSetUp: Boolean get() = File(dir, "keys.json").exists()
    val isOpen: Boolean get() = key != null
    val bioEnabled: Boolean get() = readKeys()?.bioWrapped != null

    fun touch() { lastActive = System.currentTimeMillis() }

    // ---------------- keys ----------------

    private fun b64(b: ByteArray) = Base64.encodeToString(b, Base64.NO_WRAP)
    private fun unb64(s: String) = Base64.decode(s, Base64.NO_WRAP)

    private fun readKeys(): Keys? = try {
        if (!isSetUp) null else json.decodeFromString(Keys.serializer(), keysFile.readFully().decodeToString())
    } catch (e: Exception) { null }

    private fun writeKeys(k: Keys) = write(keysFile, json.encodeToString(Keys.serializer(), k).encodeToByteArray())

    private fun write(f: AtomicFile, bytes: ByteArray) {
        dir.mkdirs()
        val out = f.startWrite()
        try { out.write(bytes); f.finishWrite(out) } catch (e: Exception) { f.failWrite(out); throw e }
    }

    private val keyStore: KeyStore get() = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }

    private fun deviceKey(): SecretKey {
        (keyStore.getKey(DEVICE_KEY, null) as? SecretKey)?.let { return it }
        val gen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        gen.init(
            KeyGenParameterSpec.Builder(DEVICE_KEY, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build(),
        )
        return gen.generateKey()
    }

    /** Extra lock with the phone's Keystore key: IV + ciphertext. */
    private fun deviceSeal(plain: ByteArray): ByteArray {
        val c = Cipher.getInstance("AES/GCM/NoPadding").apply { init(Cipher.ENCRYPT_MODE, deviceKey()) }
        return c.iv + c.doFinal(plain)
    }

    private fun deviceOpen(blob: ByteArray): ByteArray {
        val c = Cipher.getInstance("AES/GCM/NoPadding").apply {
            init(Cipher.DECRYPT_MODE, deviceKey(), GCMParameterSpec(128, blob, 0, 12))
        }
        return c.doFinal(blob, 12, blob.size - 12)
    }

    private fun wrapWithPin(pin: String, dataKey: ByteArray, old: Keys?): Keys {
        val salt = SecretCrypto.randomBytes(16)
        val kek = SecretCrypto.keyFromPin(pin, salt)
        val wrapped = deviceSeal(SecretCrypto.seal(kek, dataKey))
        kek.fill(0)
        return Keys(b64(salt), SecretCrypto.PBKDF2_ROUNDS, b64(wrapped), old?.bioIv, old?.bioWrapped)
    }

    /** First time: makes the data key, locks it with [pin] and opens the jar (empty). */
    fun setUp(pin: String) {
        require(SecretData.isValidPin(pin))
        erase()
        dir.mkdirs()
        val dataKey = SecretCrypto.newKey()
        writeKeys(wrapWithPin(pin, dataKey, null))
        key = dataKey
        writeNotes(emptyList())
        touch()
    }

    fun changePin(pin: String) {
        require(SecretData.isValidPin(pin))
        val k = key ?: error("The Secret jar is locked")
        writeKeys(wrapWithPin(pin, k, readKeys()))
    }

    private fun readTries(): Tries = try {
        json.decodeFromString(Tries.serializer(), triesFile.readFully().decodeToString())
    } catch (e: Exception) { Tries() }

    private fun writeTries(t: Tries) = runCatching { write(triesFile, json.encodeToString(Tries.serializer(), t).encodeToByteArray()) }

    /** When the next PIN may be tried (0 if now). */
    fun waitUntil(): Long = readTries().waitUntil

    /** Checks the PIN. Slow (about half a second), so call it off the main thread. */
    fun unlock(pin: String, now: Long = System.currentTimeMillis()): PinResult {
        val tries = readTries()
        if (tries.waitUntil > now) return PinResult.Wait(tries.waitUntil)
        val k = readKeys() ?: return PinResult.Wrong(0, 0)
        val dataKey = try {
            val kek = SecretCrypto.keyFromPin(pin, unb64(k.salt), k.rounds)
            SecretCrypto.open(kek, deviceOpen(unb64(k.pinWrapped))).also { kek.fill(0) }
        } catch (e: Exception) { null }
        if (dataKey == null) {
            val failures = tries.failures + 1
            val wait = SecretData.waitAfter(failures)
            val until = if (wait > 0) now + wait else 0
            writeTries(Tries(failures, until))
            return PinResult.Wrong((SecretData.FREE_TRIES - failures).coerceAtLeast(0), until)
        }
        writeTries(Tries())
        key = dataKey
        touch()
        return PinResult.Ok
    }

    // ---------------- fingerprint ----------------

    private fun bioKey(create: Boolean): SecretKey? {
        (keyStore.getKey(BIO_KEY, null) as? SecretKey)?.let { return it }
        if (!create) return null
        val spec = KeyGenParameterSpec.Builder(BIO_KEY, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256)
            .setUserAuthenticationRequired(true)
            .setInvalidatedByBiometricEnrollment(true)
        if (Build.VERSION.SDK_INT >= 30) spec.setUserAuthenticationParameters(0, KeyProperties.AUTH_BIOMETRIC_STRONG)
        val gen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        gen.init(spec.build())
        return gen.generateKey()
    }

    /** A cipher for the fingerprint prompt that turns fingerprint unlock on. */
    fun bioEnrollCipher(): Cipher {
        keyStore.deleteEntry(BIO_KEY)
        return Cipher.getInstance("AES/GCM/NoPadding").apply { init(Cipher.ENCRYPT_MODE, bioKey(create = true)) }
    }

    /** After the fingerprint was accepted: store the data key locked with the fingerprint key. */
    fun bioEnrollFinish(c: Cipher) {
        val k = key ?: error("The Secret jar is locked")
        val wrapped = c.doFinal(k)
        writeKeys(readKeys()!!.copy(bioIv = b64(c.iv), bioWrapped = b64(wrapped)))
    }

    /**
     * A cipher for the fingerprint prompt that opens the jar, or null when fingerprint unlock is off
     * or stopped working because a fingerprint was added or removed on the phone (then it's turned off).
     */
    fun bioUnlockCipher(): Cipher? {
        val k = readKeys() ?: return null
        val iv = k.bioIv ?: return null
        return try {
            val bk = bioKey(create = false) ?: run { disableBio(); return null }
            Cipher.getInstance("AES/GCM/NoPadding").apply { init(Cipher.DECRYPT_MODE, bk, GCMParameterSpec(128, unb64(iv))) }
        } catch (e: KeyPermanentlyInvalidatedException) {
            disableBio(); null
        }
    }

    fun bioUnlockFinish(c: Cipher): Boolean {
        val k = readKeys() ?: return false
        val dataKey = try { c.doFinal(unb64(k.bioWrapped ?: return false)) } catch (e: Exception) { return false }
        writeTries(Tries())
        key = dataKey
        touch()
        return true
    }

    fun disableBio() {
        runCatching { keyStore.deleteEntry(BIO_KEY) }
        readKeys()?.let { writeKeys(it.copy(bioIv = null, bioWrapped = null)) }
    }

    // ---------------- notes ----------------

    private val notesSerializer = ListSerializer(Note.serializer())

    fun readNotes(): List<Note> {
        val k = key ?: error("The Secret jar is locked")
        if (!File(dir, "notes.bin").exists()) return emptyList()
        return json.decodeFromString(notesSerializer, SecretCrypto.open(k, notesFile.readFully()).decodeToString())
    }

    fun writeNotes(notes: List<Note>) {
        val k = key ?: return
        write(notesFile, SecretCrypto.seal(k, json.encodeToString(notesSerializer, notes).encodeToByteArray()))
    }

    // ---------------- files ----------------

    /**
     * Takes a plain file that was just saved for a secret note: encrypts it into the vault and
     * keeps the plain copy in the short-lived open folder for viewing. Returns false if the jar is locked.
     */
    @Synchronized
    fun adopt(plain: File, name: String): Boolean {
        val k = key ?: return false
        filesDir.mkdirs(); openDir.mkdirs()
        val enc = AtomicFile(File(filesDir, name))
        val out = enc.startWrite()
        try {
            plain.inputStream().buffered().use { SecretCrypto.encryptStream(k, it, out) }
            enc.finishWrite(out)
        } catch (e: Exception) {
            enc.failWrite(out); throw e
        }
        val open = File(openDir, name)
        if (!plain.renameTo(open)) { plain.copyTo(open, overwrite = true); plain.delete() }
        return true
    }

    /** The plain copy of a vault file, decrypted now if needed. Doesn't exist while the jar is locked. */
    @Synchronized
    fun openFile(name: String): File {
        val open = File(openDir, name)
        val k = key ?: return open
        if (open.exists()) return open
        val enc = File(filesDir, name)
        if (!enc.exists()) return open
        openDir.mkdirs()
        val tmp = File(openDir, "$name.part")
        try {
            enc.inputStream().buffered().use { input -> tmp.outputStream().use { SecretCrypto.decryptStream(k, input, it) } }
            tmp.renameTo(open)
        } catch (e: Exception) {
            tmp.delete()
        }
        return open
    }

    fun deleteFile(name: String) {
        File(filesDir, name).delete()
        File(openDir, name).delete()
    }

    /** Removes every decrypted copy. */
    fun wipeOpen() { openDir.deleteRecursively() }

    // ---------------- locking ----------------

    fun lock() {
        key?.fill(0)
        key = null
    }

    /** Forgot PIN: deletes everything in the Secret jar and its keys. There's no way back. */
    fun erase() {
        lock()
        runCatching { keyStore.deleteEntry(BIO_KEY) }
        runCatching { keyStore.deleteEntry(DEVICE_KEY) }
        dir.deleteRecursively()
        wipeOpen()
    }

    companion object {
        private const val DEVICE_KEY = "paperstar.secret.device"
        private const val BIO_KEY = "paperstar.secret.fingerprint"
        const val PATH_PREFIX = "secret/"
    }
}
