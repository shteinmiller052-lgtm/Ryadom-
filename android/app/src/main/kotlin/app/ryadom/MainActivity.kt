package app.ryadom

import android.Manifest
import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.result.PickVisualMediaRequest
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
    private val media = registerForActivityResult(ActivityResultContracts.PickMultipleVisualMedia(Attachments.LIMIT)) { picked(it, asFile = false) }
    private val documents = registerForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { picked(it, asFile = true) }
    private val photo = registerForActivityResult(ActivityResultContracts.TakePicture()) { taken -> model.newPhoto?.let { if (taken) picked(listOf(it), asFile = false) }; model.newPhoto = null }
    private val camera = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) shoot() else model.alert = "Разрешите камеру в настройках телефона, чтобы сделать снимок."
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

    // Ответ приходит и после поворота экрана, поэтому чат, для которого выбирали, помнит модель.
    private fun picked(uris: List<Uri>, asFile: Boolean) { model.pickingFor?.let { if (uris.isNotEmpty()) model.files.add(it, uris, asFile) } }
    private fun <T> choose(room: String, launcher: ActivityResultLauncher<T>, input: T) {
        model.pickingFor = room
        try { launcher.launch(input) } catch (e: ActivityNotFoundException) { model.alert = "На телефоне нет подходящего приложения." }
    }
    fun pickMedia(room: String) = choose(room, media, PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageAndVideo))
    fun pickFiles(room: String) = choose(room, documents, arrayOf("*/*"))
    fun takePhoto(room: String) {
        model.pickingFor = room
        if (checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) shoot() else camera.launch(Manifest.permission.CAMERA)
    }
    private fun shoot() { val room = model.pickingFor ?: return; val place = model.files.newPhoto(); model.newPhoto = place; choose(room, photo, place) }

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
        prompt.authenticate(BiometricPrompt.PromptInfo.Builder().setTitle("Открыть «Рядом»").setAllowedAuthenticators(BIOMETRIC_WEAK or DEVICE_CREDENTIAL).build())
    }
}
