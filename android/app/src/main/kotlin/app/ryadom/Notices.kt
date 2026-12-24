package app.ryadom

import android.Manifest
import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.media.RingtoneManager
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.app.Person
import androidx.core.content.ContextCompat
import app.ryadom.core.Member
import app.ryadom.core.NewMessages

/** Все уведомления приложения. Текст расшифрован на этом же телефоне и никуда не отправляется. */
class Notices(private val context: Context) {
    private val manager = NotificationManagerCompat.from(context)
    private val accent = 0xFF2481CC.toInt()

    init {
        val system = context.getSystemService(NotificationManager::class.java)
        system.createNotificationChannels(listOf(
            NotificationChannel(CALLS, "Входящие звонки", NotificationManager.IMPORTANCE_HIGH).apply {
                setSound(RingtoneManager.getDefaultUri(RingtoneManager.TYPE_RINGTONE),
                    AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_NOTIFICATION_RINGTONE).setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION).build())
                enableVibration(true)
                vibrationPattern = longArrayOf(0, 900, 700, 900, 700)
                lockscreenVisibility = Notification.VISIBILITY_PUBLIC
            },
            NotificationChannel(MESSAGES, "Сообщения", NotificationManager.IMPORTANCE_HIGH),
            NotificationChannel(MISSED, "Пропущенные звонки", NotificationManager.IMPORTANCE_DEFAULT),
            NotificationChannel(CLAIMS, "Просьбы войти", NotificationManager.IMPORTANCE_HIGH),
            NotificationChannel(ONGOING, "Идёт разговор", NotificationManager.IMPORTANCE_DEFAULT).apply { setSound(null, null) },
            NotificationChannel(LINK, "Соединение с сервером", NotificationManager.IMPORTANCE_MIN).apply { setShowBadge(false) },
        ))
    }

    private fun base(channel: String, icon: Int = R.drawable.ic_message) =
        NotificationCompat.Builder(context, channel).setSmallIcon(icon).setColor(accent).setAutoCancel(true)

    private fun openApp(key: String, value: String): PendingIntent = PendingIntent.getActivity(context, (key + value).hashCode(),
        Intent(context, MainActivity::class.java).putExtra(key, value).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP), FLAGS)

    @SuppressLint("MissingPermission") // проверяется в canPost
    private fun post(tag: String?, id: Int, notification: Notification) { if (canPost) manager.notify(tag, id, notification) }

    val canPost get() = manager.areNotificationsEnabled() &&
        (android.os.Build.VERSION.SDK_INT < 33 || ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED)

    /** Человек выключил постоянное уведомление. Соединению это не мешает. */
    val isLinkHidden get() = manager.getNotificationChannel(LINK)?.importance == NotificationManager.IMPORTANCE_NONE

    fun message(n: NewMessages.Notice, sender: String, group: String?) {
        val person = Person.Builder().setName(sender).setKey(n.sender).build()
        post(n.room, ID_MESSAGE, base(MESSAGES)
            .setStyle(NotificationCompat.MessagingStyle(Person.Builder().setName("Вы").build())
                .setConversationTitle(group).setGroupConversation(group != null).addMessage(n.text, n.date, person))
            .setCategory(NotificationCompat.CATEGORY_MESSAGE).setWhen(n.date)
            // На заблокированном экране, где человек скрыл содержимое, текста не будет.
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .setPublicVersion(base(MESSAGES).setContentTitle("Рядом").setContentText("Новое сообщение").build())
            .setContentIntent(openApp(ROOM, n.room)).build())
    }

    /** Человека добавили в группу. Уведомление живёт, пока группу не откроют или в ней не напишут. */
    fun added(room: String, title: String, who: String) = post(room, ID_MESSAGE, base(MESSAGES).setContentTitle("Новая группа: $title").setContentText("Добавляет: $who")
        .setVisibility(NotificationCompat.VISIBILITY_PRIVATE).setPublicVersion(base(MESSAGES).setContentTitle("Рядом").setContentText("Новая группа").build())
        .setContentIntent(openApp(ROOM, room)).build())

    fun clearRoom(room: String) = manager.cancel(room, ID_MESSAGE)

    fun missed(callId: String, name: String) = post(callId, ID_MISSED, base(MISSED, R.drawable.ic_call).setContentTitle(name).setContentText("Пропущенный звонок")
        .setCategory(NotificationCompat.CATEGORY_MISSED_CALL).setContentIntent(openApp(TAB, AppModel.Tab.Calls.name)).build())

    fun claim(name: String) = post(null, ID_CLAIM, base(CLAIMS).setContentTitle("$name просит разрешения войти").setContentText("Сверьте цифры и решите, впустить ли человека.")
        .setContentIntent(openApp(TAB, AppModel.Tab.Contacts.name)).build())

    /** По приглашению вошёл новый человек: администратор узнаёт об этом сразу. */
    fun joined(member: Member) = post("joined", member.userId.hashCode(), base(CLAIMS).setContentTitle("${member.displayName} теперь в контактах")
        .setContentText(member.note?.let { "Приглашение для: $it" } ?: "Человек вошёл по вашему приглашению.").setContentIntent(openApp(TAB, AppModel.Tab.Contacts.name)).build())

    fun clearClaims() = manager.cancel(ID_CLAIM)
    fun clearAll() = manager.cancelAll()

    fun test() = post(null, ID_TEST, base(MESSAGES).setContentTitle("Рядом").setContentText("Проверка: уведомления работают").setTimeoutAfter(60_000).build())

    // Звонок

    private fun callScreen(answer: Boolean): PendingIntent = PendingIntent.getActivity(context, if (answer) 1 else 0,
        Intent(context, CallActivity::class.java).putExtra(CallActivity.ANSWER, answer).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK), FLAGS)

    private fun hangUp(): PendingIntent = PendingIntent.getBroadcast(context, 2, Intent(context, CallActionReceiver::class.java), FLAGS)

    fun incoming(name: String, video: Boolean) {
        val notification = base(CALLS, R.drawable.ic_call)
            .setStyle(NotificationCompat.CallStyle.forIncomingCall(Person.Builder().setName(name).setImportant(true).build(), hangUp(), callScreen(answer = true)).setIsVideo(video))
            .setContentText(if (video) "Видеозвонок в «Рядом»" else "Звонок в «Рядом»").setCategory(NotificationCompat.CATEGORY_CALL).setPriority(NotificationCompat.PRIORITY_MAX)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC).setOngoing(true).setAutoCancel(false)
            .setContentIntent(callScreen(answer = false)).setFullScreenIntent(callScreen(answer = false), true).build()
        notification.flags = notification.flags or Notification.FLAG_INSISTENT // звонит, пока не ответят
        post(null, ID_CALL, notification)
    }

    fun ongoing(name: String, connectedAt: Long?): Notification = base(ONGOING, R.drawable.ic_call)
        .setStyle(NotificationCompat.CallStyle.forOngoingCall(Person.Builder().setName(name).setImportant(true).build(), hangUp()))
        .setContentText(if (connectedAt == null) "Соединяем…" else "Идёт разговор").setCategory(NotificationCompat.CATEGORY_CALL)
        .setOngoing(true).setAutoCancel(false).setUsesChronometer(connectedAt != null).setWhen(connectedAt ?: System.currentTimeMillis())
        .setContentIntent(callScreen(answer = false)).build()

    fun updateOngoing(name: String, connectedAt: Long) = post(null, ID_CALL, ongoing(name, connectedAt))
    fun clearCall() = manager.cancel(ID_CALL)

    fun link(text: String): Notification = base(LINK).setContentTitle("Рядом").setContentText(text).setOngoing(true).setAutoCancel(false)
        .setSilent(true).setContentIntent(openApp(TAB, AppModel.Tab.Chats.name)).build()

    companion object {
        const val ROOM = "room"
        const val TAB = "tab"
        const val CALLS = "calls"
        const val MESSAGES = "messages"
        private const val MISSED = "missed"
        private const val CLAIMS = "claims"
        private const val ONGOING = "ongoing"
        const val LINK = "link"
        private const val ID_MESSAGE = 1
        private const val ID_MISSED = 2
        private const val ID_CLAIM = 3
        private const val ID_TEST = 4
        const val ID_CALL = 10
        const val ID_LINK = 11
        private const val FLAGS = PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
    }
}
