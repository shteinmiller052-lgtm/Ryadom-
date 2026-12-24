package app.ryadom.matrix

import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json
import org.matrix.rustcomponents.sdk.ClientException
import org.matrix.rustcomponents.sdk.CreateRoomParameters
import org.matrix.rustcomponents.sdk.ErrorKind
import org.matrix.rustcomponents.sdk.Membership
import org.matrix.rustcomponents.sdk.MembershipChange
import org.matrix.rustcomponents.sdk.MembershipState
import org.matrix.rustcomponents.sdk.OtherState
import org.matrix.rustcomponents.sdk.PowerLevels
import org.matrix.rustcomponents.sdk.Room
import org.matrix.rustcomponents.sdk.RoomHistoryVisibility
import org.matrix.rustcomponents.sdk.RoomInfo
import org.matrix.rustcomponents.sdk.RoomMember
import org.matrix.rustcomponents.sdk.RoomPreset
import org.matrix.rustcomponents.sdk.RoomVisibility
import org.matrix.rustcomponents.sdk.TimelineItemContent
import org.matrix.rustcomponents.sdk.UserPowerLevelUpdate
import uniffi.matrix_sdk.RoomMemberRole
import uniffi.ruma_events.StateEventType

/**
 * Группа это зашифрованная комната с именем. У личных чатов имени не бывает, поэтому по нему их и различают:
 * правило общее с iPhone. Имя, фото и состав сервер видит открыто, сообщения нет.
 */
internal val RoomInfo.isGroup get() = !rawName.isNullOrEmpty()

data class GroupMember(val userId: String, val isAdmin: Boolean, /** Приглашение ещё не принято: телефон давно не был в сети. */ val isInvited: Boolean)

/** Состав группы и то, что в ней можно именно вам. */
data class Group(val members: List<GroupMember>, val canAdd: Boolean, val canRemove: Boolean, val canEdit: Boolean, val canAppoint: Boolean)

/** Событие группы: одна служебная строка в переписке. */
sealed interface GroupEvent {
    data object Created : GroupEvent
    data class Added(val users: List<String>) : GroupEvent
    data class Left(val user: String) : GroupEvent
    data class Renamed(val name: String) : GroupEvent
    data object Photo : GroupEvent
    data class Appointed(val users: List<String>) : GroupEvent

    companion object {
        internal fun from(content: TimelineItemContent, sender: String): GroupEvent? = when (content) {
            is TimelineItemContent.RoomMembership -> when (content.change) {
                MembershipChange.INVITED -> Added(listOf(content.userId))
                MembershipChange.LEFT, MembershipChange.KICKED, MembershipChange.BANNED, MembershipChange.KICKED_AND_BANNED,
                MembershipChange.INVITATION_REJECTED, MembershipChange.INVITATION_REVOKED -> Left(content.userId)
                else -> null // приглашение принимает сам телефон, рассказывать об этом незачем
            }
            is TimelineItemContent.State -> when (val state = content.content) {
                is OtherState.RoomCreate -> Created
                is OtherState.RoomName -> state.name?.ifEmpty { null }?.let(::Renamed)
                is OtherState.RoomAvatar -> Photo
                is OtherState.RoomPowerLevels -> state.users.filter { (user, level) -> user != sender && level >= ADMIN && (state.previousUsers?.get(user) ?: 0) < ADMIN }.keys.toList().ifEmpty { null }?.let(::Appointed)
                else -> null
            }
            else -> null
        }

        /** Новую строку, которая продолжает прежнюю, показывать отдельно не нужно. */
        internal fun merge(before: GroupEvent?, next: GroupEvent, isSameSender: Boolean): GroupEvent? = when {
            // Имя, фото и права при создании группы это не перемены.
            before == Created && next !is Added && next !is Left -> Created
            before is Added && next is Added && isSameSender -> Added((before.users + next.users).distinct())
            else -> null
        }
    }
}

private const val ADMIN = 100L

/** Когда этот телефон оказался в группе: по этому времени новая группа стоит в списке, пока в ней молчат. */
internal class ArrivalStore(private val file: File) {
    private val format = MapSerializer(String.serializer(), Long.serializer())
    private var all: Map<String, Long> = runCatching { Json.decodeFromString(format, file.readText()) }.getOrDefault(emptyMap())

    /** Приглашение мог принять другой телефон того же человека: тогда это время, когда группу увидели здесь. */
    @Synchronized fun get(room: String): Long = all[room] ?: put(room)
    @Synchronized fun put(room: String): Long {
        val now = System.currentTimeMillis()
        all = all + (room to now)
        file.writeText(Json.encodeToString(format, all))
        return now
    }
}

/** Действия с группами. */
class Groups internal constructor(private val session: MatrixSession, private val arrivals: ArrivalStore) {
    private suspend fun room(id: String): Room = session.client.getRoom(id) ?: throw MatrixError.NotReady()

