package app.ryadom

import android.Manifest
import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Bundle
import android.os.SystemClock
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

    private val microphone = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { answers ->
        val next = afterMicrophone
        afterMicrophone = null
        when {
            answers[Manifest.permission.RECORD_AUDIO] == false -> model.refused = Permissions.Kind.Microphone
            answers[Manifest.permission.CAMERA] == false -> model.refused = Permissions.Kind.Camera
            else -> next?.invoke()
        }
    }
    private val media = registerForActivityResult(ActivityResultContracts.PickMultipleVisualMedia(Attachments.LIMIT)) { picked(it, asFile = false) }
    private val documents = registerForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { picked(it, asFile = true) }
    private val photo = registerForActivityResult(ActivityResultContracts.TakePicture()) { taken -> model.newPhoto?.let { if (taken) picked(listOf(it), asFile = false) }; model.newPhoto = null }
    private val camera = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) shoot() else model.refused = Permissions.Kind.Camera
    }
    private val question = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        val kind = model.asking ?: return@registerForActivityResult
        model.asking = null
        // Ответ без вопроса на экране приходит мгновенно: значит, запретили раньше и телефон больше не спрашивает.
        val isRefused = !granted && SystemClock.elapsedRealtime() - askedAt < 800 && !shouldShowRequestPermissionRationale(model.permissions.question(kind) ?: "")
        if (isRefused) model.blocked = kind else model.permissions.answered(kind)
        model.permissionsChanged++
    }
    private val page = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        model.asking?.let { model.permissions.answered(it) }
        model.asking = null
        model.permissionsChanged++
    }
    private var askedAt = 0L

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

    /** Системный вопрос, а если его нет, страница настроек, где разрешение включают руками. */
    fun ask(kind: Permissions.Kind) {
        if (model.asking != null) return
        val permission = model.permissions.question(kind)
        if (permission == null) {
            if (kind == Permissions.Kind.Notifications) { model.blocked = kind; return }
            model.asking = kind
            try { page.launch(model.permissions.page(kind)) } catch (e: ActivityNotFoundException) { model.asking = null; model.permissions.answered(kind) }
        } else {
            model.asking = kind
            askedAt = SystemClock.elapsedRealtime()
            question.launch(permission)
        }
    }
    fun openSettings(kind: Permissions.Kind) =
        try { startActivity(model.permissions.page(kind)) } catch (e: ActivityNotFoundException) { model.alert = "Телефон не открыл эту настройку. Найдите «Рядом» в настройках приложений." }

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

    private val installs = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { if (model.updates.canInstall) model.updates.install() }
    /** Первый раз Android просит разрешить «Рядом» ставить обновления. */
    fun update() {
        if (model.calls.current != null) { model.alert = "Обновление перезапустит приложение. Сначала закончите разговор."; return }
        if (model.updates.canInstall) model.updates.install() else try { installs.launch(model.updates.permission()) } catch (e: ActivityNotFoundException) { model.updates.install() }
    }

    /** Можно ли записать голосовое прямо сейчас. Если микрофон ещё не разрешён, спрашивает. */
    fun canRecord(): Boolean {
        if (model.calls.current != null) { model.alert = "Сейчас идёт разговор. Голосовое можно записать после него."; return false }
        if (!model.calls.hasMicrophone) { afterMicrophone = null; microphone.launch(arrayOf(Manifest.permission.RECORD_AUDIO)); return false }
        return true
    }

    fun call(member: Member, video: Boolean = false) {
        val needed = listOfNotNull(Manifest.permission.RECORD_AUDIO.takeIf { !model.calls.hasMicrophone }, Manifest.permission.CAMERA.takeIf { video && !model.calls.hasCamera })
        if (needed.isEmpty()) return model.calls.start(member, video)
        afterMicrophone = { model.calls.start(member, video) }
        microphone.launch(needed.toTypedArray())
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
