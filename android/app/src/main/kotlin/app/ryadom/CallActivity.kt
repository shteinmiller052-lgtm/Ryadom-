package app.ryadom

import android.Manifest
import android.app.KeyguardManager
import android.app.PendingIntent
import android.app.PictureInPictureParams
import android.app.RemoteAction
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.drawable.Icon
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.util.Rational
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import app.ryadom.core.CallMachine
import app.ryadom.ui.CallScreen
import app.ryadom.ui.RyadomTheme
import app.ryadom.ui.SmallCall

/** Экран звонка поверх блокировки. Переписка отсюда недоступна. Видеозвонок сворачивается в маленькое окно поверх других приложений. */
class CallActivity : ComponentActivity() {
    private val model get() = (application as RyadomApplication).model
    private var proximity: PowerManager.WakeLock? = null
    private var isShown by mutableStateOf(false)
    private var isAsking = false
    private val keyguard get() = getSystemService(KeyguardManager::class.java)
    private val camera = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        isAsking = false
        if (granted) model.calls.toggleCamera() else model.calls.current?.hint = "Разрешите камеру в настройках телефона"
    }
    private val microphone = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        isAsking = false
        if (model.calls.hasMicrophone) model.calls.answer() else {
            model.refused = Permissions.Kind.Microphone // «Рядом» под экраном звонка предложит настройки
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
                if (call != null) { if (model.calls.isSmall) SmallCall(call) else CallScreen(call, model.calls, onShrink = ::shrink, onCamera = ::toggleCamera, onAnswer = ::answer) }
                BackHandler(call != null && !call.isIncomingRinging) { shrink() }
                LaunchedEffect(call == null) { if (call == null) finish() }
                // С видео телефон держат перед собой: экран не гаснет ни у уха, ни сам.
                val isVideo = call != null && (call.isCameraOn || call.isPeerCameraOn)
                LaunchedEffect(isVideo) { if (isVideo) window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON) else window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON) }
                LaunchedEffect(call?.let(::fitsSmall), call?.isMuted) { if (canBeSmall) runCatching { setPictureInPictureParams(small()) } }
                val talking = isShown && call != null && !call.isIncomingRinging && !call.isSpeaker && !isVideo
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
        val needed = listOfNotNull(Manifest.permission.RECORD_AUDIO.takeIf { !model.calls.hasMicrophone }, Manifest.permission.CAMERA.takeIf { model.calls.current?.isVideo == true && !model.calls.hasCamera })
        if (needed.isEmpty()) model.calls.answer() else { isAsking = true; microphone.launch(needed.toTypedArray()) } // без камеры ответить можно, без микрофона нет
    }

    private fun toggleCamera() { if (model.calls.hasCamera) model.calls.toggleCamera() else { isAsking = true; camera.launch(Manifest.permission.CAMERA) } }

    override fun onStart() { super.onStart(); isShown = true; model.calls.screenVisible(true) }
    override fun onStop() { isShown = false; if (!isChangingConfigurations) model.calls.screenVisible(false); super.onStop() }

    // Маленькое окно

    private val canBeSmall by lazy { packageManager.hasSystemFeature(PackageManager.FEATURE_PICTURE_IN_PICTURE) }
    private fun fitsSmall(call: CallCenter.Call) = (call.isCameraOn || call.isPeerCameraOn) && !call.isIncomingRinging && call.phase !is CallMachine.Phase.Ended

    private fun small(): PictureInPictureParams {
        val call = model.calls.current
        fun action(icon: Int, title: String, code: Int, name: String?) = RemoteAction(Icon.createWithResource(this, icon), title, title,
            PendingIntent.getBroadcast(this, code, Intent(this, CallActionReceiver::class.java).setAction(name), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT))
        return PictureInPictureParams.Builder().setAspectRatio(Rational(9, 16)).setActions(listOf(
            if (call?.isMuted == true) action(R.drawable.ic_mic_off, "Включить микрофон", 3, CallActionReceiver.MUTE) else action(R.drawable.ic_mic, "Выключить микрофон", 3, CallActionReceiver.MUTE),
            action(R.drawable.ic_hang_up, "Завершить звонок", 4, null),
        )).apply { if (Build.VERSION.SDK_INT >= 31) setAutoEnterEnabled(call != null && fitsSmall(call)).setSeamlessResizeEnabled(true) }.build()
    }

    private fun becomeSmall(): Boolean = canBeSmall && model.calls.current?.let(::fitsSmall) == true && !keyguard.isKeyguardLocked && runCatching { enterPictureInPictureMode(small()) }.getOrDefault(false)

    /** С Android 12 окно уменьшает сама система, раньше об этом просит приложение. */
    override fun onUserLeaveHint() {
        super.onUserLeaveHint()
        if (Build.VERSION.SDK_INT < 31 && !isAsking) becomeSmall()
    }

    override fun onPictureInPictureModeChanged(isInPictureInPictureMode: Boolean, newConfig: Configuration) {
        super.onPictureInPictureModeChanged(isInPictureInPictureMode, newConfig)
        model.calls.isSmall = isInPictureInPictureMode
    }

    /** Разговор продолжается, а на экране «Рядом»: видео в маленьком окне, у обычного звонка полоса сверху. */
    private fun shrink() {
        if (keyguard.isKeyguardLocked) return keyguard.requestDismissKeyguard(this, object : KeyguardManager.KeyguardDismissCallback() { override fun onDismissSucceeded() = shrink() })
        becomeSmall()
        startActivity(Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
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
        if (!isChangingConfigurations) model.calls.isSmall = false
        super.onDestroy()
    }

    companion object { const val ANSWER = "answer" }
}
