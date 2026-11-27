package com.paperstar.notes.data

import android.util.AtomicFile
import android.util.Log
import com.paperstar.notes.secret.Vault
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json
import java.io.File

/**
 * Keeps all jars and notes in memory and saves them to one JSON file in the app's
 * private storage. Writes are debounced and atomic, so a crash mid-save can't
 * corrupt the file.
 *
 * The Secret jar's notes are only fully in memory while it's unlocked; then they're also saved,
 * encrypted, to the [vault]. paperstar.json only ever holds stubs of them (see [SecretData]).
 */
class Repository(private val dir: File, private val vault: Vault, private val scope: CoroutineScope) {

    private val file = AtomicFile(File(dir, "paperstar.json"))
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    private val _data = MutableStateFlow(load(dir))
    val data: StateFlow<AppData> = _data.asStateFlow()

    /** Jar id -> number of new stars that still need to drop in on Home. */
    private val _drops = MutableStateFlow<Map<String, Int>>(emptyMap())
    val drops: StateFlow<Map<String, Int>> = _drops.asStateFlow()

    private var saveJob: Job? = null

    private fun load(dir: File): AppData {
        val raw = File(dir, "paperstar.json")
        val d = if (!raw.exists()) Seed.data() else try {
            json.decodeFromString(AppData.serializer(), file.readFully().decodeToString())
        } catch (e: Exception) {
            // Keep the unreadable file instead of overwriting the user's notes.
            raw.copyTo(File(dir, "paperstar.broken-${System.currentTimeMillis()}.json"), overwrite = true)
            Seed.data()
        }
        val withJar = SecretData.locked(SecretData.ensureJar(d))
        // Stubs without a vault (e.g. after Android restored this file on a new phone) point at nothing.
        return if (vault.isSetUp) withJar else SecretData.withoutSecret(withJar)
    }

    private fun persist() {
        saveJob?.cancel()
        saveJob = scope.launch(Dispatchers.IO) {
            delay(300)
            writeNow(_data.value)
        }
    }

    /** Save right away (called when the app goes to the background). */
    fun flush() {
        saveJob?.cancel()
        val snapshot = _data.value
        scope.launch(Dispatchers.IO) { writeNow(snapshot) }
    }

    @Synchronized
    private fun writeNow(d: AppData) {
        // Secret notes go to the vault, encrypted, and only while the jar is open.
        if (d.secretOpen && vault.isOpen) {
            try { vault.writeNotes(SecretData.secretNotes(d)) } catch (e: Exception) { Log.e("Repository", "Secret jar save failed", e) }
        }
        val out = file.startWrite()
        try {
            out.write(json.encodeToString(AppData.serializer(), SecretData.locked(d)).encodeToByteArray())
            file.finishWrite(out)
        } catch (e: Exception) {
            file.failWrite(out)
        }
    }

    /** All notes as JSON, for a backup (#36). The Secret jar's notes never leave the phone. */
    fun exportJson(): String =
        json.encodeToString(AppData.serializer(), SecretData.withoutSecret(SecretData.locked(_data.value)))

    /** Reads notes JSON from a backup. Throws if it isn't valid. */
    fun parse(text: String): AppData = json.decodeFromString(AppData.serializer(), text)

    /** Replaces every normal jar with restored notes and saves right away. The Secret jar stays as it is. */
    fun replaceAll(d: AppData) {
        lockSecret()
        saveJob?.cancel()
        val merged = SecretData.restore(_data.value, d)
        _data.value = merged
        writeNow(merged)
    }

    private fun edit(fn: (AppData) -> AppData) {
        _data.update {
            val next = fn(it)
            // While locked, nothing can put real content into a secret note.
            if (next.secretOpen) next else SecretData.locked(next)
        }
        if (_data.value.secretOpen) vault.touch()
        persist()
    }

    // ---- Secret jar ----
    /** Puts the decrypted secret notes in memory. Call right after the vault was unlocked. */
    fun openSecret() {
        val notes = vault.readNotes()
        _data.update { SecretData.unlocked(it, notes) }
    }

    /** Saves the secret notes to the vault, takes them out of memory and locks the vault. */
    fun lockSecret() {
        synchronized(this) {
            if (!_data.value.secretOpen && !vault.isOpen) return
            saveJob?.cancel()
            writeNow(_data.value)
            _data.update { SecretData.locked(it) }
            vault.lock()
        }
        persist()
    }

    /** Forgot PIN: deletes the Secret jar's notes, files and keys for good. */
    fun eraseSecret() {
        synchronized(this) {
            saveJob?.cancel()
            vault.erase()
            _data.update { SecretData.withoutSecret(it).copy(secretOpen = false) }
        }
        persist()
    }

    private fun isSecret(noteId: String) = SecretData.isSecretNote(_data.value, noteId)

    /** Moves a new file of a secret note into the vault, encrypted, and returns its new path. */
    private fun adoptPath(noteId: String, path: String): String {
        if (!isSecret(noteId) || path.startsWith(Vault.PATH_PREFIX)) return path
        val plain = File(dir, path)
        val name = path.substringAfterLast('/')
        return try {
            if (vault.adopt(plain, name)) Vault.PATH_PREFIX + name else { plain.delete(); path }
        } catch (e: Exception) {
            Log.e("Repository", "Couldn't encrypt $path", e)
            plain.delete(); path
        }
    }

    private fun deletePath(path: String) {
        if (path.startsWith(Vault.PATH_PREFIX)) vault.deleteFile(path.removePrefix(Vault.PATH_PREFIX))
        else File(dir, path).delete()
    }

    // ---- jars ----
    fun addFolder(name: String, colorKey: Int): Folder {
        val f = Folder(name = name.trim().ifEmpty { "Untitled jar" }, colorKey = colorKey)
        edit { it.copy(folders = it.folders + f) }
        return f
    }

