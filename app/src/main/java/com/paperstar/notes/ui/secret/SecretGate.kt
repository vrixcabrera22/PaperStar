package com.paperstar.notes.ui.secret

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.widget.Toast
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.keyframes
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.paperstar.notes.data.SecretData
import com.paperstar.notes.secret.SecretJar
import com.paperstar.notes.secret.Vault
import com.paperstar.notes.ui.PsIcon
import com.paperstar.notes.ui.PsIcons
import com.paperstar.notes.ui.home.SecretJarArt
import com.paperstar.notes.ui.theme.Paper
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

fun Context.findActivity(): Activity? {
    var c: Context? = this
    while (c is ContextWrapper) { if (c is Activity) return c; c = c.baseContext }
    return null
}

/**
 * Shown instead of anything inside the Secret jar while it's locked: making a PIN the first time,
 * otherwise unlocking with the PIN or a fingerprint.
 */
@Composable
fun SecretGate(state: SecretJar.State, onBack: () -> Unit) {
    val c = Paper.colors
    Column(Modifier.fillMaxSize().statusBarsPadding().navigationBarsPadding()) {
        Row(
            Modifier.padding(horizontal = 12.dp, vertical = 8.dp).clip(RoundedCornerShape(10.dp)).clickable(onClick = onBack)
                .padding(vertical = 8.dp, horizontal = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            PsIcon(PsIcons.Back, null, c.accent, Modifier.size(20.dp))
            Text("Jars", color = c.accent, style = MaterialTheme.typography.titleMedium)
        }
        Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
            if (state == SecretJar.State.NEW) SetUpFlow() else UnlockFlow()
        }
    }
}

// ---------------- first time ----------------

@Composable
private fun SetUpFlow() {
    val c = Paper.colors
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    var step by remember { mutableIntStateOf(0) } // 0 intro, 1 make PIN, 2 type it again
    var first by remember { mutableStateOf("") }
    var error by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }

    when (step) {
        0 -> Column(
            Modifier.widthIn(max = 420.dp).verticalScroll(rememberScrollState()).padding(horizontal = 28.dp),
            horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            SecretJarArt(Modifier.width(110.dp))
            Text("Your Secret jar", style = MaterialTheme.typography.headlineMedium, color = c.ink)
            Text(
                "Keep private notes, pictures and files here. Everything inside is encrypted on this phone, and it opens only with your PIN or fingerprint.",
                color = c.muted, textAlign = TextAlign.Center,
            )
            Bullet("It's hidden: it isn't shown with your other jars. To open it, long-press the star next to “paper star” on the home screen.")
            Bullet("It locks when you leave it, when you leave the app, and after 1 minute without use.")
            Bullet("It's never searched, backed up, or shown in notifications.")
            Bullet("If you forget the PIN and fingerprint unlock is off, the only way back in is to erase the jar.")
            Text(
                "Good for Wi-Fi passwords, school portal logins and locker codes. For email, bank or GCash accounts, a password manager like Google Password Manager is still safer.",
                color = c.muted, style = MaterialTheme.typography.bodySmall, textAlign = TextAlign.Center,
            )
            Spacer(Modifier.height(4.dp))
            PrimaryButton("Make a 4-digit PIN") { step = 1 }
        }
        1 -> PinEntry(
            title = "Make a 4-digit PIN", subtitle = "You'll type it to open the Secret jar.", error = error, busy = false,
            onDone = { pin -> first = pin; error = null; step = 2 },
        )
        else -> PinEntry(
            title = "Type it again", subtitle = "To make sure it's right.", error = error, busy = busy,
            onDone = { pin ->
                if (pin != first) { error = "Those PINs didn't match. Make a new one."; first = ""; step = 1 }
                else {
                    busy = true
                    scope.launch {
                        try {
                            SecretJar.setUp(pin)
                            if (SecretJar.bioAvailable(ctx)) BioOffer.show.value = true
                        } catch (e: Exception) {
                            android.util.Log.e("SecretJar", "Setup failed", e)
                            Toast.makeText(ctx, "The Secret jar couldn't be set up on this phone.", Toast.LENGTH_LONG).show()
                            busy = false; step = 0
                        }
                    }
                }
            },
        )
    }
}

