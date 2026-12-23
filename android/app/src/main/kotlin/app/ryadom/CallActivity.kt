package app.ryadom

import android.Manifest
import android.content.Intent
import android.os.Bundle
import android.os.PowerManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.LaunchedEffect
import app.ryadom.ui.CallScreen
import app.ryadom.ui.RyadomTheme

/** Экран звонка поверх блокировки. Переписка отсюда недоступна. */
class CallActivity : ComponentActivity() {
    private val model get() = (application as RyadomApplication).model
    private var proximity: PowerManager.WakeLock? = null
    private val microphone = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) model.calls.answer() else {
            model.alert = "Без микрофона вас не услышат. Разрешите его в настройках телефона."
            model.calls.hangUp()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        setShowWhenLockedCompat()
        setContent {
            RyadomTheme(model, isNight = true) {
                val call = model.calls.current
                if (call != null) CallScreen(call, model.calls, onAnswer = ::answer)
                LaunchedEffect(call == null) { if (call == null) finish() }
                val talking = call != null && !call.isIncomingRinging && !call.isSpeaker
                LaunchedEffect(talking) { darkenAtEar(talking) }
            }
        }
        consume(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        consume(intent)
    }

    private fun setShowWhenLockedCompat() {
        if (android.os.Build.VERSION.SDK_INT >= 27) { setShowWhenLocked(true); setTurnScreenOn(true) } else {
            @Suppress("DEPRECATION")
            window.addFlags(android.view.WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED or android.view.WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON)
        }
    }

    private fun consume(intent: Intent) {
        if (!intent.getBooleanExtra(ANSWER, false)) return
        intent.removeExtra(ANSWER)
        answer()
    }

    private fun answer() {
        if (model.calls.hasMicrophone) model.calls.answer() else microphone.launch(Manifest.permission.RECORD_AUDIO)
    }

    /** Во время разговора у уха экран гаснет, чтобы щека не нажимала кнопки. */
    private fun darkenAtEar(on: Boolean) {
        val power = getSystemService(PowerManager::class.java)
        if (on && proximity == null && power.isWakeLockLevelSupported(PowerManager.PROXIMITY_SCREEN_OFF_WAKE_LOCK)) {
            proximity = power.newWakeLock(PowerManager.PROXIMITY_SCREEN_OFF_WAKE_LOCK, "ryadom:ear").apply { acquire(4 * 60 * 60_000L) }
        } else if (!on) {
            proximity?.let { if (it.isHeld) it.release() }
            proximity = null
        }
    }

    override fun onDestroy() {
        darkenAtEar(false)
        super.onDestroy()
    }

    companion object { const val ANSWER = "answer" }
}
