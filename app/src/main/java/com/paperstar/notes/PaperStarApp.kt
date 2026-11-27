package com.paperstar.notes

import android.app.Application
import android.content.Context
import com.paperstar.notes.data.Repository
import com.paperstar.notes.backup.Backup
import com.paperstar.notes.ocr.Recognizer
import com.paperstar.notes.reminders.Reminders
import com.paperstar.notes.secret.SecretJar
import com.paperstar.notes.secret.Vault
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.Dispatchers
import java.io.File

class PaperStarApp : Application() {
    val appScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    /** The Secret jar's encrypted notes and files: never backed up, decrypted copies only in the cache. */
    val vault: Vault by lazy { Vault(File(noBackupFilesDir, "vault"), File(cacheDir, "secret-open")) }
    val repo: Repository by lazy { Repository(filesDir, vault, appScope) }

    override fun onCreate() {
        super.onCreate()
        SecretJar.init(vault, repo, appScope)
        Recognizer(this, repo, appScope).start()
        Reminders.ensureChannel(this)
        Backup.load(this)
        // Keep alarms in step with the notes whenever a reminder is added, changed or removed.
        appScope.launch {
            var scheduled = emptySet<String>()
            repo.data.map { d -> d.notes.mapNotNull { n -> n.remindAt?.let { n.id to it } } }.distinctUntilChanged().collect {
                scheduled = Reminders.sync(this@PaperStarApp, repo.data.value, scheduled)
            }
        }
    }
}

/** A saved picture or file of a note, by its stored path (Secret jar files are decrypted on first use). */
fun Context.noteFile(path: String): File = (applicationContext as PaperStarApp).repo.fileOf(path)