/** After the first PIN, offers fingerprint unlock (shown inside the open jar). */
object BioOffer { val show = kotlinx.coroutines.flow.MutableStateFlow(false) }

@Composable
fun BioOfferDialog() {
    val show by BioOffer.show.collectAsState()
    if (!show) return
    val ctx = LocalContext.current
    AlertDialog(
        onDismissRequest = { BioOffer.show.value = false },
        icon = { PsIcon(PsIcons.Fingerprint, null, Paper.colors.accent, Modifier.size(32.dp)) },
        title = { Text("Unlock with fingerprint too?") },
        text = { Text("Then you can open the Secret jar with your fingerprint, and still use the PIN any time. If you forget the PIN, your fingerprint still works.") },
        confirmButton = {
            TextButton(onClick = {
                BioOffer.show.value = false
                val act = ctx.findActivity() ?: return@TextButton
                SecretJar.enableBio(act) { msg -> Toast.makeText(ctx, msg ?: "Fingerprint unlock is on.", Toast.LENGTH_SHORT).show() }
            }) { Text("Turn on") }
        },
        dismissButton = { TextButton(onClick = { BioOffer.show.value = false }) { Text("Not now") } },
    )
}

@Composable
private fun Bullet(text: String) {
    val c = Paper.colors
    Row(Modifier.fillMaxWidth()) {
        Text("•  ", color = c.accent, fontWeight = FontWeight.Bold)
        Text(text, color = c.ink, style = MaterialTheme.typography.bodyMedium)
    }
}

// ---------------- unlocking ----------------

@Composable
private fun UnlockFlow() {
    val c = Paper.colors
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    var error by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    var waitUntil by remember { mutableLongStateOf(SecretJar.waitUntil()) }
    var now by remember { mutableLongStateOf(System.currentTimeMillis()) }
    var forgot by remember { mutableStateOf(false) }
    var confirmErase by remember { mutableStateOf(false) }
    var bioOn by remember { mutableStateOf(SecretJar.bioEnabled) }
    var shakeKey by remember { mutableIntStateOf(0) }
    val haptics = LocalHapticFeedback.current

    fun tryBio() {
        val act = ctx.findActivity() ?: return
        SecretJar.unlockWithBio(act, onInvalid = {
            bioOn = false
            error = "Fingerprints on this phone changed, so fingerprint unlock was turned off. Use your PIN."
        }) { /* the gate goes away by itself when the jar opens */ }
    }

    // Ask for the fingerprint right away when it's on.
    LaunchedEffect(Unit) { if (bioOn && waitUntil <= System.currentTimeMillis()) tryBio() }
    // Count down a wait after too many wrong PINs.
    LaunchedEffect(waitUntil) {
        while (waitUntil > System.currentTimeMillis()) { now = System.currentTimeMillis(); delay(250) }
        now = System.currentTimeMillis()
    }
    val waiting = waitUntil > now
    val waitText = if (waiting) {
        val s = ((waitUntil - now) / 1000.0).let { kotlin.math.ceil(it).toLong() }
        "Too many wrong tries. Try again in ${if (s >= 60) "${s / 60}:${"%02d".format(s % 60)}" else "$s s"}."
    } else null

    PinEntry(
        title = "Secret jar", subtitle = "Type your PIN", error = waitText ?: error, busy = busy, locked = waiting, shake = shakeKey,
        bioButton = if (bioOn) ({ tryBio() }) else null,
        footer = { TextButton(onClick = { forgot = true }) { Text("Forgot PIN?", color = c.muted) } },
        onDone = { pin ->
            busy = true
            scope.launch {
                when (val r = SecretJar.unlock(pin)) {
                    Vault.PinResult.Ok -> Unit
                    is Vault.PinResult.Wrong -> {
                        haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                        shakeKey++
                        waitUntil = r.waitUntil
                        error = when {
                            r.waitUntil > 0 -> null
                            r.triesBeforeWait in 1..2 -> "Wrong PIN. ${r.triesBeforeWait} more ${if (r.triesBeforeWait == 1) "try" else "tries"} before you have to wait."
                            else -> "Wrong PIN. Try again."
                        }
                    }
                    is Vault.PinResult.Wait -> waitUntil = r.until
                }
                busy = false
            }
        },
    )

    if (forgot) AlertDialog(
        onDismissRequest = { forgot = false },
        title = { Text("Forgot your PIN?") },
        text = {
            Text(
                if (bioOn) "Use your fingerprint to open the jar, then change the PIN from the jar's ⋯ menu.\n\nIf that doesn't work either, the only option is to erase the Secret jar and start over. There's no back door, because a back door would make it less safe."
                else "The only option is to erase the Secret jar and start over. Everything inside will be deleted for good. There's no back door, because a back door would make it less safe.",
            )
        },
        confirmButton = {
            if (bioOn) TextButton(onClick = { forgot = false; tryBio() }) { Text("Use fingerprint") }
            else TextButton(onClick = { forgot = false; confirmErase = true }) { Text("Erase Secret jar", color = c.danger) }
        },
        dismissButton = {
            Row {
                if (bioOn) TextButton(onClick = { forgot = false; confirmErase = true }) { Text("Erase", color = c.danger) }
                TextButton(onClick = { forgot = false }) { Text("Cancel") }
            }
        },
    )
    if (confirmErase) EraseDialog(onDismiss = { confirmErase = false })
}

