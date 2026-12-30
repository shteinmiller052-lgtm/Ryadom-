package app.ryadom

import android.app.NotificationManager
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Point
import android.graphics.Shader
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.BySelector
import androidx.test.uiautomator.StaleObjectException
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.UiObject2
import androidx.test.uiautomator.Until
import app.ryadom.core.*
import app.ryadom.core.PackShelf
import app.ryadom.core.StickerName
import app.ryadom.matrix.*
import java.io.ByteArrayOutputStream
import java.io.File
import java.security.SecureRandom
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.regex.Pattern
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.matrix.rustcomponents.sdk.ClientBuilder
import org.matrix.rustcomponents.sdk.LogLevel
import org.matrix.rustcomponents.sdk.TracingConfiguration
import org.matrix.rustcomponents.sdk.initPlatform

/**
 * Настоящее приложение против настоящего сервера (server/tests/up.sh). Экраном пользуется «Миша»,
 * а «Мама» — второй телефон внутри теста: свои ключи, своя база и свой WebRTC.
 * Запускает .github/workflows/android.yml.
 */
@RunWith(AndroidJUnit4::class)
class FamilyTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val arguments = InstrumentationRegistry.getArguments()
    private val app = instrumentation.targetContext.applicationContext as RyadomApplication
    private val device = UiDevice.getInstance(instrumentation)
    private var shots = 0

    private fun shell(command: String) =
        ParcelFileDescriptor.AutoCloseInputStream(instrumentation.uiAutomation.executeShellCommand(command)).use { it.readBytes().decodeToString() }

    private fun shot(name: String) {
        device.waitForIdle(1500)
        Thread.sleep(700)
        shell("screencap -p /data/local/tmp/ryadom-${arguments.getString("prefix")}${"%02d".format(++shots)}-$name.png")
    }

    private fun visible() = ByteArrayOutputStream().also { device.dumpWindowHierarchy(it) }.toString().let { xml ->
        device.currentPackageName + " " + Regex("(?:text|content-desc)=\"([^\"]+)\"").findAll(xml).map { it.groupValues[1] }.toList()
    }

    private fun find(what: BySelector, name: String, seconds: Int = 90): UiObject2 {
        val end = System.currentTimeMillis() + seconds * 1000
        while (System.currentTimeMillis() < end) {
            device.wait(Until.findObject(what), 5000)?.let { return it }
            device.findObject(By.res("android:id/aerr_wait"))?.click() // эмулятор иногда подвисает сам, без участия приложения
            instrumentation.uiAutomation.clearCache() // система иногда отдаёт прежний экран, хотя на телефоне уже новый
        }
        shot("fail")
        throw AssertionError("Нет на экране: $name. Видно: ${visible()}")
    }

    private fun text(text: String, seconds: Int = 90) = find(By.textContains(text), text, seconds)
    /** Экран мог смениться между поиском и нажатием, тогда элемент ищем заново. */
    private fun <T> steady(action: () -> T): T {
        repeat(4) { try { return action() } catch (_: StaleObjectException) { Thread.sleep(500) } }
        return action()
    }
    /** Касается, когда предмет стоит на месте: строки списка и экраны ещё едут, и на медленном эмуляторе палец попал бы в соседа. */
    private fun press(what: () -> UiObject2) = steady {
        var place = what().visibleBounds
        for (attempt in 1..10) {
            Thread.sleep(150)
            instrumentation.uiAutomation.clearCache() // иначе видно прежнее место
            val now = what().visibleBounds
            if (now == place) break
            place = now
        }
        what().click()
    }
    private fun type(text: String?) = steady { field().text = text }
    private fun tap(text: String, seconds: Int = 90) = press { find(By.text(text), text, seconds) }
    private fun label(text: String, seconds: Int = 90) = find(By.desc(text), text, seconds)
    private fun field() = find(By.clazz("android.widget.EditText"), "поле ввода")

    /** Состав чатов, который запомнило приложение. */
    private fun rooms() = File(app.noBackupFilesDir, "ryadom").walk().filter { it.name == "rooms.json" }.joinToString { it.readText() }

    private fun waitFor(name: String, seconds: Int = 120, ready: suspend () -> Boolean) = runBlocking {
        val end = System.currentTimeMillis() + seconds * 1000
        while (!ready()) {
            if (System.currentTimeMillis() > end) { shot("fail"); throw AssertionError("Не дождались: $name. Видно: ${visible()}") }
            delay(200)
        }
    }

    /** Занятый эмулятор иногда пропускает просьбу открыть шторку. */
    private fun openShade(text: String): UiObject2 {
        repeat(4) {
            device.openNotification()
            device.wait(Until.findObject(By.textContains(text)), 8000)?.let { return it }
        }
        return text(text, 5)
    }

    private fun notifications() = app.getSystemService(NotificationManager::class.java).activeNotifications
        .map { "${it.notification.extras.getCharSequence("android.title")} ${it.notification.extras.getCharSequence("android.text")}" }

    /** Настоящий JPEG без посторонних файлов в проекте. */
    private fun portrait(): ByteArray = Bitmap.createBitmap(1200, 900, Bitmap.Config.ARGB_8888).run {
        val canvas = Canvas(this)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { shader = LinearGradient(0f, 0f, 0f, 900f, 0xFFF7B267.toInt(), 0xFF3D5A98.toInt(), Shader.TileMode.CLAMP) }
        canvas.drawPaint(paint)
        canvas.drawCircle(600f, 380f, 150f, Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFFFFE8C9.toInt() })
        ByteArrayOutputStream().also { compress(Bitmap.CompressFormat.JPEG, 90, it) }.toByteArray()
    }

    private fun launch() {
        app.startActivity(Intent(app, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    }

    private class Phone(private val app: RyadomApplication) : SessionStore {
        val key = DeviceKey.generate()
        val signals = CopyOnWriteArrayList<CallSignal>()
        @Volatile private var stored: StoredSession? = null
        lateinit var matrix: MatrixSession
        lateinit var gate: GateClient
        override fun load() = stored
        override fun save(session: StoredSession) { stored = session }

        suspend fun signIn(claim: ClaimResult, server: String) {
            val root = File(app.cacheDir, UUID.randomUUID().toString()).apply { mkdirs() }
            matrix = MatrixSession.login(GateClient(server).redeem(claim.claimId, key), "Мама", root, ByteArray(32).also(SecureRandom()::nextBytes), this)
            gate = GateClient(server) { stored!!.accessToken }
            gate.completeClaim(claim.claimId)
            matrix.onSignal = { s, _ -> signals += s }
            matrix.start()
        }

        fun has(call: String, type: Class<out CallSignal.Body>) = signals.any { it.callId == call && type.isInstance(it.body) }

        /** Второй конец разговора с настоящим WebRTC. */
        inner class Talk(val call: String, private val peer: String) {
            private val scope = CoroutineScope(Dispatchers.IO)
            @Volatile var state: CallMedia.State? = null
            val media = CallMedia(app, emptyList(), { c -> scope.launch { say(CallSignal.Body.Candidates(listOf(c))) } }, { state = it })
            private var taken = 0
            private val frames = java.util.concurrent.atomic.AtomicInteger()
            /** Кадры с камеры собеседника, которые дошли сюда. */
            fun watch() = checkNotNull(media.peerPicture).show { frames.incrementAndGet() }
            // Занятый эмулятор рисует два-три кадра в секунду, поэтому ждём кадры, а не скорость.
            fun hasNewFrames(): Boolean { val before = frames.get(); Thread.sleep(3000); return frames.get() > before + 3 }
            suspend fun say(body: CallSignal.Body) = matrix.send(CallSignal(call, matrix.deviceId, body), peer, null)
            fun takeCandidates() {
                val all = signals.filter { it.callId == call }.mapNotNull { it.body as? CallSignal.Body.Candidates }.flatMap { it.list }
                media.add(all.drop(taken))
                taken = all.size
            }
        }
    }

    /** Стенд работает без HTTPS, поэтому сертификаты проверяются на настоящем сайте. */
    @Test fun trustsRealCertificates() = runBlocking {
        initPlatform(TracingConfiguration(LogLevel.INFO, emptyList(), emptyList(), writeToStdoutOrSystem = true, writeToFiles = null, sentryConfig = null), false)
        suspend fun login(site: String) = runCatching { ClientBuilder().homeserverUrl(site).build().login("@nobody:example.org", "нет", null, null) }.exceptionOrNull().toString()
        for (site in arguments.getString("sites")!!.split(",")) {
            // Дорога от машин проверки до России иногда рвётся, поэтому соединение пробуем несколько раз.
            suspend fun reach() = runCatching { java.net.URL("$site/_matrix/client/versions").readText() }
            var network = reach()
            repeat(4) { if (network.isFailure) { delay(15_000); network = reach() } }
            assertTrue("В эмуляторе нет интернета: $network", network.isSuccess)
            // Сервер обязан ответить отказом: значит, соединение и сертификат в порядке.
            val reply = login(site)
            assertTrue("$site: $reply", "M_" in reply)
        }
        for (site in listOf("self-signed", "wrong.host", "expired", "untrusted-root")) {
            var fake = login("https://$site.badssl.com")
            // Сайт иногда не отвечает. Обрыв связи ничего не говорит о проверке сертификата, поэтому спрашиваем ещё раз.
            repeat(8) { if ("Connection reset" in fake || "TimedOut" in fake || "Connect," in fake && "InvalidCertificate" !in fake) { delay(15_000); fake = login("https://$site.badssl.com") } }
            assertTrue("Негодный сертификат $site: $fake", "InvalidCertificate" in fake)
        }
    }

    @Test fun joinChatAndCall() {
        launch()
        // Вход
        text("Чат только для своих")
        shot("welcome")
        type(arguments.getString("link"))
        tap("Продолжить")
        text("Код из шести цифр")
        type(arguments.getString("code"))
        text("Как вас называть?")
        shot("name")
        type("Миша")
        tap("Продолжить")
        text("Когда вас поздравлять?")
        type("8")
        tap("Месяц")
        tap("марта")
        shot("birthday")
        tap("Готово")
        text("Придумайте короткое имя", 60)
        type("Misha_1")
        shot("username")
        tap("Продолжить")
        // Разрешения выдаёт человек: системные вопросы уже однажды роняли приложение.
        for (kind in Permissions.Kind.entries) {
            if (app.model.permissions.isGranted(kind)) continue
            text(kind.reason, 60)
            shot("ask-${kind.name.lowercase()}")
            tap("Продолжить")
            val allow = if (app.model.permissions.question(kind) != null) By.res(Pattern.compile(".*:id/permission_allow(_foreground_only)?_button")) else By.res("android:id/button1")
            // Первое нажатие может попасть в кнопку прошлого вопроса, если система ещё не обновила экран.
            waitFor("разрешено: ${kind.title}", 60) {
                instrumentation.uiAutomation.clearCache()
                try { device.findObject(allow)?.click() } catch (_: StaleObjectException) { }
                delay(1000)
                app.model.permissions.isGranted(kind)
            }
        }
        text("Пригласить человека", 60)
        shot("family-empty")

        // Приглашение и заявка мамы
        val model = app.model
        tap("Пригласить человека")
        type("Мама")
        tap("Создать приглашение")
        text("2. Код назовите голосом")
        shot("invite")
        device.findObject(By.text("Закрыть"))?.click() ?: device.pressBack()
        val mama = Phone(app)
        val admin = runBlocking { model.connect() }
        val server = InviteLink.parse(arguments.getString("link")!!)!!.server
        val claim = runBlocking {
            val invite = admin.gate.createInvite("Моя мама")
            GateClient(server).claim(InviteLink.parse(invite.link)!!, invite.code, mama.key, "Samsung SM-S921B", "Мама", Birthday(12, 5))
        }
        assertEquals("новый человек входит без ожидания", "approved", claim.status)
        runBlocking { mama.signIn(claim, server) }
        waitFor("телефон мамы подписан") { mama.matrix.isDeviceTrusted() }
        text("12 мая")
        shot("contacts")

        // Профиль: фото мамы приходит с сервера, код безопасности одинаков на двух телефонах
        runBlocking { mama.matrix.setPhoto(portrait()) }
        press { text("12 мая") }
        text("Приглашение для: Моя мама")
        text("Сквозное шифрование")
        waitFor("фото контакта") { model.photos.ready(mama.matrix.userId, large = true) != null }
        shot("profile")
        tap("Сквозное шифрование")
        val code = runBlocking { checkNotNull(mama.matrix.safetyCode(admin.matrix.userId)) }
        for (part in code) text(part)
        shot("safety")
        press { label("Назад") }
        text("Сквозное шифрование")
        press { label("Назад") }
        text("12 мая")

        // Новый телефон уже существующего человека по-прежнему ждёт решения
        val second = DeviceKey.generate()
        val waiting = runBlocking {
            val invite = admin.gate.createDeviceInvite(mama.matrix.userId)
            GateClient(server).claim(InviteLink.parse(invite.link)!!, invite.code, second, "Samsung SM-A566E", null, null)
        }
        text("Мама входит с нового телефона")
        text(PairingCode.make(waiting.claimId, second.publicKey))
        shot("claim")
        tap("Отклонить")
        waitFor("заявка отклонена") { GateClient(server).claimStatus(waiting.claimId, second) == "rejected" }

        // Сообщение при закрытом приложении
        val room = runBlocking { mama.matrix.directRoom(admin.matrix.userId) }
        val chat = runBlocking { mama.matrix.chat(room).also { it.open() } }
        device.pressHome()
        runBlocking { chat.send("Привет, сынок! Как вы там?") }
        waitFor("уведомление с текстом") { notifications().any { "Привет, сынок" in it } }
        openShade("Привет, сынок")
        shot("notification")
        press { text("Привет, сынок") }

        // Переписка. Пока поле пустое, на месте отправки стоит запись голосового.
        label("Записать голосовое")
        text("Привет, сынок")
        type("Всё хорошо, мама!")
        press { label("Отправить") }
        waitFor("ответ у мамы") { chat.messages.value.any { it.text == "Всё хорошо, мама!" && it.isContent } }
        runBlocking {
            val event = chat.messages.value.last { it.text == "Всё хорошо, мама!" }.eventId!!
            chat.react(event, "❤️")
            chat.send("Позвоню вечером", event)
            chat.markRead()
        }
        text("Позвоню вечером")
        waitFor("уведомление убрано") { notifications().none { "Привет, сынок" in it } }
        shot("chat")

        // Вложения: снимок и видео туда, файл обратно
        val gallery = File(app.cacheDir, "test").apply { mkdirs() }
        val picture = File(gallery, "Двор.jpg").apply { writeBytes(portrait()) }
        val movie = File(gallery, "Каток.mp4").apply { writeBytes(instrumentation.context.assets.open("sample.mp4").readBytes()) }
        assertTrue("+55.7558" in movie.readText(Charsets.ISO_8859_1)) // в образце записано место съёмки
        instrumentation.runOnMainSync { model.files.add(room, listOf(model.files.share(picture.copyTo(File(app.cacheDir, "attachments/test/Двор.jpg"))), model.files.share(movie.copyTo(File(app.cacheDir, "attachments/test/Каток.mp4")))), asFile = false) }
        waitFor("снимок и видео готовы", 180) { model.files.pending(room).let { list -> list.size == 2 && list.all { it.ready != null } } }
        type("Наш двор")
        shot("attach")
        press { label("Отправить") }
        fun received(kind: Media.Kind) = chat.messages.value.firstOrNull { it.media?.kind == kind && it.isOwn == (kind == Media.Kind.File) }
        waitFor("снимок и видео у мамы") { received(Media.Kind.Image) != null && received(Media.Kind.Video) != null }
        runBlocking {
            val photo = received(Media.Kind.Image)!!
            assertEquals("Наш двор", photo.text)
            assertEquals("Двор.jpg", photo.media!!.name)
            val video = received(Media.Kind.Video)!!.media!!
            assertEquals(listOf("Каток.mp4", "video/mp4", 1280, 720), listOf(video.name, video.mime, video.width, video.height))
            assertTrue("длительность ${video.duration}", video.duration in 2500..3500)
            // Исходник: 1080p, 60 кадров, 2 МБ. Без предела вышло бы почти 3 МБ.
            assertTrue("вес видео ${video.size}", video.size < 1_400_000)
            val opened = File(gallery, "in/video.mp4").also { mama.matrix.open(video, it) {} }
            assertEquals(video.size, opened.length())
            assertTrue("место съёмки ушло вместе с видео", "+55.7558" !in opened.readText(Charsets.ISO_8859_1))
            val source = File(gallery, "Билеты.txt").apply { writeText("Рейс в 10:40") }
            chat.send(Outgoing(Media.Kind.File, source, "text/plain"), "Не забудьте")
        }
        text("Билеты.txt")
        text("Не забудьте")
        shot("media")
        waitFor("вложения сами сохранились на телефоне") { File(app.filesDir, "attachments").listFiles().orEmpty().count { it.isDirectory && it.list().orEmpty().isNotEmpty() } >= 3 }
        press { label("Видео") }
        label("Перемотка")
        shot("video")
        // Кнопку «Пауза» медленный эмулятор за три секунды показать не успевает, поэтому смотрим, что видео дошло до конца.
        waitFor("видео досмотрено") {
            instrumentation.uiAutomation.clearCache() // иначе проверка видит экран таким, каким он был на первой секунде
            device.findObject(By.desc("Смотреть")) != null && device.findObjects(By.text("0:03")).size == 2
        }
        press { label("Сохранить в галерею") }
        waitFor("видео в галерее") {
            app.contentResolver.query(android.provider.MediaStore.Video.Media.EXTERNAL_CONTENT_URI, arrayOf("_display_name"), null, null, null)!!.use { it.moveToFirst() && it.getString(0) == "Каток.mp4" }
        }
        press { label("Закрыть") }
        press { label("Прикрепить фото, видео или файл") }
        text("Снять фото")
        shot("attach-sheet")
        device.pressBack()

        // «Поделиться» из другого приложения
        app.startActivity(Intent(Intent.ACTION_SEND).setClass(app, MainActivity::class.java).setType("text/plain").putExtra(Intent.EXTRA_TEXT, "Рецепт пирога").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        text("Кому отправить")
        shot("share")
        tap("Мама")
        text("Рецепт пирога")
        text("Билеты.txt") // чат загрузился, теперь кнопка отправки включена
        waitFor("отправка доступна") { instrumentation.uiAutomation.clearCache(); device.findObject(By.desc("Отправить").enabled(true)) != null }
        press { label("Отправить") }
        waitFor("рецепт у мамы") { chat.messages.value.any { it.text == "Рецепт пирога" } }

        swipesBack()
        hidesLink()
        press { text("Рецепт пирога") }
        label("Записать голосовое")

        // Входящий звонок при закрытом приложении, постоянное уведомление скрыто
        device.pressHome()
        val incoming = mama.Talk(UUID.randomUUID().toString(), admin.matrix.userId)
        runBlocking {
            mama.gate.startCall(incoming.call, admin.matrix.userId, false)
            incoming.say(CallSignal.Body.Offer(incoming.media.makeOffer(restart = false)))
        }
        waitFor("телефон зазвонил") { notifications().any { "Мама" in it } && model.calls.current?.isIncomingRinging == true }
        shot("incoming-banner")
        for (attempt in 1..3) { // шторка ещё едет, и первое касание иногда приходится мимо
            openShade("Мама").click()
            if (device.wait(Until.hasObject(By.desc("Ответить")), 8000)) break
        }
        label("Ответить")
        shot("incoming")
        press { label("Ответить") }
        waitFor("ответ пришёл") { mama.has(incoming.call, CallSignal.Body.Answer::class.java) }
        runBlocking { incoming.media.acceptAnswer(mama.signals.firstNotNullOf { s -> (s.body as? CallSignal.Body.Answer)?.takeIf { s.callId == incoming.call } }.sdp) }
        waitFor("звук соединён с обеих сторон") {
            incoming.takeCandidates()
            incoming.state == CallMedia.State.Connected && model.calls.current?.phase == CallMachine.Phase.Active
        }
        shot("call")
        press { label("Выключить микрофон") }
        waitFor("микрофон выключен") { model.calls.current?.isMuted == true }
        // У эмулятора нет разговорного динамика, поэтому громкая связь там включена сразу.
        find(By.desc(Pattern.compile("(Громкая связь|Выключить громкую связь)")), "кнопка динамика").click()
        shot("call-buttons")
        // Камера включается посреди разговора, без нового согласования
        incoming.media.run { assertTrue("видео согласовано", canVideo) }
        incoming.watch()
        press { label("Включить камеру") }
        waitFor("камера включена", 60) { model.calls.current?.isCameraOn == true }
        waitFor("мама знает о камере") { mama.signals.any { it.callId == incoming.call && it.body == CallSignal.Body.Camera(true) } }
        waitFor("мама видит картинку") { incoming.hasNewFrames() }
        shot("own-camera")
        // Из видеозвонка ушли в другое приложение: он в маленьком окне, и камера снимает дальше
        device.pressHome()
        waitFor("звонок в маленьком окне") { model.calls.isSmall }
        waitFor("камера снимает и в маленьком окне") { incoming.hasNewFrames() }
        shot("small-call")
        app.startActivity(app.packageManager.getLaunchIntentForPackage(app.packageName)) // как с иконки
        text("Вернуться к звонку")
        shot("call-bar")
        press { text("Вернуться к звонку") }
        waitFor("звонок снова на весь экран") { !model.calls.isSmall }
        press { label("Свернуть") }
        waitFor("звонок свёрнут кнопкой") { model.calls.isSmall }
        press { text("Вернуться к звонку") }
        waitFor("звонок развёрнут") { !model.calls.isSmall }
        label("Завершить звонок")
        press { label("Ваша камера") }
        waitFor("камера переключилась") { model.calls.current?.isFront == false }
        waitFor("картинка с другой камеры") { incoming.hasNewFrames() }
        press { label("Выключить камеру") }
        waitFor("камера выключена") { mama.signals.last { it.callId == incoming.call }.body == CallSignal.Body.Camera(false) }
        // Теперь камеру включает мама
        runBlocking { incoming.media.setCamera(true, front = false); incoming.say(CallSignal.Body.Camera(true)) }
        label("Видео собеседника")
        Thread.sleep(3000)
        shot("video-call")
        // Сеть у мамы сменилась: связь согласуется заново, а картинка на экране идёт дальше
        val seen = java.util.concurrent.atomic.AtomicInteger()
        checkNotNull(model.calls.current?.pictures?.peer).show { seen.incrementAndGet() }
        waitFor("кадры мамы идут") { seen.get() > 0 }
        val answers = mama.signals.count { it.callId == incoming.call && it.body is CallSignal.Body.Answer }
        runBlocking { incoming.say(CallSignal.Body.Offer(incoming.media.makeOffer(restart = true), video = true, restart = true)) }
        waitFor("новый ответ пришёл") { mama.signals.count { it.callId == incoming.call && it.body is CallSignal.Body.Answer } > answers }
        runBlocking { incoming.media.acceptAnswer((mama.signals.last { it.callId == incoming.call && it.body is CallSignal.Body.Answer }.body as CallSignal.Body.Answer).sdp) }
        waitFor("картинка мамы не застыла") { incoming.takeCandidates(); val before = seen.get(); Thread.sleep(3000); seen.get() > before + 3 }
        // Ушли в другое приложение, пока видно маму: она остаётся в маленьком окне
        device.pressHome()
        waitFor("мама в маленьком окне") { model.calls.isSmall }
        waitFor("картинка в окне идёт") { val before = seen.get(); Thread.sleep(3000); seen.get() > before + 3 }
        shot("small-video")
        app.startActivity(app.packageManager.getLaunchIntentForPackage(app.packageName))
        press { text("Вернуться к звонку") }
        waitFor("видео снова на весь экран") { !model.calls.isSmall }
        label("Видео собеседника")
        runBlocking { incoming.media.setCamera(false); incoming.say(CallSignal.Body.Camera(false)) }
        press { label("Завершить звонок") }
        waitFor("отбой дошёл") { mama.has(incoming.call, CallSignal.Body.Hangup::class.java) }
        incoming.media.close()
        waitFor("звонок убран") { model.calls.current == null }

        // Исходящий видеозвонок
        app.startActivity(Intent(app, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        press { label("Видеозвонок") }
        waitFor("предложение дошло") { mama.signals.any { it.callId != incoming.call && it.body is CallSignal.Body.Offer } }
        val offer = mama.signals.last { it.body is CallSignal.Body.Offer }
        assertTrue("звонок начат с камерой", (offer.body as CallSignal.Body.Offer).video)
        shot("video-dialing")
        val outgoing = mama.Talk(offer.callId, admin.matrix.userId)
        runBlocking {
            mama.gate.answerCall(offer.callId)
            outgoing.say(CallSignal.Body.Answer(outgoing.media.acceptOffer((offer.body as CallSignal.Body.Offer).sdp)))
        }
        waitFor("исходящий соединён") { outgoing.takeCandidates(); outgoing.state == CallMedia.State.Connected && model.calls.current?.phase == CallMachine.Phase.Active }
        outgoing.watch()
        waitFor("мама видит звонящего") { outgoing.hasNewFrames() }
        // Экран погас, и разговор закончился без него: на этом падала версия 23
        device.sleep()
        waitFor("камера стоит при погасшем экране") { mama.signals.lastOrNull { it.callId == offer.callId && it.body is CallSignal.Body.Camera }?.body == CallSignal.Body.Camera(false) }
        runBlocking { outgoing.say(CallSignal.Body.Hangup); mama.gate.endCall(offer.callId) }
        outgoing.media.close()
        waitFor("отбой собеседника принят") { model.calls.current == null }
        Thread.sleep(3000) // WebRTC успевает освободить потоки
        device.wakeUp()
        shell("wm dismiss-keyguard")
        Thread.sleep(3000)
        app.startActivity(Intent(app, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        label("Видеозвонок")

        // Пропущенный
        device.pressHome()
        val missed = mama.Talk(UUID.randomUUID().toString(), admin.matrix.userId)
        runBlocking {
            mama.gate.startCall(missed.call, admin.matrix.userId, false)
            missed.say(CallSignal.Body.Offer(missed.media.makeOffer(restart = false)))
        }
        waitFor("звонит") { model.calls.current?.id == missed.call }
        runBlocking { missed.say(CallSignal.Body.Hangup); mama.gate.endCall(missed.call) }
        missed.media.close()
        waitFor("пропущенный в уведомлениях") { notifications().any { "Пропущенный звонок" in it } }

        // Глубокий сон: у приложения остаётся только своя служба соединения
        shell("dumpsys deviceidle enable all") // в образе без Google глубокий сон выключен
        shell("dumpsys battery unplug")
        device.sleep()
        val doze = shell("dumpsys deviceidle force-idle")
        assertTrue(doze, "forced in to" in doze)
        runBlocking { chat.send("Сообщение во сне") }
        waitFor("сообщение дошло в глубоком сне", 120) { notifications().any { "Сообщение во сне" in it } }
        shell("dumpsys deviceidle unforce")
        shell("dumpsys battery reset")
        device.wakeUp()
        shell("wm dismiss-keyguard")

        // Остальные экраны
        app.startActivity(Intent(app, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        press { label("Назад") }
        text("Сообщение во сне")
        shot("chats")
        steady { text("Сообщение во сне").longClick() }
        tap("Закрепить")
        waitFor("чат закреплён") { model.chats.single().isFavourite }

        // Третий человек входит, пока приложение открыто на другой вкладке: имя и чат появляются сами
        val katya = Phone(app)
        runBlocking {
            val invite = admin.gate.createInvite("Катя")
            val request = GateClient(server).claim(InviteLink.parse(invite.link)!!, invite.code, katya.key, "Xiaomi 14", "Катя", Birthday(3, 9))
            katya.signIn(request, server)
        }
        waitFor("новый контакт появился сам", 40) { model.contacts.any { it.displayName == "Катя" } }
        // Ей звонят до первого сообщения. Её телефон, как прежние версии, ключей звонящего ещё не знает и первое предложение отбрасывает
        instrumentation.runOnMainSync { model.calls.start(model.contacts.single { it.displayName == "Катя" }) }
        val early = checkNotNull(model.calls.current).id
        waitFor("звонок дошёл до новичка", 40) { katya.has(early, CallSignal.Body.Offer::class.java) }
        runBlocking { katya.gate.declineCall(early) }
        waitFor("новичок отклонил звонок") { model.calls.current == null }
        val hers = runBlocking { katya.matrix.chat(katya.matrix.directRoom(admin.matrix.userId)).also { it.open() } }
        // Чат, в котором ещё не писали, стоит в списке рядом с обычным: на этом падала версия 6
        waitFor("пустой чат в списке") { model.chats.size == 2 && model.chats.any { it.date == null } }
        text("Напишите первым")
        runBlocking { hers.send("Я тоже здесь") }
        text("Я тоже здесь")
        text("Катя")
        shot("newcomer")
        press { text("Я тоже здесь") }
        label("Записать голосовое")
        Thread.sleep(700) // пока чат выезжает, на экране ещё есть поле поиска из списка
        type("Добро пожаловать")
        press { label("Отправить") }
        waitFor("ответ у Кати") { hers.messages.value.any { it.text == "Добро пожаловать" && it.isContent } }
        text("Звонок без ответа")
        dropsKeyboard()
        links(mama, hers)
        press { label("Назад") }
        search(katya, hers)
        groupAndVoice(mama, katya, admin.matrix.userId)
        stranger(mama, admin.matrix.userId, server)
        runBlocking { katya.matrix.close() }
        tap("Звонки")
        text("Пропущенный")
        shot("calls")
        assertEquals(4, model.calls.history.size)
        tap("Настройки")
        text("Оформление")
        shot("settings")
        tap("Ключ восстановления")
        text("Скопировать")
        press { label("Назад") }
        tap("Уведомления")
        text("Звук звонка")
        shot("health")
        press { label("Назад") }
        press { text("@misha_1") }
        text("Его увидят все контакты")
        runBlocking { model.photos.setMine(Photos.decode(portrait(), 960), admin.matrix.userId) }
        waitFor("новое фото видит мама") { mama.matrix.photoAddress(admin.matrix.userId) != null }
        text("Убрать фото")
        shot("my-profile")
        tap("Изменить имя")
        type("Михаил")
        shot("rename")
        tap("Сохранить")
        text("Михаил")
        waitFor("новое имя видит мама") { mama.gate.members().any { it.userId == admin.matrix.userId && it.displayName == "Михаил" } }
        // Вошедших из старой версии сервер назвал сам: приложение просит выбрать имя
        runBlocking { admin.gate.rename("Новый участник"); instrumentation.runOnMainSync { model.scope.launch { model.refresh() } } }
        text("Как вас называть?")
        type("Михаил")
        shot("ask-name")
        tap("Продолжить")
        text("Его увидят все контакты")
        press { label("Назад") }
        tap("Оформление")
        tap("Тёмная")
        text("Отлично, всё видно")
        shot("appearance")
        press { label("Назад") }
        tap("Чаты")
        text("Сообщение во сне")
        shot("dark-chats")
        press { text("Сообщение во сне") }
        text("Пропущенный звонок") // звонки стоят в переписке между сообщениями
        shot("dark-chat")
        press { label("Назад") }

        // Планшет: список и чат рядом
        instrumentation.runOnMainSync { model.look.theme = Look.Theme.Light }
        shell("wm size 1600x2560")
        shell("wm density 280")
        press { text("Сообщение во сне") }
        text("Пропущенный звонок") // звонки стоят в переписке между сообщениями
        shot("tablet")
        shell("wm size reset")
        shell("wm density reset")
        runBlocking { mama.matrix.close() }
    }

    /** Короткое имя в сообщении, карточка контакта, переход по цитате и закрепление. Начинается и заканчивается в чате с Катей. */
    private fun links(mama: Phone, hers: ChatTimeline) {
        val model = app.model
        fun mine(text: String) = hers.messages.value.first { it.text == text && it.eventId != null }
        runBlocking {
            mama.gate.chooseUsername("mama_1")
            hers.send("@mama_1")
        }
        press { text("@mama_1") }
        text("Сквозное шифрование")
        waitFor("открыт профиль мамы") { model.pages.lastOrNull() == Page.Profile(mama.matrix.userId) }
        shot("mention")
        instrumentation.runOnMainSync { model.scope.launch { model.refresh() } }
        waitFor("короткое имя мамы известно") { model.username(mama.matrix.userId) == "mama_1" }
        // Делимся маминым контактом с Катей
        tap("Поделиться контактом")
        text("Кому отправить")
        shot("share-contact")
        tap("Катя")
        waitFor("карточка дошла") { hers.messages.value.any { it.card?.run { userId == mama.matrix.userId && username == "mama_1" } == true } }
        text("Открыть профиль")
        shot("contact-card")
        press { text("Открыть профиль") }
        text("Сквозное шифрование")
        waitFor("карточка ведёт в профиль") { model.pages.lastOrNull() == Page.Profile(mama.matrix.userId) }
        press { label("Назад") }
        label("Записать голосовое")

        // Ответ на сообщение, которое давно ушло с экрана
        runBlocking {
            for (i in 1..25) hers.send("Список покупок, строка $i")
            waitFor("список отправлен") { hers.messages.value.any { it.text == "Список покупок, строка 25" && it.eventId != null } }
            hers.send("Это про пирог", mine("Я тоже здесь").eventId)
            hers.pin(mine("Список покупок, строка 3").eventId!!, true)
        }
        text("Закреплённое сообщение")
        text("Это про пирог")
        shot("pinned")
        press { text("Я тоже здесь") }
        label("Вниз")
        waitFor("цитата привела к исходному") { device.findObject(By.textContains("Список покупок, строка 1")) != null && device.findObject(By.textContains("Это про пирог")) == null }
        shot("jump")
        press { label("Вниз") }
        text("Это про пирог")
        press { text("Закреплённое сообщение") }
        text("Список покупок, строка 4")
        // Открепляет не тот, кто закрепил: в личном чате могут оба
        steady { text("Закреплённое сообщение").longClick() }
        tap("Открепить")
        waitFor("откреплено у обоих") { hers.pins.value.isEmpty() && device.findObject(By.textContains("Закреплённое сообщение")) == null }
        press { label("Вниз") }
        text("Это про пирог")
    }

    /** Поиск по сообщениям, вложения чата и «в сети». Начинается и заканчивается в списке чатов. */
    private fun search(katya: Phone, hers: ChatTimeline) {
        val model = app.model
        type("покупок ТРОКА 7") // часть слова и другой регистр
        text("Сообщения")
        text("Список покупок, строка 7")
        waitFor("нашлись строки 7 и 17") { device.findObjects(By.textContains("Список покупок")).size == 2 }
        shot("search")
        press { text("Список покупок, строка 7") }
        label("Вниз")
        text("Список покупок, строка 6")
        shot("search-jump")

        runBlocking { katya.gate.presence(true, emptyList()) }
        text("онлайн")
        find(By.descContains("Онлайн"), "зелёный кружок на фото")
        shot("online")
        runBlocking { katya.gate.presence(false, emptyList()) }
        text("был(а)")
        val photo = File(app.cacheDir, "двор.jpg").apply { writeBytes(portrait()) }
        val paper = File(app.cacheDir, "Смета.pdf").apply { writeBytes(ByteArray(3000)) }
        runBlocking {
            hers.send(Outgoing(Media.Kind.Image, photo, "image/jpeg", 1200, 900, cover = Outgoing.Cover(portrait(), 1200, 900)), null)
            hers.send(Outgoing(Media.Kind.File, paper, "application/pdf"), null)
            waitFor("вложения ушли") { hers.messages.value.count { it.media != null && it.eventId != null } == 2 }
        }
        press { text("был(а)") }
        text("Поиск по сообщениям")
        shot("chat-actions")
        tap("Фото, видео и файлы")
        val tile = By.descStartsWith("Фотография, ")
        find(tile, "снимок в списке вложений")
        shot("chat-media")
        press { find(tile, "снимок") }
        label("Поделиться")
        press { label("Закрыть") }
        tap("Файлы")
        text("Смета.pdf")
        tap("Фото и видео")
        steady { find(tile, "снимок").longClick() }
        tap("Показать в чате")
        waitFor("чат открыт на снимке") { model.pages.isEmpty() && model.target == null && model.openRoom != null }
        find(By.desc("Фотография"), "снимок в чате")
        press { label("Назад") }
        text("Список покупок, строка 17") // вернулись к найденному
        press { label("Очистить") }
        text("Сообщение во сне")
    }

    /** Клавиатура уходит каждый раз, когда палец ведут вниз: и по сообщениям, и от поля ввода. */
    private fun dropsKeyboard() {
        fun isShown(): Boolean {
            var isShown = false
            instrumentation.runOnMainSync {
                isShown = androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry.getInstance().getActivitiesInStage(androidx.test.runner.lifecycle.Stage.RESUMED)
                    .any { androidx.core.view.ViewCompat.getRootWindowInsets(it.window.decorView)?.isVisible(androidx.core.view.WindowInsetsCompat.Type.ime()) == true }
            }
            return isShown
        }
        shell("settings put secure show_ime_with_hard_keyboard 1")
        for (attempt in 1..4) {
            press { field() }
            waitFor("клавиатура открылась, раз $attempt", 40) { isShown() }
            Thread.sleep(800)
            if (attempt == 1) shot("keyboard")
            val y = if (attempt % 2 == 1) device.displayHeight * 3 / 10 else steady { field().visibleBounds.centerY() }
            device.swipe(device.displayWidth / 2, y, device.displayWidth / 2, y + device.displayHeight / 8, 12)
            waitFor("клавиатура ушла, раз $attempt", 20) { !isShown() }
        }
    }

    /** Чат закрывается пальцем слева направо. Начинается в чате, заканчивается в списке. */
    private fun swipesBack() {
        val model = app.model
        fun drag(to: Double, steps: Int) = device.run { swipe((displayWidth * .3).toInt(), displayHeight / 2, (displayWidth * to).toInt(), displayHeight / 2, steps) }
        val room = model.openRoom
        // Раздумал: палец остановился посередине, чат остаётся. Первый шаг длинный, иначе занятый эмулятор примет движение за долгое нажатие.
        device.run {
            waitForIdle()
            val y = displayHeight / 2; val from = (displayWidth * .25).toInt(); val to = (displayWidth * .5).toInt()
            val way = (0..8).map { from + (to - from) * it / 8 } + List(40) { to }
            swipe(way.map { Point(it, y) }.toTypedArray(), 1)
        }
        Thread.sleep(1500)
        assertEquals("короткое движение чат не закрывает", room, model.openRoom)
        label("Записать голосовое")
        drag(.95, 60)
        waitFor("чат закрыт пальцем", 20) { model.openRoom == null }
        text("Рецепт пирога")
        tap("Настройки")
        tap("Оформление")
        text("Отлично, всё видно")
        drag(.95, 60)
        waitFor("страница закрыта пальцем", 20) { model.pages.isEmpty() }
        text("Ключ восстановления")
    }

    /** Постоянное уведомление выключает сам человек, а служба соединения остаётся. Начинается в настройках, заканчивается в чатах. */
    private fun hidesLink() {
        val model = app.model
        fun isShown() = app.getSystemService(NotificationManager::class.java).activeNotifications.any { it.notification.channelId == Notices.LINK }
        waitFor("постоянное уведомление есть") { isShown() }
        tap("Уведомления")
        text("Звук звонка")
        repeat(4) { if (device.findObject(By.text("Скрыть уведомление")) == null) device.run { swipe(displayWidth / 2, displayHeight * 3 / 4, displayWidth / 2, displayHeight / 4, 40); waitForIdle() } }
        shot("hide-link")
        tap("Скрыть уведомление")
        val switch = find(By.checkable(true), "выключатель категории")
        shot("system-channel")
        switch.click()
        waitFor("категория выключена") { model.notices.isLinkHidden }
        device.pressBack()
        text("Вернуть уведомление")
        waitFor("уведомление исчезло") { !isShown() }
        assertTrue("служба работает и без уведомления", "isForeground=true" in shell("dumpsys activity services app.ryadom/.ConnectionService"))
        press { label("Назад") }
        tap("Чаты")
    }

    /** Пишет тот, кого пригласил другой человек: в контактах его нет. Начинается и заканчивается в списке чатов. */
    private fun stranger(host: Phone, me: String, server: String) {
        val model = app.model
        val pavel = Phone(app)
        runBlocking {
            val invite = host.gate.invite("Павел")
            pavel.signIn(GateClient(server).claim(InviteLink.parse(invite.link)!!, invite.code, pavel.key, "Pixel 9", "Павел", Birthday(1, 2)), server)
            pavel.gate.chooseUsername("pavel_77")
        }
        // Нового человека находит и поиск в чатах, а когда чат есть, хватает части короткого имени
        type("@Pavel_77")
        text("Найден по короткому имени")
        label("Добавить в контакты: Павел")
        shot("search-new")
        runBlocking { pavel.matrix.chat(pavel.matrix.directRoom(me)).also { it.open() }.send("Здравствуйте, это Павел") }
        waitFor("чат с ним появился") { model.chats.any { it.peerId == pavel.matrix.userId } }
        type("@pavel")
        text("Здравствуйте, это Павел")
        assertTrue("остальные чаты скрыты", device.findObject(By.text("Наша семья")) == null)
        shot("search-chat")
        press { label("Очистить") }
        assertEquals("Миша", runBlocking { pavel.gate.find("misha_1") }?.displayName)
        press { text("Здравствуйте, это Павел") }
        text("Павел не в ваших контактах")
        assertTrue("незнакомому не позвонить", device.findObject(By.desc("Позвонить")) == null)
        shot("stranger")
        press { label("Назад") }
        tap("Контакты")
        type("pavel_77")
        tap("@pavel_77") // точно: «Ищем @pavel_77…» нажимать рано
        text("Нет в ваших контактах")
        shot("stranger-profile")
        tap("Добавить в контакты")
        waitFor("добавлен в контакты") { model.isMember(pavel.matrix.userId) }
        text("Звонок")
        tap("Написать")
        stickers(pavel, me)
        // Посторонний в личном чате: отправка стоит, пока его не убрали
        press { text("Вы: Стикер") }
        label("Записать голосовое")
        val direct = runBlocking { pavel.matrix.directRoom(me) }
        runBlocking { pavel.matrix.client.getRoom(direct)!!.inviteUserById(host.matrix.userId) }
        text("В чате посторонний: Мама")
        shot("intruder")
        type("Мы одни?")
        press { label("Отправить") }
        find(By.clazz("android.widget.EditText").text("Мы одни?"), "неотправленное вернулось в поле")
        tap("Убрать из чата")
        waitFor("карточка закрыта") { instrumentation.uiAutomation.clearCache(); device.findObject(By.textStartsWith("В чате посторонний")) == null }
        press { label("Отправить") }
        waitFor("вдвоём отправка идёт") { model.chats.any { it.id == direct && it.preview == "Вы: Мы одни?" && it.peerId == pavel.matrix.userId } }
        press { label("Назад") }
        // Заблокированный исчезает из чатов, и его звонки не доходят
        instrumentation.runOnMainSync { model.setBlocked(pavel.matrix.userId, true) }
        waitFor("чат скрыт") { model.chats.none { it.peerId == pavel.matrix.userId } }
        instrumentation.runOnMainSync { model.setBlocked(pavel.matrix.userId, false) }
        waitFor("чат вернулся") { model.chats.any { it.peerId == pavel.matrix.userId } }
        tap("Чаты")
        runBlocking { pavel.matrix.close() }
    }

    /** Живые эмодзи и стикеры в обе стороны. Начинается в чате с человеком, заканчивается там, откуда чат открыли. */
    private fun stickers(friend: Phone, me: String) {
        val model = app.model
        val chat = runBlocking { friend.matrix.chat(friend.matrix.directRoom(me)).also { it.open() } }
        press { label("Стикеры и эмодзи") }
        label("🔥")
        shot("emoji")
        press { label("🔥") }
        press { label("🫶") }
        press { label("Стереть") }
        press { label("Отправить") }
        waitFor("эмодзи дошёл") { chat.messages.value.any { it.text == "🔥" } }
        press { label("Кот Батон") }
        label("Стикер: У меня лапки")
        shot("stickers")
        press { label("Стикер: У меня лапки") }
        waitFor("стикер дошёл") { chat.messages.value.any { it.media?.sticker == StickerName("kot", "lapki") && it.eventId != null } }
        runBlocking {
            val media = chat.messages.value.first { it.media?.sticker != null }.media!!
            val opened = File(app.cacheDir, "test/lapki.webp").apply { parentFile!!.mkdirs() }.also { friend.matrix.open(media, it) {} }
            assertTrue("картинка для старых версий", app.assets.open("packs/kot/lapki.webp").use { it.readBytes() }.contentEquals(opened.readBytes()))
            val file = File(app.cacheDir, "test/" + StickerName("ryadom", "obnimayu").fileName).apply { writeBytes(app.assets.open("packs/ryadom/obnimayu.webp").use { it.readBytes() }) }
            chat.send(Outgoing(Media.Kind.Image, file, "image/webp", 512, 512), null)
            // Набор, которого в этой версии ещё нет
            val newer = File(app.cacheDir, "test/ryadom-sticker.novyy.nabor.webp").apply { writeBytes(file.readBytes()) }
            chat.send(Outgoing(Media.Kind.Image, newer, "image/webp", 512, 512), null)
        }
        find(By.desc("Стикер"), "стикер из незнакомого набора")
        device.pressBack()
        label("Записать голосовое")
        assertTrue("кнопка «Назад» закрыла только панель", model.openRoom != null)
        label("Стикер: Обнимаю")
        Thread.sleep(2000)
        shot("sticker-chat")
        press { label("Назад") }
        waitFor("в списке чатов подпись") { model.chats.any { it.peerId == friend.matrix.userId && it.preview == "Стикер" } }
        packs(friend, chat)
    }

    /** Наборы, которые делают люди: чужой из каталога и свой. Начинается и заканчивается в списке чатов. */
    private fun packs(friend: Phone, chat: ChatTimeline) {
        val model = app.model
        val image = Packs.fit(Photos.decode(portrait(), Packs.SIDE))
        assertEquals("края прозрачные", 0, image.getPixel(256, 5) ushr 24)
        val mirrored = Bitmap.createBitmap(image, 0, 0, Packs.SIDE, Packs.SIDE, android.graphics.Matrix().apply { postScale(-1f, 1f); postRotate(20f) }, true).let(Packs::fit)
        val pack = runBlocking {
            val id = friend.gate.createPack("Наша дача").id
            for (one in listOf(image, mirrored)) friend.gate.uploadSticker(id, Packs.encode(one)!!) // сервер проверяет, что кодировщик телефона не добавил лишнего
            friend.gate.editPack(id, published = true)
        }
        runBlocking { model.refreshPacks() }
        press { text("Стикер") }
        press { label("Стикеры и эмодзи") }
        press { label("Каталог стикеров") }
        text("Наша дача")
        shot("catalog")
        press { text("Наша дача") }
        tap("Добавить себе")
        text("Убрать из моих")
        shot("pack")
        waitFor("набор в панели") { model.stickers.packs.added.any { it.id == pack.id } }
        device.pressBack()
        press { label("Назад") }
        press { label("Стикеры и эмодзи") }
        val tabs = label("Недавние").visibleBounds.centerY()
        waitFor("вкладка набора") { device.findObject(By.desc("Наша дача")) != null || device.swipe(device.displayWidth / 2, tabs, device.displayWidth / 10, tabs, 20).let { false } }
        press { label("Наша дача") }
        press { label("Стикер: Наша дача") }
        waitFor("стикер из набора дошёл") { chat.messages.value.any { it.media?.sticker?.pack == pack.id && it.eventId != null } }
        runBlocking {
            val media = chat.messages.value.last { it.media?.sticker?.pack == pack.id }.media!!
            val opened = File(app.cacheDir, "test/dacha.webp").also { friend.matrix.open(media, it) {} }
            assertEquals("картинка та же, что в каталоге", media.sticker!!.id, PackShelf.idOf(opened.readBytes()))
        }
        waitFor("подпись своего стикера") { model.chats.any { it.peerId == friend.matrix.userId && it.preview == "Вы: Стикер" } }
        shot("pack-panel")
        device.pressBack()
        label("Записать голосовое")
        // Касание стикера в чате открывает набор, администратор может убрать его у всех
        press { label("Стикер: Наша дача") }
        tap("Убрать из каталога")
        tap("Убрать")
        waitFor("набор исчез") { model.stickers.packs.added.isEmpty() && friend.gate.myPacks().own.isEmpty() }
        label("Стикер") // а отправленное осталось

        val photo = File(app.cacheDir, "test/kot.jpg").apply { writeBytes(portrait()) }
        val mine = runBlocking(Dispatchers.Main) {
            val id = model.connect().gate.createPack("Черновик").id
            model.stickers.packs.refresh()
            model.stickers.packs.upload(id, listOf(android.net.Uri.fromFile(photo)))
            id
        }
        press { label("Стикеры и эмодзи") }
        press { label("Каталог стикеров") }
        press { text("Черновик, 1 стикер") }
        label("Картинка 1")
        type("Мой двор")
        shot("pack-edit")
        press { text("Опубликовать") }
        waitFor("опубликован под новым именем") { friend.gate.packs("мой двор", "").packs.singleOrNull()?.id == mine }
        text("Мои наборы")
        press { label("Назад") }
        press { label("Назад") }
        text("Чаты")
    }

    /** Группа втроём и голосовые в ней. Начинается и заканчивается в списке чатов. */
    private fun groupAndVoice(mama: Phone, katya: Phone, me: String) {
        val model = app.model
        press { label("Новый чат") }
        tap("Создать группу")
        text("Название, фото и состав группы на сервере открыты")
        type("Наша семья")
        tap("Мама")
        tap("Катя")
        shot("new-group")
        press { text("Создать группу: 3 участника") }
        waitFor("группа у всех") { listOf(mama, katya).all { p -> p.matrix.chats.value.orEmpty().any { it.isGroup && it.title == "Наша семья" && it.size == 3 } } }
        val room = model.chats.single { it.isGroup }.id
        val hers = runBlocking { mama.matrix.chat(room).also { it.open() } }
        val third = runBlocking { katya.matrix.chat(room).also { it.open() } }
        text("группа создана")
        type("Всем привет")
        press { label("Отправить") }
        waitFor("сообщение у обеих") { listOf(hers, third).all { chat -> chat.messages.value.any { it.text == "Всем привет" && it.isContent } } }
        runBlocking { third.send("Ура, все вместе") }
        text("Ура, все вместе")

        // Удержание: отпустили, и голосовое ушло
        fun ChatTimeline.voices() = messages.value.mapNotNull { m -> m.media?.takeIf { it.isVoice && m.eventId != null } }
        // На медленном эмуляторе палец поднимается позже заданного, поэтому сравниваем с настоящим временем удержания
        var held = 0L
        steady { val mic = label("Записать голосовое"); val from = SystemClock.elapsedRealtime(); mic.click(3000); held = SystemClock.elapsedRealtime() - from }
        waitFor("голосовое у мамы") { hers.voices().size == 1 }
        val first = hers.voices().single()
        println("Голосовое: ${first.duration} мс, держали $held")
        assertTrue("длительность ${first.duration}, держали $held", first.duration in 2000..held + 1000)
        assertEquals("audio/mp4", first.mime)
        assertTrue("волна ${first.wave.size}", first.wave.size == 100)
        // Касание: запись идёт сама, её можно прослушать до отправки
        press { label("Записать голосовое") }
        label("Остановить запись")
        Thread.sleep(3000)
        shot("voice-recording")
        press { label("Остановить запись") }
        press { label("Прослушать запись") }
        waitFor("запись звучит") { model.player.position > 300 }
        shot("voice-note")
        press { label("Отправить голосовое") }
        waitFor("второе голосовое у Кати") { third.voices().size == 2 }
        // Удалённая запись никуда не уходит
        press { label("Записать голосовое") }
        press { label("Удалить запись") }
        label("Записать голосовое")

        // Ответное голосовое: то же самое, только от мамы
        runBlocking {
            val file = File(app.cacheDir, "test/in/voice.m4a").also { mama.matrix.open(first, it) {} }
            hers.send(Outgoing(Media.Kind.Audio, file, "audio/mp4", duration = first.duration, wave = first.wave), null)
        }
        waitFor("голосовое от мамы на экране") { instrumentation.uiAutomation.clearCache(); device.findObjects(By.descStartsWith("Слушать голосовое")).size >= 3 }
        press { device.findObjects(By.descStartsWith("Слушать голосовое")).maxBy { it.visibleBounds.bottom } }
        waitFor("голосовое звучит") { model.player.isPlaying && model.player.position > 300 }
        shot("voice-playing")
        waitFor("дослушано до конца", 30) { model.player.current == null }
        assertEquals("неотправленных нет", 0, third.voices().size - 3)

        // Состав: участника можно удалить, и его телефон забудет группу
        press { text("Наша семья") }
        text("Выйти из группы")
        shot("group")
        press { label("Действия: Катя") }
        tap("Удалить из группы")
        tap("Удалить")
        waitFor("Кати в группе нет") { !katya.matrix.groups.isInside(room) }
        text("2 участника")
        press { label("Назад") }
        text("Катя больше не в группе")
        shot("group-chat")
        press { label("Назад") }

        // Добавили в чужую группу при закрытом приложении, потом удалили при открытом
        device.pressHome()
        waitFor("приложение свёрнуто") { !model.isOnScreen } // о том, что видно на экране, оно не уведомляет
        val other = runBlocking { mama.matrix.groups.create("Дача", listOf(me), portrait()).id }
        waitFor("группа в списке") { model.chats.any { it.title == "Дача" } }
        waitFor("уведомление о группе") { notifications().any { "Новая группа: Дача" in it && "Мама" in it } }
        launch()
        text("Дача")
        waitFor("фото группы") { model.photos.ready(other, large = false) != null }
        shot("groups")
        press { text("Дача") }
        label("Записать голосовое")
        // Новый человек в группе: пока его не увидели, ничего не отправляется. Новым он будет, только если прежний состав уже запомнен.
        waitFor("состав запомнен") { "\"$other\"" in rooms() }
        runBlocking { mama.matrix.groups.add(other, listOf(katya.matrix.userId)) }
        text("Новые в группе: Катя")
        text("Кто добавил: Мама")
        shot("newcomers")
        type("Кто здесь?")
        press { label("Отправить") }
        find(By.clazz("android.widget.EditText").text("Кто здесь?"), "неотправленное вернулось в поле")
        tap("Понятно")
        press { label("Отправить") }
        waitFor("сообщение ушло после «Понятно»") { model.chats.any { it.id == other && it.preview == "Вы: Кто здесь?" } }
        waitFor("карточка закрыта") { device.findObject(By.textStartsWith("Новые в группе")) == null }
        runBlocking { mama.matrix.groups.remove(other, me) }
        text("Вы больше не в группе «Дача»")
        tap("Понятно")
        text("Наша семья")
        hers.close(); third.close()
    }

    /** Приложение обновляет само себя. Установка завершит и эту проверку, поэтому итог смотрит emulator-test.sh. */
    @Test fun updates() {
        app.model.updates.address = arguments.getString("updates")!!
        launch()
        text("Вышла новая версия")
        shot("update")
        tap("Обновить")
        press { text("Allow from this source") }
        device.pressBack()
        val question = find(By.res("android:id/button1"), "вопрос системы об обновлении", 60)
        assertTrue("пока система спрашивает, второй раз загрузку не предлагаем", app.model.updates.isInstalling)
        question.click()
        Thread.sleep(60_000)
        throw AssertionError("Обновление не установилось. Видно: ${visible()}")
    }

    /** После нескольких сбоев подряд приложение ждёт человека, а потом открывает прежнюю переписку. */
    @Test fun reportsCrash() {
        assertTrue(app.model.crashes.isLooping)
        launch()
        text("Приложение закрылось из-за ошибки")
        shot("crash")
        val report = app.model.crash!!
        assertTrue(report, "сбой Kotlin" in report && "поток main" in report)
        assertTrue(report, listOf("Мама", "Сообщение во сне", "chat.ryadom.test").none { it in report })
        tap("Открыть «Рядом»")
        text("Мама")
        shot("after-crash")
        assertTrue(!app.model.crashes.isLooping && app.model.crash == null)
    }

    /** Отдельный запуск: процесс новый, всё должно открыться из зашифрованной базы. */
    @Test fun opensAfterRestart() {
        launch()
        text("Мама")
        shot("restart")
        press { text("Сообщение во сне") }
        text("Пропущенный звонок") // звонки стоят в переписке между сообщениями
        shot("restart-chat")
        assertEquals(4, app.model.calls.history.size)
    }
}
