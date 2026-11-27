package com.paperstar.notes

import com.paperstar.notes.data.AppData
import com.paperstar.notes.data.Folder
import com.paperstar.notes.data.Note
import com.paperstar.notes.data.SecretCrypto
import com.paperstar.notes.data.SecretData
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import kotlin.random.Random

class SecretCryptoTest {
    private val key = SecretCrypto.newKey()

    private fun enc(plain: ByteArray, k: ByteArray = key) =
        ByteArrayOutputStream().also { SecretCrypto.encryptStream(k, ByteArrayInputStream(plain), it) }.toByteArray()

    private fun dec(blob: ByteArray, k: ByteArray = key) =
        ByteArrayOutputStream().also { SecretCrypto.decryptStream(k, ByteArrayInputStream(blob), it) }.toByteArray()

    @Test fun sealAndOpen() {
        val msg = "wifi: hunter2".encodeToByteArray()
        val blob = SecretCrypto.seal(key, msg)
        assertFalse(String(blob).contains("hunter2"))
        assertArrayEquals(msg, SecretCrypto.open(key, blob))
    }

    @Test fun wrongKeyOrChangedBytesFail() {
        val blob = SecretCrypto.seal(key, "secret".encodeToByteArray())
        assertThrows { SecretCrypto.open(SecretCrypto.newKey(), blob) }
        val bad = blob.copyOf().also { it[it.size - 1] = (it[it.size - 1] + 1).toByte() }
        assertThrows { SecretCrypto.open(key, bad) }
    }

    @Test fun filesOfEverySizeRoundTrip() {
        val c = SecretCrypto.CHUNK
        for (n in listOf(0, 1, 100, c - 1, c, c + 1, 2 * c, 3 * c + 17)) {
            val plain = Random(n).nextBytes(n)
            val blob = enc(plain)
            assertTrue(SecretCrypto.isEncryptedFile(blob))
            assertArrayEquals("size $n", plain, dec(blob))
        }
    }

    @Test fun cutOffOrChangedFilesFail() {
        val c = SecretCrypto.CHUNK
        val plain = Random(1).nextBytes(2 * c + 5)
        val blob = enc(plain)
        // drop the last chunk entirely: ends right after a full chunk
        assertThrows { dec(blob.copyOf(12 + 2 * (c + 16))) }
        // cut in the middle
        assertThrows { dec(blob.copyOf(blob.size - 3)) }
        // flip one byte
        assertThrows { dec(blob.copyOf().also { it[100] = (it[100] + 1).toByte() }) }
        // wrong key
        assertThrows { dec(blob, SecretCrypto.newKey()) }
        // not encrypted at all
        assertThrows { dec(plain) }
    }

    @Test fun pinKeysDependOnPinAndSalt() {
        val salt = SecretCrypto.randomBytes(16)
        val a = SecretCrypto.keyFromPin("1234", salt, 1000)
        assertArrayEquals(a, SecretCrypto.keyFromPin("1234", salt, 1000))
        assertFalse(a.contentEquals(SecretCrypto.keyFromPin("1235", salt, 1000)))
        assertFalse(a.contentEquals(SecretCrypto.keyFromPin("1234", SecretCrypto.randomBytes(16), 1000)))
        assertEquals(32, a.size)
    }

    private fun assertThrows(block: () -> Unit) {
        try { block() } catch (e: Exception) { return }
        fail("expected an exception")
    }
}

class SecretDataTest {
    private val bio = Folder(name = "Biology")
    private val vault = Folder(name = "Secret jar", secret = true)
    private val normal = Note(folderId = bio.id, title = "Cells", body = "nucleus")
    private val hidden = Note(folderId = vault.id, title = "Wi-Fi", body = "password123", tags = listOf("home"), remindAt = 5000)
    private val open = AppData(folders = listOf(bio, vault), notes = listOf(normal, hidden), secretOpen = true)

    @Test fun lockingLeavesOnlyStubs() {
        val locked = SecretData.locked(open)
        assertFalse(locked.secretOpen)
        val stub = locked.note(hidden.id)!!
        assertEquals("", stub.title); assertEquals("", stub.body); assertTrue(stub.tags.isEmpty())
        assertEquals(5000L, stub.remindAt) // reminders still fire while locked
        assertEquals(normal, locked.note(normal.id))
    }

    @Test fun unlockingPutsNotesBack() {
        val locked = SecretData.locked(open)
        val back = SecretData.unlocked(locked, SecretData.secretNotes(open))
        assertTrue(back.secretOpen)
        assertEquals(hidden, back.note(hidden.id))
        assertEquals(2, back.notes.size)
    }

    @Test fun backupsLeaveSecretNotesOut() {
        val b = SecretData.withoutSecret(open)
        assertEquals(listOf(normal), b.notes)
    }

    @Test fun restoreKeepsThisPhonesSecretJar() {
        val current = SecretData.locked(open)
        val otherSecret = Folder(name = "Secret jar", secret = true)
        val backup = AppData(
            folders = listOf(Folder(name = "Math"), otherSecret),
            notes = listOf(Note(folderId = otherSecret.id, title = "theirs")),
        )
        val r = SecretData.restore(current, backup)
        assertEquals(listOf(vault.id), r.folders.filter { it.secret }.map { it.id })
        assertTrue(r.notes.none { it.title == "theirs" })
        assertTrue(r.notes.any { it.id == hidden.id })
        assertTrue(r.folders.none { it.id == bio.id })
    }

    @Test fun thereIsAlwaysExactlyOneSecretJar() {
        val none = SecretData.ensureJar(AppData(folders = listOf(bio)))
        assertEquals(1, none.folders.count { it.secret })
        val second = Folder(name = "x", secret = true)
        val two = SecretData.ensureJar(AppData(folders = listOf(vault, second), notes = listOf(Note(folderId = second.id))))
        assertEquals(listOf(vault.id), two.folders.filter { it.secret }.map { it.id })
        assertEquals(vault.id, two.notes.single().folderId)
    }

    @Test fun waitsGrowAfterFiveWrongPins() {
        for (i in 0 until SecretData.FREE_TRIES) assertEquals(0L, SecretData.waitAfter(i))
        assertEquals(30_000L, SecretData.waitAfter(5))
        assertEquals(60_000L, SecretData.waitAfter(6))
        assertEquals(120_000L, SecretData.waitAfter(7))
        assertEquals(3_600_000L, SecretData.waitAfter(50))
    }

    @Test fun pinsAreFourDigits() {
        assertTrue(SecretData.isValidPin("0420"))
        assertFalse(SecretData.isValidPin("123"))
        assertFalse(SecretData.isValidPin("12a4"))
        assertFalse(SecretData.isValidPin("12345"))
    }
}