@Composable
fun EraseDialog(onDismiss: () -> Unit) {
    val c = Paper.colors
    val ctx = LocalContext.current
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Erase the Secret jar?") },
        text = { Text("Every note, picture and file in the Secret jar will be deleted for good, and you'll make a new PIN. This can't be undone.") },
        confirmButton = {
            TextButton(onClick = {
                onDismiss()
                SecretJar.erase()
                Toast.makeText(ctx, "The Secret jar was erased.", Toast.LENGTH_SHORT).show()
            }) { Text("Erase everything", color = c.danger) }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}

/** Change the PIN while the jar is open: type the new one twice. */
@Composable
fun ChangePinDialog(onDismiss: () -> Unit) {
    val c = Paper.colors
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    var first by remember { mutableStateOf<String?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    Dialog(onDismissRequest = onDismiss, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Column(Modifier.fillMaxSize().background(c.bg).statusBarsPadding().navigationBarsPadding()) {
            Row(
                Modifier.padding(horizontal = 12.dp, vertical = 8.dp).clip(RoundedCornerShape(10.dp)).clickable(onClick = onDismiss)
                    .padding(vertical = 8.dp, horizontal = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                PsIcon(PsIcons.Close, null, c.accent, Modifier.size(20.dp))
                Text(" Cancel", color = c.accent, style = MaterialTheme.typography.titleMedium)
            }
            Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                PinEntry(
                    title = if (first == null) "New PIN" else "Type it again",
                    subtitle = if (first == null) "Make a new 4-digit PIN." else "To make sure it's right.",
                    error = error, busy = busy,
                    onDone = { pin ->
                        val f = first
                        when {
                            f == null -> { first = pin; error = null }
                            f != pin -> { first = null; error = "Those PINs didn't match. Make a new one." }
                            else -> {
                                busy = true
                                scope.launch {
                                    val ok = runCatching { SecretJar.changePin(pin) }.isSuccess
                                    Toast.makeText(ctx, if (ok) "PIN changed." else "The PIN couldn't be changed.", Toast.LENGTH_SHORT).show()
                                    onDismiss()
                                }
                            }
                        }
                    },
                )
            }
        }
    }
}

// ---------------- PIN pad ----------------

/** Four dots and a number pad. Calls [onDone] once 4 digits are typed, then clears. */
@Composable
private fun PinEntry(
    title: String,
    subtitle: String,
    error: String?,
    busy: Boolean,
    onDone: (String) -> Unit,
    locked: Boolean = false,
    shake: Int = 0,
    bioButton: (() -> Unit)? = null,
    footer: (@Composable () -> Unit)? = null,
) {
    val c = Paper.colors
    var pin by remember(title) { mutableStateOf("") }
    val offset = remember { Animatable(0f) }
    LaunchedEffect(shake) {
        if (shake > 0) {
            pin = ""
            offset.animateTo(0f, keyframes { durationMillis = 400; -14f at 60; 12f at 140; -9f at 220; 6f at 300; 0f at 400 })
        }
    }
    val enabled = !busy && !locked

    fun type(d: Char) {
        if (!enabled || pin.length >= SecretData.PIN_LENGTH) return
        pin += d
        if (pin.length == SecretData.PIN_LENGTH) { val p = pin; pin = ""; onDone(p) }
    }

    Column(
        Modifier.widthIn(max = 360.dp).padding(horizontal = 24.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Box(Modifier.size(56.dp).clip(CircleShape).background(c.accentSoft), contentAlignment = Alignment.Center) {
            PsIcon(PsIcons.Lock, null, c.accent, Modifier.size(26.dp))
        }
        Text(title, style = MaterialTheme.typography.headlineMedium, color = c.ink, modifier = Modifier.padding(top = 12.dp))
        Text(subtitle, color = c.muted, modifier = Modifier.padding(top = 4.dp))
        Row(
            Modifier.padding(top = 22.dp).offset { IntOffset(offset.value.dp.roundToPx(), 0) },
            horizontalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            repeat(SecretData.PIN_LENGTH) { i ->
                val filled = i < pin.length || busy
                Box(
                    Modifier.size(16.dp).clip(CircleShape).background(if (filled) c.accent else c.bg)
                        .border(2.dp, if (filled) c.accent else c.line, CircleShape),
                )
            }
        }
        Box(Modifier.height(48.dp).padding(top = 10.dp), contentAlignment = Alignment.TopCenter) {
            if (error != null) Text(error, color = c.danger, style = MaterialTheme.typography.bodySmall, textAlign = TextAlign.Center)
        }
        val rows = listOf("123", "456", "789")
        Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
            rows.forEach { r ->
                Row(horizontalArrangement = Arrangement.spacedBy(18.dp)) { r.forEach { d -> Key(d.toString(), enabled) { type(d) } } }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(18.dp)) {
                if (bioButton != null) IconKey(PsIcons.Fingerprint, "Unlock with fingerprint", !busy, bioButton) else Spacer(Modifier.size(KEY))
                Key("0", enabled) { type('0') }
                IconKey(PsIcons.Backspace, "Delete", enabled && pin.isNotEmpty()) { pin = pin.dropLast(1) }
            }
        }
        if (footer != null) Box(Modifier.padding(top = 8.dp)) { footer() }
    }
}

private val KEY = 72.dp

@Composable
private fun Key(label: String, enabled: Boolean, onClick: () -> Unit) {
    val c = Paper.colors
    Box(
        Modifier.size(KEY).clip(CircleShape).background(c.surface).border(1.dp, c.line, CircleShape)
            .clickable(enabled = enabled, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) { Text(label, fontSize = 28.sp, color = if (enabled) c.ink else c.muted) }
}

@Composable
private fun IconKey(icon: androidx.compose.ui.graphics.vector.ImageVector, desc: String, enabled: Boolean, onClick: () -> Unit) {
    val c = Paper.colors
    Box(Modifier.size(KEY).clip(CircleShape).clickable(enabled = enabled, onClick = onClick), contentAlignment = Alignment.Center) {
        PsIcon(icon, desc, if (enabled) c.accent else c.line, Modifier.size(28.dp))
    }
}

@Composable
private fun PrimaryButton(text: String, onClick: () -> Unit) {
    val c = Paper.colors
    Box(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).background(c.accent).clickable(onClick = onClick).padding(vertical = 14.dp),
        contentAlignment = Alignment.Center,
    ) { Text(text, color = c.accentInk, style = MaterialTheme.typography.titleMedium) }
}