    fun updateFolder(id: String, fn: (Folder) -> Folder) =
        edit { d -> d.copy(folders = d.folders.map { if (it.id == id) fn(it) else it }) }

    fun deleteFolder(id: String) {
        if (_data.value.folder(id)?.secret == true) return // the Secret jar can't be deleted
        removeFilesOf(_data.value.notes.filter { it.folderId == id })
        edit { d -> d.copy(folders = d.folders.filterNot { it.id == id }, notes = d.notes.filterNot { it.folderId == id }) }
    }

    /** Deletes the picture and attachment files that belong to these notes. */
    private fun removeFilesOf(notes: List<Note>) {
        val paths = notes.flatMap { n -> n.pictures.map { it.path } + n.files.map { it.path } + n.pages.mapNotNull { it.bg } }
        if (paths.isEmpty()) return
        scope.launch(Dispatchers.IO) { paths.forEach(::deletePath) }
    }

    // ---- notes ----
    fun addNote(folderId: String, title: String = ""): Note {
        val n = Note(folderId = folderId, title = title)
        edit { it.copy(notes = listOf(n) + it.notes) }
        _drops.update { it + (folderId to ((it[folderId] ?: 0) + 1)) }
        return n
    }

    fun updateNote(id: String, fn: (Note) -> Note) = edit { d ->
        d.copy(notes = d.notes.map { if (it.id == id) fn(it).copy(updatedAt = System.currentTimeMillis()) else it })
    }

    /** Pinning shouldn't count as an edit, so it keeps updatedAt. */
    fun togglePin(id: String) = edit { d ->
        d.copy(notes = d.notes.map { if (it.id == id) it.copy(pinned = !it.pinned) else it })
    }

    fun deleteNote(id: String) {
        removeFilesOf(_data.value.notes.filter { it.id == id })
        edit { d -> d.copy(notes = d.notes.filterNot { it.id == id }) }
    }

    // ---- pictures and files ----
    fun addPictures(noteId: String, pics: List<Picture>) {
        val kept = pics.map { it.copy(path = adoptPath(noteId, it.path)) }
        updateNote(noteId) { it.copy(pictures = it.pictures + kept) }
    }

    fun removePicture(noteId: String, picId: String) {
        val pic = _data.value.note(noteId)?.pictures?.firstOrNull { it.id == picId } ?: return
        updateNote(noteId) { it.copy(pictures = it.pictures.filterNot { p -> p.id == picId }) }
        scope.launch(Dispatchers.IO) { deletePath(pic.path) }
    }

    fun addFiles(noteId: String, files: List<Attachment>) {
        val kept = files.map { it.copy(path = adoptPath(noteId, it.path)) }
        updateNote(noteId) { it.copy(files = it.files + kept) }
    }

    fun removeFile(noteId: String, fileId: String) {
        val f = _data.value.note(noteId)?.files?.firstOrNull { it.id == fileId } ?: return
        updateNote(noteId) { it.copy(files = it.files.filterNot { a -> a.id == fileId }) }
        scope.launch(Dispatchers.IO) { deletePath(f.path) }
    }

    /** Where a saved picture or file is. Secret jar files are decrypted on first use. */
    fun fileOf(relativePath: String): File =
        if (relativePath.startsWith(Vault.PATH_PREFIX)) vault.openFile(relativePath.removePrefix(Vault.PATH_PREFIX))
        else File(dir, relativePath)

    // ---- handwritten pages ----
    /** A new note that starts with one blank page, ready for the pen. */
    fun addPenNote(folderId: String, title: String, paper: Paper = Paper.LINED): Note {
        val n = addNote(folderId, title)
        updateNote(n.id) { it.copy(pages = listOf(Page(paper = paper))) }
        return n
    }

    /** Inserts a page after [afterIndex] (or at the end) and returns its index. */
    fun insertPage(noteId: String, afterIndex: Int, paper: Paper): Int {
        var index = 0
        updateNote(noteId) { n ->
            index = (afterIndex + 1).coerceIn(0, n.pages.size)
            n.copy(pages = n.pages.toMutableList().apply { add(index, Page(paper = paper)) })
        }
        return index
    }

    fun updatePage(noteId: String, pageId: String, fn: (Page) -> Page) =
        updateNote(noteId) { n -> n.copy(pages = n.pages.map { if (it.id == pageId) fn(it) else it }) }

    fun deletePage(noteId: String, pageId: String) {
        val bg = _data.value.note(noteId)?.pages?.firstOrNull { it.id == pageId }?.bg
        updateNote(noteId) { n -> n.copy(pages = n.pages.filterNot { it.id == pageId }) }
        if (bg != null) scope.launch(Dispatchers.IO) { deletePath(bg) }
    }

    /** Adds pages to write on, each with a picture behind it (#11). Returns the index of the first one. */
    fun addPicturePages(noteId: String, bgs: List<PageBackground>): Int {
        val kept = bgs.map { it.copy(path = adoptPath(noteId, it.path)) }
        var first = 0
        updateNote(noteId) { n ->
            first = n.pages.size
            n.copy(pages = n.pages + kept.map { Page(paper = Paper.BLANK, height = it.height, bg = it.path) })
        }
        return first
    }

    /** Saves text read from a page, picture or PDF (#24). It isn't an edit, so updatedAt stays. */
    fun setRecognized(noteId: String, r: Recognized) = edit { d ->
        d.copy(notes = d.notes.map { n ->
            if (n.id != noteId) n else n.copy(recognized = pruneRecognized(n).filterNot { it.id == r.id } + r)
        })
    }

    fun consumeDrops(folderId: String) = _drops.update { it - folderId }
}
