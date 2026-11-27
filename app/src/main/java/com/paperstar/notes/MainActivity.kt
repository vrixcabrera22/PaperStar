package com.paperstar.notes

import android.content.Intent
import android.content.IntentSender
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import com.paperstar.notes.backup.Backup
import com.paperstar.notes.reminders.Reminders
import com.paperstar.notes.secret.SecretJar
import com.paperstar.notes.ui.AppRoot
import com.paperstar.notes.ui.share.ShareInbox
import com.paperstar.notes.ui.theme.PaperStarTheme

class MainActivity : ComponentActivity() {
    private val repo get() = (application as PaperStarApp).repo
    private var stoppedAt = 0L

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        if (savedInstanceState == null) { ShareInbox.accept(intent); acceptReminder(intent) }
        setContent { PaperStarTheme { AppRoot(repo) } }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        ShareInbox.accept(intent)
        acceptReminder(intent)
    }

    /** A tapped reminder notification opens its note. */
    private fun acceptReminder(intent: Intent?) {
        intent?.getStringExtra(Reminders.EXTRA_NOTE)?.let { Reminders.openNote.value = it }
    }

    // The camera, picture picker, scanner and file picker are other apps opened for a result.
    // The Secret jar stays open while one of them is up, so what she picks can still be saved into it.
    @Deprecated("Called by the activity result APIs")
    override fun startActivityForResult(intent: Intent, requestCode: Int, options: Bundle?) {
        SecretJar.awaitingResult = true
        @Suppress("DEPRECATION") super.startActivityForResult(intent, requestCode, options)
    }

    @Deprecated("Called by the activity result APIs")
    override fun startIntentSenderForResult(
        intent: IntentSender, requestCode: Int, fillInIntent: Intent?, flagsMask: Int, flagsValues: Int, extraFlags: Int, options: Bundle?,
    ) {
        SecretJar.awaitingResult = true
        @Suppress("DEPRECATION") super.startIntentSenderForResult(intent, requestCode, fillInIntent, flagsMask, flagsValues, extraFlags, options)
    }

    override fun onStart() {
        super.onStart()
        // Away in a picker for over 10 minutes is the same as leaving the app.
        if (SecretJar.awaitingResult && stoppedAt > 0 && System.currentTimeMillis() - stoppedAt > AWAY_MS) SecretJar.lock()
    }

    override fun onResume() {
        super.onResume()
        // Any result has been delivered by now.
        SecretJar.awaitingResult = false
        SecretJar.touch()
    }

    override fun onStop() {
        super.onStop()
        stoppedAt = System.currentTimeMillis()
        repo.flush()
        // Leaving the app locks the Secret jar (unless she's just picking a picture or file for it).
        if (!SecretJar.awaitingResult && !isChangingConfigurations) SecretJar.lock()
        // Daily automatic backup, when it's on and a backup place has been chosen.
        val app = application as PaperStarApp
        Backup.autoIfDue(this, repo, app.appScope)
    }

    private companion object {
        const val AWAY_MS = 10 * 60_000L
    }
}
