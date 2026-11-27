package com.paperstar.notes.data

/**
 * Rules for the Secret jar's notes, kept free of Android so they can be tested.
 *
 * While the jar is locked its notes are only "stubs" in memory and in paperstar.json: the id,
 * the jar and the reminder time, so reminders still fire. Everything else lives encrypted in
 * the vault and is merged back in when the jar is unlocked.
 */
object SecretData {
    const val NAME = "Secret jar"
    const val PIN_LENGTH = 4
    /** Wrong PINs allowed before the first wait. */
    const val FREE_TRIES = 5
    const val FIRST_WAIT_MS = 30_000L
    private const val MAX_WAIT_MS = 60 * 60_000L
    /** Locks after this long without a tap or an edit. */
    const val IDLE_LOCK_MS = 60_000L

    fun secretIds(d: AppData): Set<String> = d.folders.filter { it.secret }.map { it.id }.toSet()

    fun isSecretNote(d: AppData, noteId: String): Boolean =
        d.note(noteId)?.let { it.folderId in secretIds(d) } == true

    /** What's left of a note while its jar is locked. */
    fun stub(n: Note) = Note(id = n.id, folderId = n.folderId, remindAt = n.remindAt, createdAt = 0, updatedAt = 0)

    /** The locked view: secret notes become stubs. This is also exactly what goes into paperstar.json. */
    fun locked(d: AppData): AppData {
        val s = secretIds(d)
        return d.copy(notes = d.notes.map { if (it.folderId in s) stub(it) else it }, secretOpen = false)
    }

    /** The full secret notes, for the encrypted vault file. */
    fun secretNotes(d: AppData): List<Note> {
        val s = secretIds(d)
        return d.notes.filter { it.folderId in s }
    }

    /** Puts the decrypted notes back in place of the stubs. */
    fun unlocked(d: AppData, notes: List<Note>): AppData {
        val s = secretIds(d)
        val jar = s.firstOrNull() ?: return d
        return d.copy(notes = d.notes.filterNot { it.folderId in s } + notes.map { it.copy(folderId = jar) }, secretOpen = true)
    }

    /** Everything but the Secret jar's notes, for backups. */
    fun withoutSecret(d: AppData): AppData {
        val s = secretIds(d)
        return d.copy(notes = d.notes.filterNot { it.folderId in s })
    }

    /** Makes sure there is exactly one Secret jar (older data has none). */
    fun ensureJar(d: AppData): AppData {
        val jars = d.folders.filter { it.secret }
        if (jars.size == 1) return d
        if (jars.isEmpty()) return d.copy(folders = d.folders + Folder(name = NAME, colorKey = 4, secret = true))
        val keep = jars.first().id
        val drop = jars.drop(1).map { it.id }.toSet()
        return d.copy(
            folders = d.folders.filterNot { it.id in drop },
            notes = d.notes.map { if (it.folderId in drop) it.copy(folderId = keep) else it },
        )
    }

    /**
     * A restored backup replaces every normal jar, but the Secret jar stays as it is on this phone:
     * its folder and its (locked) notes are kept, and any Secret jar in the backup is ignored.
     */
    fun restore(current: AppData, backup: AppData): AppData {
        val mine = current.folders.filter { it.secret }
        val mineIds = mine.map { it.id }.toSet()
        val theirs = secretIds(backup)
        return ensureJar(
            backup.copy(
                folders = backup.folders.filterNot { it.secret } + mine,
                notes = backup.notes.filterNot { it.folderId in theirs } + current.notes.filter { it.folderId in mineIds },
                secretOpen = false,
            ),
        )
    }

    /** How long to wait after this many wrong PINs in a row: none for the first 5, then 30 s, doubling, up to an hour. */
    fun waitAfter(failures: Int): Long {
        if (failures < FREE_TRIES) return 0
        val extra = (failures - FREE_TRIES).coerceAtMost(7)
        return (FIRST_WAIT_MS shl extra).coerceAtMost(MAX_WAIT_MS)
    }

    fun isValidPin(pin: String) = pin.length == PIN_LENGTH && pin.all { it in '0'..'9' }
}