    fun isInside(id: String) = session.client.getRoom(id)?.membership() == Membership.JOINED

    /** `missed`: кого сервер пока не дал добавить. */
    class NewGroup(val id: String, val missed: List<String>)

    /** Создаёт группу. Фото лежит на сервере открыто, как фото профиля. */
    suspend fun create(name: String, users: List<String>, photo: ByteArray?): NewGroup {
        requireReady(users)
        val address = photo?.let { session.client.uploadMedia("image/jpeg", it, null) }
        val id = session.client.createRoom(CreateRoomParameters(
            name = name.trim(), isEncrypted = true, isDirect = false, visibility = RoomVisibility.Private, preset = RoomPreset.PRIVATE_CHAT,
            invite = emptyList(), avatar = address, historyVisibilityOverride = RoomHistoryVisibility.Invited,
            // Добавляют людей только администраторы группы.
            // Набор полный и общий с iPhone: пустой `events` стёр бы права по умолчанию. Создателя среди `users` быть не должно, у него и так все права.
            powerLevelContentOverride = PowerLevels(usersDefault = 0, eventsDefault = 0, stateDefault = 50, ban = 50, kick = 50, redact = 50, invite = 50, notifications = null, users = emptyMap(), events = mapOf(
                "m.room.name" to 50, "m.room.avatar" to 50, "m.room.topic" to 50, "m.room.canonical_alias" to 50,
                "m.room.power_levels" to 100, "m.room.history_visibility" to 100, "m.room.encryption" to 100, "m.room.server_acl" to 100, "m.room.tombstone" to 150,
            )),
        ))
        arrivals.put(id)
        session.book.startGroup(id)
        return NewGroup(id, invite(session.client.awaitRoomRemoteEcho(id), users))
    }

    suspend fun load(id: String): Group {
        val room = room(id)
        val levels = room.getPowerLevels()
        val people = try { read(room.members()) } catch (e: CancellationException) { throw e } catch (e: Exception) { read(room.membersNoSync()) } // без сети хватит и сохранённого
        val members = people.filter { it.membership == MembershipState.Join || it.membership == MembershipState.Invite }.map {
            GroupMember(it.userId, it.suggestedRoleForPowerLevel == RoomMemberRole.ADMINISTRATOR || it.suggestedRoleForPowerLevel == RoomMemberRole.CREATOR, it.membership == MembershipState.Invite)
        }
        return Group(members, canAdd = levels.canOwnUserInvite(), canRemove = levels.canOwnUserKick(), canEdit = levels.canOwnUserSendState(StateEventType.RoomName),
            canAppoint = levels.canOwnUserSendState(StateEventType.RoomPowerLevels))
    }

    private fun read(all: org.matrix.rustcomponents.sdk.RoomMembersIterator): List<RoomMember> =
        generateSequence { all.nextChunk(100u)?.takeIf { it.isNotEmpty() } }.flatten().toList()

    /** Возвращает тех, кого пока добавить не вышло. */
    suspend fun add(id: String, users: List<String>): List<String> { requireReady(users); return invite(room(id), users) }

    /** По одному: на много приглашений сразу сервер отвечает отказом, а на частые просит подождать. */
    private suspend fun invite(room: Room, users: List<String>): List<String> {
        var problem: Exception? = null
        val missed = users.filterNot { user ->
            try { session.book.invite(room.id(), user); patiently { room.inviteUserById(user) }; true } catch (e: CancellationException) { throw e } catch (e: Exception) { problem = e; false }
        }
        problem?.let { session.problem("приглашение в группу", it) }
        return missed
    }

    private suspend fun patiently(work: suspend () -> Unit) {
        repeat(3) {
            try { return work() } catch (e: ClientException.MatrixApi) {
                val pause = ((e.kind as? ErrorKind.LimitExceeded) ?: throw e).retryAfterMs?.toLong() ?: 2000
                if (pause > 10_000) throw e
                delay(pause)
            }
        }
        work()
    }

    suspend fun remove(id: String, user: String) = room(id).kickUser(user, null)
    suspend fun appoint(id: String, user: String) = room(id).updatePowerLevelsForUsers(listOf(UserPowerLevelUpdate(user, ADMIN)))
    suspend fun rename(id: String, name: String) = room(id).setName(name.trim())
    suspend fun setPhoto(id: String, jpeg: ByteArray?) = room(id).run { if (jpeg != null) uploadAvatar("image/jpeg", jpeg, null) else removeAvatar() }

    /** Единственный администратор перед выходом передаёт группу `heir`, иначе её больше никто не смог бы менять. */
    suspend fun leave(id: String, heir: String?) {
        if (heir != null) appoint(id, heir)
        room(id).leave()
    }

    /** Человек без ключей не прочитал бы в группе ничего. */
    private suspend fun requireReady(users: List<String>) { users.firstOrNull { session.hasNoKeys(it) }?.let { throw MatrixError.MemberNotReady(it) } }
}
