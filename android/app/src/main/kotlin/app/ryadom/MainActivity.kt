package app.ryadom

import android.Manifest
import android.content.Intent
import android.os.Build
import android.os.Bundle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.biometric.BiometricManager.Authenticators.BIOMETRIC_WEAK
import androidx.biometric.BiometricManager.Authenticators.DEVICE_CREDENTIAL
import androidx.biometric.BiometricPrompt
import androidx.core.content.ContextCompat
import androidx.fragment.app.FragmentActivity
import app.ryadom.core.Member
import app.ryadom.ui.Root

/** FragmentActivity нужна системному окну биометрии. */
class MainActivity : FragmentActivity() {
    private val model get() = (application as RyadomApplication).model
    private var afterMicrophone: (() -> Unit)? = null
    private var asking = false

    private val microphone = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        val next = afterMicrophone
        afterMicrophone = null
        if (granted) next?.invoke() else model.alert = "Разрешите микрофон в настройках телефона, чтобы вас было слышно."
    }
    private val permissions = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { model.permissionsChanged++ }

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        model.open(intent)
        setContent { Root(model, this) }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        model.open(intent)
    }

    override fun onStart() { super.onStart(); model.becameVisible(); model.permissionsChanged++ }
    override fun onStop() { model.becameHidden(); super.onStop() }

    /** Один раз после входа: без этого не будет ни уведомлений, ни голоса. */
    fun askForPermissions() = permissions.launch(
        listOfNotNull(Manifest.permission.RECORD_AUDIO, Manifest.permission.POST_NOTIFICATIONS.takeIf { Build.VERSION.SDK_INT >= 33 }).toTypedArray())

    fun call(member: Member) {
        if (model.calls.hasMicrophone) return model.calls.start(member)
        afterMicrophone = { model.calls.start(member) }
        microphone.launch(Manifest.permission.RECORD_AUDIO)
    }

    /** Если отпечаток или лицо не сработали, подойдёт код телефона: никто не останется перед закрытой дверью. */
    fun unlock(done: () -> Unit) {
        if (asking) return
        asking = true
        val prompt = BiometricPrompt(this, ContextCompat.getMainExecutor(this), object : BiometricPrompt.AuthenticationCallback() {
            override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult) { asking = false; done() }
            override fun onAuthenticationError(code: Int, message: CharSequence) {
                asking = false
                // На телефоне без блокировки экрана проверять нечем.
                if (code == BiometricPrompt.ERROR_NO_DEVICE_CREDENTIAL) done()
            }
        })
        prompt.authenticate(BiometricPrompt.PromptInfo.Builder().setTitle("Открыть семейный чат").setAllowedAuthenticators(BIOMETRIC_WEAK or DEVICE_CREDENTIAL).build())
    }
}
