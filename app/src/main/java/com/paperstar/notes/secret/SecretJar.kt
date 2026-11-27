package com.paperstar.notes.secret

import android.app.Activity
import android.content.Context
import android.hardware.biometrics.BiometricManager
import android.hardware.biometrics.BiometricPrompt
import android.os.Build
import android.os.CancellationSignal
import androidx.annotation.RequiresApi
import com.paperstar.notes.data.Repository
import com.paperstar.notes.data.SecretData
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import javax.crypto.Cipher

/**
 * Opens and locks the Secret jar. It locks when she leaves the jar, when the app goes to the
 * background, after a minute without a tap or an edit, and with "Lock now".
 */
object SecretJar {
    enum class State { NEW, LOCKED, OPEN }

    private val _state = MutableStateFlow(State.NEW)
    val state: StateFlow<State> = _state.asStateFlow()

    private lateinit var vault: Vault
    private lateinit var repo: Repository
    private lateinit var scope: CoroutineScope
    private var wipeJob: Job? = null

    /**
     * True while another app is open for a result we asked for (camera, picture picker, scanner,
     * file picker). The jar stays open then, so the picture can still be added to the secret note.
     */
    @Volatile var awaitingResult = false

    /** Decrypted copies of files are removed this long after locking (other apps may still be reading one). */
    private const val WIPE_DELAY_MS = 2 * 60_000L

    fun init(vault: Vault, repo: Repository, scope: CoroutineScope) {
        this.vault = vault; this.repo = repo; this.scope = scope
        vault.wipeOpen() // left over from last time the app was closed
        _state.value = if (vault.isSetUp) State.LOCKED else State.NEW
    }

    val isOpen: Boolean get() = _state.value == State.OPEN
    val bioEnabled: Boolean get() = vault.bioEnabled
    fun waitUntil(): Long = vault.waitUntil()
    fun idleFor(): Long = System.currentTimeMillis() - vault.lastActive
    fun touch() { if (isOpen) vault.touch() }

    private fun opened() {
        wipeJob?.cancel()
        repo.openSecret()
        _state.value = State.OPEN
    }

    /** First time: makes the PIN and opens the (empty) jar. */
    suspend fun setUp(pin: String) {
        withContext(Dispatchers.Default) { vault.setUp(pin) }
        opened()
    }

    suspend fun unlock(pin: String): Vault.PinResult {
        val r = withContext(Dispatchers.Default) { vault.unlock(pin) }
        if (r == Vault.PinResult.Ok) opened()
        return r
    }

    suspend fun changePin(pin: String) = withContext(Dispatchers.Default) { vault.changePin(pin) }

    fun lock() {
        if (_state.value != State.OPEN) return
        repo.lockSecret()
        _state.value = State.LOCKED
        com.paperstar.notes.ui.media.forgetSecretPictures()
        wipeJob?.cancel()
        wipeJob = scope.launch(Dispatchers.IO) {
            delay(WIPE_DELAY_MS)
            if (_state.value != State.OPEN) vault.wipeOpen()
        }
    }

    /** Forgot PIN: everything in the Secret jar is deleted, and it starts over. */
    fun erase() {
        wipeJob?.cancel()
        repo.eraseSecret()
        com.paperstar.notes.ui.media.forgetSecretPictures()
        _state.value = State.NEW
    }

    // ---------------- fingerprint ----------------

    /** Whether this phone has a strong fingerprint (or face) unlock set up that apps can use. Android 11+. */
    fun bioAvailable(ctx: Context): Boolean =
        Build.VERSION.SDK_INT >= 30 &&
            ctx.getSystemService(BiometricManager::class.java)
                ?.canAuthenticate(BiometricManager.Authenticators.BIOMETRIC_STRONG) == BiometricManager.BIOMETRIC_SUCCESS

    /** Turns on fingerprint unlock. Calls [done] with null when it worked, or a message. */
    fun enableBio(activity: Activity, done: (String?) -> Unit) {
        if (Build.VERSION.SDK_INT < 30) return done("Fingerprint unlock needs Android 11 or newer.")
        val cipher = try { vault.bioEnrollCipher() } catch (e: Exception) { return done("Fingerprint unlock isn't available on this phone.") }
        prompt(activity, cipher, "Turn on fingerprint unlock", "Touch the sensor to unlock your Secret jar with it", "Cancel",
            onOk = { c ->
                try { vault.bioEnrollFinish(c); done(null) } catch (e: Exception) { done("Fingerprint unlock couldn't be turned on.") }
            },
            onFail = { msg -> vault.disableBio(); done(msg ?: "Fingerprint unlock wasn't turned on.") },
        )
    }

    fun disableBio() = vault.disableBio()

    /**
     * Shows the fingerprint prompt to open the jar. Calls [done] with true when the jar opened.
     * If fingerprints on the phone changed, fingerprint unlock is turned off and [onInvalid] is called.
     */
    fun unlockWithBio(activity: Activity, onInvalid: () -> Unit, done: (Boolean) -> Unit) {
        if (Build.VERSION.SDK_INT < 30) return done(false)
        val cipher = vault.bioUnlockCipher() ?: return onInvalid()
        prompt(activity, cipher, "Unlock Secret jar", null, "Use PIN",
            onOk = { c -> if (vault.bioUnlockFinish(c)) { opened(); done(true) } else done(false) },
            onFail = { done(false) },
        )
    }

    @RequiresApi(30)
    private fun prompt(
        activity: Activity, cipher: Cipher, title: String, subtitle: String?, negative: String,
        onOk: (Cipher) -> Unit, onFail: (String?) -> Unit,
    ) {
        val exec = activity.mainExecutor
        val p = BiometricPrompt.Builder(activity)
            .setTitle(title)
            .apply { if (subtitle != null) setSubtitle(subtitle) }
            .setAllowedAuthenticators(BiometricManager.Authenticators.BIOMETRIC_STRONG)
            .setNegativeButton(negative, exec) { _, _ -> onFail(null) }
            .build()
        p.authenticate(BiometricPrompt.CryptoObject(cipher), CancellationSignal(), exec, object : BiometricPrompt.AuthenticationCallback() {
            override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult) {
                val c = result.cryptoObject?.cipher
                if (c != null) onOk(c) else onFail(null)
            }
            override fun onAuthenticationError(errorCode: Int, errString: CharSequence) {
                val quiet = errorCode == BiometricPrompt.BIOMETRIC_ERROR_USER_CANCELED || errorCode == BiometricPrompt.BIOMETRIC_ERROR_CANCELED
                onFail(if (quiet) null else errString.toString())
            }
        })
    }

    const val PIN_LENGTH = SecretData.PIN_LENGTH
}
