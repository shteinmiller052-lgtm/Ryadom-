// Сквозная проверка ядра приложения на настоящем сервере (см. server/tests/up.sh).
// Аргументы: ссылка и код администратора, папка для баз, файл с push от фальшивого APNs.
import Foundation
import RyadomCore
import RyadomMatrix

struct Failure: Error, CustomStringConvertible { let description: String }
func check(_ name: String, _ ok: Bool) throws {
    print(ok ? "✓ \(name)" : "✗ \(name)")
    if !ok { throw Failure(description: name) }
}

final class Box<T>: @unchecked Sendable {
    private var value: T
    private let lock = NSLock()
    init(_ v: T) { value = v }
    var get: T { lock.lock(); defer { lock.unlock() }; return value }
    func set(_ v: T) { lock.lock(); value = v; lock.unlock() }
    func update(_ f: (inout T) -> Void) { lock.lock(); f(&value); lock.unlock() }
}

func wait(_ name: String, seconds: Double = 25, _ ready: () async throws -> Bool) async throws {
    let end = Date().addingTimeInterval(seconds)
    while Date() < end {
        if try await ready() { return try check(name, true) }
        try await Task.sleep(nanoseconds: 150_000_000)
    }
    try check(name, false)
}

final class Phone: @unchecked Sendable {
    let name: String
    let key = DeviceKey()
    let root: URL
    var matrix: MatrixSession!
    let keychain = Box<StoredSession?>(nil)
    var stored: StoredSession! { keychain.get }
    var gate: GateClient!
    let chats = Box<[ChatSummary]>([])
    let signals = Box<[(CallSignal, SignalSender)]>([])
    init(_ name: String, _ root: URL) { self.name = name; self.root = root.appendingPathComponent(UUID().uuidString) }

    func signIn(claim: ClaimResult, server: URL, complete: Bool = true) async throws {
        let open = GateClient(server: server)
        let credentials = try await open.redeem(claim.claimId, key: key)
        let storeKey = Data((0 ..< 32).map { _ in UInt8.random(in: 0 ... 255) })
        (matrix, _) = try await MatrixSession.login(credentials, deviceName: name, root: root, storeKey: storeKey, load: { [keychain] in
            guard let s = keychain.get else { throw Failure(description: "нет сессии") }
            return s
        }, save: { [keychain] in keychain.set($0) })
        let token = stored.accessToken
        gate = GateClient(server: server, token: { token })
        if complete { try await gate.completeClaim(claim.claimId) }
        matrix.onChats = { [chats] in chats.set($0) }
        matrix.onSignal = { [signals] s, from in signals.update { $0.append((s, from)) } }
    }
}

/// Приглашённый сам выбирает имя. Стенд помнит прошлые прогоны, поэтому имя каждый раз новое.
func chooseName(_ person: Phone, _ invite: NewInvite, admin: Phone, open: GateClient) async throws -> ClaimResult {
    let link = InviteLink(invite.link)!, name = "Пётр \(UUID().uuidString.prefix(8))"
    func apply(_ name: String?, _ birthday: Birthday?) async throws -> ClaimResult {
        try await open.claim(link, code: invite.code, key: person.key, deviceModel: "iPhone", name: name, birthday: birthday)
    }
    func refusal(_ name: String?) async throws -> String {
        do { _ = try await apply(name, nil) } catch let error as GateError { return error.code }
        return ""
    }
    let first = try await refusal(nil), second = try await refusal("МИША"), third = try await refusal(name)
    try check("сервер просит выбрать имя", first == "name_required")
    try check("чужое имя занять нельзя", second == "name_taken")
    try check("после имени просит день рождения", third == "birthday_required")
    let claim = try await apply(name, Birthday(day: 1, month: 2))
    return claim
}

func twoPhones(_ first: Phone, _ second: Phone, admin: Phone) async throws {
    print("— Два телефона у одного человека")
    let user: String = first.matrix.userID, call = UUID().uuidString.lowercased(), name = "Мама \(UUID().uuidString.prefix(8))"
    let offer = CallSignal(callID: call, device: admin.matrix.deviceID, body: .offer(sdp: "OFFER", video: false, restart: false))
    try await admin.matrix.send(offer, to: user, device: nil)
    for phone in [first, second] {
        try await wait("вызов звонит: \(phone.name)") { phone.signals.get.contains { $0.0.callID == call && $0.1.isTrusted } }
    }
    let renamed = try await second.gate.rename(name)
    try check("имя сменилось", renamed.displayName == name && renamed.canRename == true)
    let everyone = try await admin.gate.members(), plain = try await second.gate.members()
    try check("пометку видит только пригласивший", everyone.contains { $0.note == "Папа" } && !plain.contains { $0.note == "Папа" })
    let seen = everyone.first { $0.userId == user }
    try check("новое имя видят остальные", seen?.displayName == name)
}

/// Дубль, в котором обе комнаты уже с сообщениями: так вышло у первых пользователей.
func twoChats(_ papa: Phone, _ mama: Phone, first: String, rooms: [String]) async throws {
    print("— Два непустых чата с одним человеком")
    let extra = try await papa.matrix.secondRoom(with: mama.matrix.userID)
    try await wait("вторая комната принята") { mama.matrix.hasJoined(extra) }
    let old1 = try await papa.matrix.chat(first), new1 = try await mama.matrix.chat(extra), seen1 = Box<[ChatMessage]>([]), seen2 = Box<[ChatMessage]>([])
    try await old1.send("Раз, первый чат")
    try await wait("первое сообщение дошло") { mama.chats.get.contains { $0.preview == "Раз, первый чат" } }
    try await new1.send("Два, второй чат")
    func rows(_ p: Phone, _ q: Phone) -> [ChatSummary] { p.chats.get.filter { $0.peerID == q.matrix.userID } }
    let all = Set(rooms + [extra])
    func isWhole(_ p: Phone, _ q: Phone) -> Bool {
        guard let row = rows(p, q).first, rows(p, q).count == 1 else { return false }
        return Set(row.rooms) == all && row.preview.hasSuffix("Два, второй чат")
    }
    try await wait("у обоих одна строка на все комнаты") { isWhole(papa, mama) && isWhole(mama, papa) }
    try check("непрочитанное из всех комнат", rows(mama, papa)[0].unread >= 1 && rows(papa, mama)[0].unread >= 1)
    let whole1 = try await papa.matrix.chat(rows(papa, mama)[0].rooms), whole2 = try await mama.matrix.chat(rows(mama, papa)[0].rooms)
    await whole1.observe { seen1.set($0) }
    await whole2.observe { seen2.set($0) }
    let ends = try await (whole1.loadOlder(), whole2.loadOlder())
    try await Task.sleep(for: .seconds(2))
    print("  начало загружено: \(ends); у папы \(seen1.get.map(\.text)), у мамы \(seen2.get.map(\.text))")
    let both = ["Раз, первый чат", "Два, второй чат"]
    try await wait("в ленте сообщения обеих комнат по порядку") { seen1.get.map(\.text) == both && seen2.get.map(\.text) == both }
    try await whole1.send("Ответ на первое", replyTo: seen1.get[0].eventID)
    try await wait("ответ виден с цитатой") { seen2.get.last?.quote?.text == both[0] }
    try await whole2.react(seen2.get[0].eventID!, emoji: "❤️")
    try await whole2.react(seen2.get[1].eventID!, emoji: "👍")
    try await wait("реакции попали в свои комнаты") { seen1.get[0].reactions.first?.emoji == "❤️" && seen1.get[1].reactions.first?.emoji == "👍" }
    try await whole2.send("Просто новое")
    try await wait("новое видно обоим последним") { seen1.get.last?.text == "Просто новое" && seen2.get.last?.text == "Просто новое" && seen1.get.count == 4 }
    await whole1.markRead(); await whole2.markRead()
    try await wait("прочитано во всех комнатах") { rows(mama, papa).first?.unread == 0 && rows(papa, mama).first?.unread == 0 }
}

/// Новому человеку звонят сразу после входа, когда общего чата ещё нет.
func firstCall(_ callers: [Phone], learns: Bool, admin: Phone, open: GateClient, root: URL, server: URL) async throws {
    print("— Звонок новому человеку сразу после входа, " + (learns ? "он узнал ключи сам" : "через общий чат"))
    let fresh = Phone("Новичок", root), invite = try await admin.gate.createInvite(note: "Новичок"), name = "Новичок \(UUID().uuidString.prefix(8))"
    let claim = try await open.claim(InviteLink(invite.link)!, code: invite.code, key: fresh.key, deviceModel: "iPhone", name: name, birthday: Birthday(day: 3, month: 3))
    async let signing: Void = fresh.signIn(claim: claim, server: server)
    // Контакт появляется у остальных раньше, чем телефон новичка настроит ключи.
    try await wait("новичок виден в контактах") { try await admin.gate.members().contains { $0.displayName == name } }
    let user = try await admin.gate.members().first { $0.displayName == name }!.userId, start = Date()
    var sent: [String: (String, Date)] = [:]
    func dial() async {
        for caller in callers {
            let call = UUID().uuidString.lowercased()
            sent[call] = (caller.name, Date())
            do {
                let changed = try await caller.matrix.hasChangedIdentity(user)
                if !learns { try await caller.matrix.prepareCall(with: user) }
                try await caller.matrix.send(.init(callID: call, device: caller.matrix.deviceID, body: .offer(sdp: "OFFER", video: false, restart: false)), to: user, device: nil)
                print(String(format: "  %.1f с: %@ отправил, ключ сменился: %@", Date().timeIntervalSince(start), caller.name, "\(changed)"))
            } catch { print(String(format: "  %.1f с: %@ не отправил: ", Date().timeIntervalSince(start), caller.name) + String(String(describing: error).prefix(160))) }
        }
    }
    if learns { await dial() }
    try await signing
    print(String(format: "  %.1f с: вход завершён", Date().timeIntervalSince(start)))
    var arrived = 0
    async let trust: Bool = fresh.matrix.isDeviceTrusted()
    try await fresh.matrix.start()
    if learns { await fresh.matrix.learnKeys(of: callers.map(\.matrix.userID)) }
    for _ in 0 ..< 3 {
        await dial()
        try await Task.sleep(for: .seconds(2))
        for (signal, sender) in fresh.signals.get where sent[signal.callID] != nil {
            let (who, at) = sent.removeValue(forKey: signal.callID)!
            if sender.isTrusted { arrived += 1 }
            print(String(format: "  новичок получил от %@ (набор на %.1f с), доверяет: %@", who, at.timeIntervalSince(start), "\(sender.isTrusted)"))
        }
    }
    let ready = await trust
    print("  телефон новичка подписан: \(ready), не дошло: \(sent.values.map { String(format: "%@ %.1f", $0.0, $0.1.timeIntervalSince(start)) }.sorted())")
    try check("все звонки после входа дошли и вызывают доверие", arrived >= callers.count * 3)
}

/// Человека приглашает не администратор, а находит его посторонний по короткому имени.
func strangers(_ admin: Phone, _ mama: Phone, _ papa: Phone, open: GateClient, root: URL, server: URL) async throws {
    print("— Свои контакты, короткое имя и поиск")
    let friend = Phone("Подруга", root), invite = try await mama.gate.invite(note: "подруга"), tag = UUID().uuidString.prefix(8).lowercased()
    let claim = try await open.claim(InviteLink(invite.link)!, code: invite.code, key: friend.key, deviceModel: "iPhone", name: "Марина", birthday: Birthday(day: 4, month: 4))
    try await friend.signIn(claim: claim, server: server)
    try await friend.matrix.start()
    friend.matrix.onChats = { [chats = friend.chats] in chats.set($0) }
    let id: String = friend.matrix.userID, papaID: String = papa.matrix.userID, name = "marina_" + tag
    let mine = try await mama.gate.members(), hers = try await friend.gate.members(), others = try await admin.gate.members(), all = try await admin.gate.everyone()
    try check("пригласившая и гостья видят друг друга", mine.contains { $0.userId == id && $0.note == "подруга" } && Set(hers.filter { !$0.isAdmin }.map(\.userId)) == [id, mama.matrix.userID]) // на стенде остаются администраторы прежних прогонов
    let boss: String = admin.matrix.userID
    try check("администратор есть в контактах сам", hers.contains { $0.userId == boss && $0.isAdmin })
    do { try await friend.gate.removeContact(boss); try check("администратора из контактов не убрать", false) } catch let e as GateError { try check("администратора из контактов не убрать", e.code == "admin_contact") }
    try check("у администратора её нет в контактах, но есть в общем списке", !others.contains { $0.userId == id } && all.contains { $0.userId == id && $0.invitedBy == mama.matrix.userID })
    let me = try await friend.gate.setUsername("@" + name.uppercased())
    try check("короткое имя принято", me.username == name && me.canInvite == true)
    do { _ = try await papa.gate.setUsername(name); try check("занятое имя не отдают", false) } catch let e as GateError { try check("занятое имя не отдают", e.code == "username_taken") }
    let part = try await papa.gate.find(username: String(name.dropLast())), found = try await papa.gate.find(username: name)
    try check("находится только точное имя", part == nil && found?.userId == id && found?.displayName == "Марина" && found?.birthday == nil)

    try await packs(mama, papa)

    // Пишет сразу, а звонит после добавления в контакты. Подруга его в контакты не добавляла.
    let call = UUID().uuidString.lowercased(), text = "Здравствуйте, это папа Миши"
    try await wait("телефон подруги подписан") { await friend.matrix.isDeviceTrusted() }
    do { _ = try await papa.gate.startCall(id: call, to: id, video: false); try check("звонок не из контактов отклонён", false) }
    catch let e as GateError { try check("звонок не из контактов отклонён", e.code == "not_contact") }
    try await papa.gate.addContact(id)
    let ringing = try await papa.gate.startCall(id: call, to: id, video: false)
    try check("звонок контакту идёт", ringing.state == .ringing)
    try await papa.matrix.prepareCall(with: id)
    try await papa.matrix.send(.init(callID: call, device: papa.matrix.deviceID, body: .offer(sdp: "OFFER", video: false, restart: false)), to: id, device: nil)
    try await wait("звонок незнакомца дошёл и вызывает доверие") { friend.signals.get.contains { $0.0.callID == call && $0.1.isTrusted } }
    let room = try await papa.matrix.directRoom(with: id), chat = try await papa.matrix.chat(room)
    try await chat.send(text)
    try await wait("сообщение незнакомца дошло") { friend.chats.get.contains { $0.peerID == papaID && $0.preview == text } }
    try await stickers(papa, friend, chat: chat, root: root)
    let named = try await friend.gate.members().first { $0.username?.isEmpty == false }
    if let named { try await cards(papa, friend, about: named) }
    try check("карточку проверили", named != nil)
    try await searching(papa, friend)
    try await keeping(papa, friend, chat: chat, root: root)
    let card = try await friend.gate.people([papaID, "@net:nowhere"])
    try check("имя незнакомца известно", card.count == 1 && card[0].userId == papaID && !card[0].displayName.isEmpty)
    try await friend.gate.addContact(papaID)
    let added = try await friend.gate.members(), back = try await papa.gate.members()
    let both = added.first { $0.userId == papaID }?.birthday != nil && back.contains { $0.userId == id }
    _ = try await papa.gate.presence(isActive: true, ask: [])
    let here = try await friend.gate.presence(isActive: true, ask: [papaID])
    try check("взаимный контакт в сети", here.count == 1 && here[0].online)
    _ = try await papa.gate.presence(isActive: false, ask: [])
    let gone = try await friend.gate.presence(isActive: true, ask: [papaID, "@net:nowhere"])
    try check("ушёл из сети", gone.count == 1 && !gone[0].online && gone[0].text() == "был(а) в сети только что")
    try check("после взаимного добавления виден день рождения", both)
    try await friend.gate.removeContact(papaID)
    let removed = try await friend.gate.members()
    try check("контакт убран", !removed.contains { $0.userId == papaID })
    let hidden = try await friend.gate.presence(isActive: true, ask: [papaID])
    try check("не взаимному статус не виден", hidden.isEmpty)

    // Блокировка одного не должна задевать переписку с другими.
    let hello = "Марина, привет", mamaID: String = mama.matrix.userID
    try await mama.matrix.chat(try await mama.matrix.directRoom(with: id)).send(hello)
    func hasHello() -> Bool { friend.chats.get.contains { $0.peerID == mamaID && $0.preview == hello } }
    try await wait("сообщение мамы видно в списке") { hasHello() }
    try await friend.matrix.setBlocked(papaID, true)
    let list = try await friend.matrix.blocked()
    try check("список заблокированных", list == [papaID])
    try await Task.sleep(for: .seconds(1))
    let unwanted = UUID().uuidString.lowercased()
    try await chat.send("Ещё одно")
    try await papa.matrix.send(.init(callID: unwanted, device: papa.matrix.deviceID, body: .offer(sdp: "OFFER", video: false, restart: false)), to: id, device: nil)
    try await Task.sleep(for: .seconds(4))
    print("  сигнал заблокированного дошёл до телефона: \(friend.signals.get.contains { $0.0.callID == unwanted }), чат: \(friend.chats.get.filter { $0.peerID == papaID }.map(\.preview))")
    try check("сообщение заблокированного не пришло", !friend.chats.get.contains { $0.preview == "Ещё одно" })
    print("  строка мамы после блокировки: \(friend.chats.get.filter { $0.peerID == mamaID }.map(\.preview))")
    try await wait("после блокировки строка мамы на месте") { hasHello() }
    try await friend.matrix.setBlocked(papaID, false)
    try await Task.sleep(for: .seconds(4))
    print("  строка мамы после разблокировки: \(friend.chats.get.filter { $0.peerID == mamaID }.map(\.preview))")
    try await wait("после разблокировки строка мамы на месте") { hasHello() }
    try await chat.send("После разблокировки")
    try await wait("после разблокировки переписка идёт") { friend.chats.get.contains { $0.preview == "После разблокировки" } }
}

func groups(_ admin: Phone, _ mama: Phone, _ papa: Phone) async throws {
    print("— Группа")
    let ids = [mama.matrix.userID, papa.matrix.userID], me: String = admin.matrix.userID
    let made = try await admin.matrix.createGroup(name: " Семья ", people: ids, photo: Data([0xFF, 0xD8, 0xFF, 0xE0])), room = made.id
    try check("приглашены все", made.missing.isEmpty)
    for phone in [admin, mama, papa] {
        try await wait("группа видна сама: \(phone.name)") {
            phone.chats.get.contains { $0.id == room && $0.isGroup && $0.title == "Семья" && $0.groupSize == 3 && $0.peerID == nil && $0.date != nil }
        }
    }
    let a = try await admin.matrix.chat(room), m = try await mama.matrix.chat(room), p = try await papa.matrix.chat(room)
    let aList = Box<[ChatMessage]>([]), mList = Box<[ChatMessage]>([]), pList = Box<[ChatMessage]>([])
    await a.observe { aList.set($0) }; await m.observe { mList.set($0) }; await p.observe { pList.set($0) }
    _ = try await a.loadOlder()
    try await wait("служебные строки группы") {
        let events = aList.get.compactMap(\.event)
        return events.first == .created && ids.allSatisfy { events.contains(.added($0)) } && !events.contains(.renamed("Семья"))
    }
    try await a.send("Всем привет")
    try await wait("сообщение прочитали оба") { mList.get.contains { $0.text == "Всем привет" && $0.isContent } && pList.get.contains { $0.text == "Всем привет" && $0.isContent } }
    try await wait("в списке видно, кто написал") { mama.chats.get.contains { $0.id == room && $0.previewSender == me && $0.preview == "Всем привет" } }
    try await wait("фото группы у участника") { try await mama.matrix.groupPhotoAddress(room) != nil }

    print("— Голосовое")
    let file = FileManager.default.temporaryDirectory.appendingPathComponent("Голосовое сообщение.m4a")
    try Data((0 ..< 9000).map { _ in UInt8.random(in: 0 ... 255) }).write(to: file)
    let levels = (0 ..< 640).map { Float($0 % 64) / 63 }
    try await m.send(.voice(file, duration: 12.4, levels: levels))
    try await wait("голосовое пришло в группу") { pList.get.contains { $0.attachment?.kind == .voice && $0.eventID != nil } }
    let voice = pList.get.last { $0.attachment?.kind == .voice }!.attachment!
    try check("длительность и волна целы", abs((voice.duration ?? 0) - 12.4) < 0.01 && voice.waveform.count == 100 && (voice.waveform.max() ?? 0) > 0.98 && voice.waveform.min()! >= 0)
    let saved = try await papa.matrix.download(voice, to: papa.root), sent = try Data(contentsOf: file), got = try Data(contentsOf: saved)
    try check("голосовое расшифровано без изменений", sent == got && voice.mimeType == "audio/mp4")
    try await wait("в списке написано про голосовое") { papa.chats.get.contains { $0.id == room && $0.preview == "Голосовое сообщение" } }

    print("— Права в группе")
    let forMama = try await mama.matrix.groupInfo(room), forAdmin = try await admin.matrix.groupInfo(room)
    try check("управляет только создатель", !forMama.canManage && forAdmin.canManage && forAdmin.people.filter(\.isAdmin).map(\.id) == [me] && forAdmin.people.filter(\.isBelowMe).count == 2)
    func isRefused(_ work: () async throws -> Void) async -> Bool { do { try await work(); return false } catch { return true } }
    let refused1 = await isRefused { try await mama.matrix.remove(papa.matrix.userID, from: room) }
    let refused2 = await isRefused { try await mama.matrix.renameGroup(room, to: "Чужое") }
    let refused3 = await isRefused { try await mama.matrix.add(["@nobody:" + me.split(separator: ":")[1]], to: room) }
    try check("участник не удаляет, не переименовывает и не добавляет", refused1 && refused2 && refused3)
    var isLast = false
    do { try await admin.matrix.leaveGroup(room) } catch MatrixError.lastAdmin { isLast = true }
    try check("единственный администратор не бросает группу", isLast)

    try await admin.matrix.remove(papa.matrix.userID, from: room)
    try await wait("у удалённого группа исчезла") { !papa.chats.get.contains { $0.id == room } }
    try await a.send("Без папы СЕКРЕТ-7319")
    try await wait("оставшийся читает дальше") { mList.get.contains { $0.text.hasPrefix("Без папы") && $0.isContent } }
    try await wait("удаление видно в ленте") { mList.get.contains { $0.event == .removed(papa.matrix.userID) && $0.sender == me } }
    try await admin.matrix.add([papa.matrix.userID], to: room)
    try await wait("вернули: группа снова видна сама") { papa.chats.get.contains { $0.id == room } }
    try await a.send("Папа вернулся")
    let p2 = try await papa.matrix.chat(room), p2List = Box<[ChatMessage]>([])
    await p2.observe { p2List.set($0) }
    _ = try await p2.loadOlder()
    try await wait("вернувшийся читает новое") { p2List.get.contains { $0.text == "Папа вернулся" && $0.isContent } }
    try check("написанное без него ему не видно", !p2List.get.contains { $0.text.contains("СЕКРЕТ") })

    try await admin.matrix.setAdmin(mama.matrix.userID, true, in: room)
    try await wait("новый администратор управляет") { try await mama.matrix.groupInfo(room).canManage }
    try await mama.matrix.renameGroup(room, to: "Наши")
    try await wait("новое имя у всех и в ленте") { papa.chats.get.contains { $0.id == room && $0.title == "Наши" } && aList.get.contains { $0.event == .renamed("Наши") } && aList.get.contains { $0.event == .admin(mama.matrix.userID, isOn: true) } }
    try await admin.matrix.leaveGroup(room)
    try await wait("вышедший не видит группу, остальные видят") { !admin.chats.get.contains { $0.id == room } && mama.chats.get.contains { $0.id == room && $0.groupSize == 2 } }
}

/// Группа из двоих не должна слиться с личным чатом тех же людей.
func smallGroup(_ papa: Phone, _ mama: Phone, direct: String, notReady: String) async throws {
    print("— Группа из двоих и личный чат")
    let user: String = mama.matrix.userID
    let room = try await papa.matrix.createGroup(name: "Двое", people: [user], photo: nil).id
    try await wait("маленькая группа видна обоим") { [papa, mama].allSatisfy { $0.chats.get.contains { $0.id == room && $0.isGroup && $0.rooms == [room] } } }
    let chat = try await papa.matrix.chat(room)
    try await chat.send("Мы вдвоём")
    try await wait("сообщение дошло") { mama.chats.get.contains { $0.id == room && $0.preview == "Мы вдвоём" } }
    let one = try await papa.matrix.directRoom(with: user), two = try await mama.matrix.directRoom(with: papa.matrix.userID)
    try check("личный чат остался отдельным", one != room && two != room && one == two)
    var isEarly = false
    do { try await papa.matrix.add([notReady], to: room) } catch MatrixError.memberNotReady { isEarly = true }
    try check("человека без ключей в группу не добавить", isEarly)
}

func run() async throws {
    let args = CommandLine.arguments
    let invite = InviteLink(args[1])!, code = args[2], root = URL(fileURLWithPath: args[3]), pushLog = args[4]
    let server = invite.server, open = GateClient(server: server)
    func pushes() -> [[String: Any]] {
        ((try? String(contentsOfFile: pushLog, encoding: .utf8)) ?? "").split(separator: "\n")
            .compactMap { try? JSONSerialization.jsonObject(with: Data($0.utf8)) as? [String: Any] }
    }
    func payload(_ kind: String, after n: Int = 0) -> [String: Any]? {
        pushes().dropFirst(n).compactMap { $0["body"] as? [String: Any] }.last { $0["kind"] as? String == kind }
    }

    print("— Регистрация")
    let admin = Phone("Миша", root)
    let c1 = try await open.claim(invite, code: code, key: admin.key, deviceModel: "iPhone", name: nil, birthday: Birthday(day: 8, month: 3), asksName: false)
    try check("первый администратор входит по приглашению с сервера", c1.status == "approved")
    try await admin.signIn(claim: c1, server: server)
    let me = try await admin.gate.me()
    try check("роль администратора", me.isAdmin)
    try await admin.gate.registerPush(.alert, token: String(repeating: "a1", count: 32), sandbox: false)

    let mama = Phone("Мама", root)
    let new = try await admin.gate.createInvite(note: "Мама")
    let link = InviteLink(new.link)!
    do { _ = try await open.claim(link, code: new.code == "000000" ? "1" : "000000", key: mama.key, deviceModel: "iPhone", name: nil, birthday: Birthday(day: 8, month: 3), asksName: false); try check("неверный код отклонён", false) }
    catch let e as GateError { try check("неверный код отклонён", e.code == "code_wrong") }
    do { _ = try await open.claim(link, code: new.code, key: mama.key, deviceModel: "iPhone 13", name: nil, birthday: nil, asksName: false); try check("день рождения обязателен", false) }
    catch let e as GateError { try check("день рождения обязателен", e.code == "birthday_required") }
    let c2 = try await open.claim(link, code: new.code, key: mama.key, deviceModel: "iPhone 13", name: nil, birthday: Birthday(day: 8, month: 3), asksName: false)
    try check("новый человек входит без ожидания", c2.status == "approved")
    let status = try await open.claimStatus(c2.claimId, key: mama.key)
    try check("заявка одобрена", status == "approved")
    try await wait("администратор получил push о новом человеке") { payload("claim") != nil }
    try await mama.signIn(claim: c2, server: server)
    let family = try await mama.gate.members()
    try check("оба видят друг друга в списке участников", Set(family.map(\.userId)).isSuperset(of: [admin.matrix.userID, mama.matrix.userID]))
    try check("день рождения виден участникам", family.first { $0.userId == mama.matrix.userID }?.birthday?.text == "03-08")

    print("— Ключи")
    try await admin.matrix.start()
    try await mama.matrix.start()
    try await wait("оба телефона подписаны своими владельцами") {
        let a = await admin.matrix.isDeviceTrusted(), m = await mama.matrix.isDeviceTrusted()
        return a && m
    }
    let first = try await mama.matrix.createRecoveryKey(replacing: false)
    try check("ключ восстановления создан", (first ?? "").count > 40)
    let again = try await mama.matrix.createRecoveryKey(replacing: false)
    try check("существующий ключ сам не заменяется", again == nil)
    let replaced = try await mama.matrix.createRecoveryKey(replacing: true)
    let recovery = replaced ?? ""
    try check("потерянный ключ заменяется новым", recovery.count > 40 && recovery != first)

    print("— Вход, прерванный на середине")
    let papa = Phone("Папа", root)
    let pi = try await admin.gate.createInvite(note: "Папа")
    let c4 = try await chooseName(papa, pi, admin: admin, open: open)
    try await papa.signIn(claim: c4, server: server, complete: false)
    papa.matrix = nil // приложение закрыли, пока шифрование настраивалось
    let papaKeys = papa.keychain
    papa.matrix = try await MatrixSession.restore(papa.stored, root: papa.root, process: .app, load: { papaKeys.get! }, save: { papaKeys.set($0) })
    try await papa.gate.completeClaim(c4.claimId)
    do { try await papa.gate.completeClaim(c4.claimId); try check("повторное завершение входа распознаётся", false) }
    catch let e as GateError { try check("повторное завершение входа распознаётся", e.code == "state") }
    try await papa.matrix.start()
    try await wait("телефон подписан после перезапуска") { await papa.matrix.isDeviceTrusted() }
    let papaKey = try await papa.matrix.createRecoveryKey(replacing: false)
    try check("ключ восстановления создан после перезапуска", (papaKey ?? "").count > 40)
    papa.matrix.onChats = { [chats = papa.chats] in chats.set($0) }

    print("— Третий человек пишет первым")
    let fromPapa = try await papa.matrix.directRoom(with: admin.matrix.userID)
    let pt = try await papa.matrix.chat(fromPapa), pt1 = Box<[ChatMessage]>([])
    await pt.observe { pt1.set($0) }
    try await pt.send("Привет от третьего")
    try await wait("сообщение третьего пришло администратору") { admin.chats.get.contains { $0.id == fromPapa && $0.preview == "Привет от третьего" } }
    let back = try await admin.matrix.directRoom(with: papa.matrix.userID)
    try check("ответ идёт в тот же чат", back == fromPapa)
    let at = try await admin.matrix.chat(back), at1 = Box<[ChatMessage]>([])
    await at.observe { at1.set($0) }
    try await at.send("И тебе привет, третий")
    try await wait("третий прочитал ответ") { pt1.get.contains { $0.text == "И тебе привет, третий" && $0.isContent } }

    if let flag = ProcessInfo.processInfo.environment["NET_OFF_FILE"] {
        print("— Обрыв связи во время отправки")
        _ = FileManager.default.createFile(atPath: flag, contents: nil)
        try await Task.sleep(for: .seconds(1))
        try await at.send("Без связи")
        try await launchOffline(papa)
        try await Task.sleep(for: .seconds(18))
        print("  при обрыве статус: \(at1.get.last.map { "\($0.status)" } ?? "нет")")
        try FileManager.default.removeItem(atPath: flag)
        try await at.send("Связь вернулась")
        try await wait("после обрыва сообщения ушли сами", seconds: 60) { pt1.get.contains { $0.text == "Без связи" } && pt1.get.contains { $0.text == "Привет от третьего" } && pt1.get.contains { $0.text == "Связь вернулась" } }
    }

    try await strangers(admin, mama, papa, open: open, root: root, server: server)
    try await firstCall([admin, mama], learns: true, admin: admin, open: open, root: root, server: server)
    try await firstCall([admin, mama], learns: false, admin: admin, open: open, root: root, server: server)
    if ProcessInfo.processInfo.environment["ONLY_CALL"] != nil { return }

    print("— Человек ещё входит")
    let ni = try await admin.gate.createInvite(note: "Новый")
    let newKey = DeviceKey()
    let cn = try await open.claim(InviteLink(ni.link)!, code: ni.code, key: newKey, deviceModel: "iPhone", name: nil, birthday: Birthday(day: 2, month: 2), asksName: false)
    let newID = try await open.redeem(cn.claimId, key: newKey).userId
    let tooEarly = try await admin.matrix.chat(try await admin.matrix.directRoom(with: newID))
    do { try await tooEarly.send("рано"); try check("тому, у кого нет ключей, сообщение не уходит", false) }
    catch MatrixError.peerNotReady { try check("тому, у кого нет ключей, сообщение не уходит", true) }

    print("— Двое начали чат одновременно")
    async let one = papa.matrix.directRoom(with: mama.matrix.userID)
    async let two = mama.matrix.directRoom(with: papa.matrix.userID)
    let rooms = try await [one, two]
    try await Task.sleep(for: .seconds(3))
    let again1 = try await papa.matrix.directRoom(with: mama.matrix.userID), again2 = try await mama.matrix.directRoom(with: papa.matrix.userID)
    print("  \(rooms) -> \(again1), \(again2)")
    try check("оба выбрали один чат (создано: \(Set(rooms).count))", again1 == again2)
    try await wait("пустой дубль не показан") { papa.chats.get.filter { $0.peerID == mama.matrix.userID }.count == 1 && mama.chats.get.filter { $0.peerID == papa.matrix.userID }.count == 1 }

    try await twoChats(papa, mama, first: again1, rooms: rooms)
    try await groups(admin, mama, papa)
    try await smallGroup(papa, mama, direct: again1, notReady: newID)
    await papa.matrix.stop()

    print("— Сообщения")
    try await mama.gate.registerPush(.voip, token: String(repeating: "b2", count: 32), sandbox: false)
    try await mama.matrix.registerPusher(token: String(repeating: "c3", count: 32), appID: "app.ryadom.test", deviceName: "Мама")
    let room = try await admin.matrix.directRoom(with: mama.matrix.userID)
    try await wait("чат появился у мамы сам") { mama.chats.get.contains { $0.id == room } }
    let a = try await admin.matrix.chat(room), m = try await mama.matrix.chat(room)
    let aList = Box<[ChatMessage]>([]), mList = Box<[ChatMessage]>([])
    await a.observe { aList.set($0) }
    await m.observe { mList.set($0) }
    let secret = "Мама, привет! СЕКРЕТ-7319"
    let before = pushes().count
    try await a.send(secret)
    try await wait("мама прочитала расшифрованное сообщение") { mList.get.contains { $0.text == secret && $0.isContent } }
    let event = mList.get.last { $0.text == secret }!.eventID!
    await m.markRead()
    try await wait("у отправителя статус «прочитано»") { aList.get.contains { $0.text == secret && $0.status == .read } }
    try await m.react(event, emoji: "❤️")
    try await m.send("И тебе привет", replyTo: event)
    try await wait("реакция и ответ дошли") {
        aList.get.contains { $0.reactions.first?.emoji == "❤️" } && aList.get.contains { $0.text == "И тебе привет" && $0.quote?.text == secret }
    }
    try await a.edit(event, text: "Исправлено")
    try await wait("правка дошла") { mList.get.contains { $0.text == "Исправлено" && $0.isEdited } }

    print("— Вложения")
    let folder = root.appendingPathComponent("files"), inbox = root.appendingPathComponent("inbox")
    try FileManager.default.createDirectory(at: folder, withIntermediateDirectories: true)
    let content = Data((0 ..< 3_000_000).map { UInt8(truncatingIfNeeded: $0 &* 31) })
    func outgoing(_ kind: Attachment.Kind, _ name: String, _ mime: String) throws -> Outgoing {
        let file = folder.appendingPathComponent(name)
        try content.write(to: file)
        return Outgoing(kind: kind, file: file, mimeType: mime, width: kind == .file ? nil : 1600, height: kind == .file ? nil : 1200,
                        duration: kind == .video ? 12.5 : nil, thumbnail: kind == .file ? nil : .init(jpeg: Data(repeating: 9, count: 5000), width: 800, height: 600))
    }
    for (kind, name, mime) in [(Attachment.Kind.photo, "фото.jpg", "image/jpeg"), (.video, "видео.mp4", "video/mp4"), (.file, "Билеты Бостон.pdf", "application/pdf")] {
        let item = try outgoing(kind, name, mime)
        try await a.send(item, caption: kind == .photo ? "Подпись" : nil)
        try FileManager.default.removeItem(at: item.file) // очередь уже держит свою копию
        try await wait("\(name): дошло") { mList.get.contains { $0.attachment?.name == name && $0.attachment?.kind == kind } }
        let got = mList.get.last { $0.attachment?.name == name }!, attachment = got.attachment!
        if kind != .file {
            let small = try await mama.matrix.preview(of: attachment, in: inbox)
            try check("\(name): размеры и миниатюра", attachment.width == 1600 && attachment.height == 1200 && small?.count == 5000)
        }
        if kind == .photo { try check("подпись под фото", attachment.caption == "Подпись" && got.text == "Подпись") }
        if kind == .video { try check("длительность видео", abs((attachment.duration ?? 0) - 12.5) < 0.01) }
        let file = try await mama.matrix.download(attachment, to: inbox)
        try check("\(name): скачан целиком", try Data(contentsOf: file) == content)
        try await wait("\(name): у отправителя отправлено") { aList.get.contains { $0.attachment?.name == name && $0.eventID != nil } }
    }

    print("— Фото профиля и код безопасности")
    let picture = Data([0xFF, 0xD8, 0xFF, 0xE0]) + Data(repeating: 7, count: 60000)
    try await admin.matrix.setPhoto(picture)
    let address = try await mama.matrix.photoAddress(of: admin.matrix.userID)
    try check("контакт видит новое фото", address?.hasPrefix("mxc://") == true)
    let received = try await mama.matrix.photo(at: address!)
    try check("фото дошло целиком", received == picture)
    try await admin.matrix.setPhoto(nil)
    let gone = try await mama.matrix.photoAddress(of: admin.matrix.userID)
    try check("фото убрано", (gone ?? "").isEmpty)
    let codeA = try await admin.matrix.safetyCode(with: mama.matrix.userID), codeM = try await mama.matrix.safetyCode(with: admin.matrix.userID)
    try check("код безопасности у двоих одинаковый", codeA?.count == 8 && codeA == codeM)
    try await admin.matrix.setFavourite(room, true)
    try await wait("чат закрепился") { admin.chats.get.first { $0.id == room }?.isFavourite == true }

    await mama.matrix.stop()
    try await a.send("Второе СЕКРЕТ-7319")
    try await wait("push о сообщении ушёл") { payload("message", after: before) != nil }
    try await wait("текст уведомления расшифрован на телефоне") {
        guard let p = payload("message", after: before), let r = p["room_id"] as? String, let e = p["event_id"] as? String else { return false }
        let stored = mama.stored!
        let nse = try await MatrixSession.restore(stored, root: mama.root, process: .notifications, roomID: r, load: { stored }, save: { _ in })
        let text = try await nse.notificationText(roomID: r, eventID: e)
        return text?.body == "Второе СЕКРЕТ-7319" && text?.sender == "Миша"
    }
    let raw = (try? String(contentsOfFile: pushLog, encoding: .utf8)) ?? ""
    try check("в push нет ни текста, ни имён", !raw.contains("СЕКРЕТ") && !raw.contains("Миша") && !raw.contains("\\u0421\\u0415\\u041a") && raw.count > 100)
    try await mama.matrix.start()

    print("— Подмена ключа")
    let pinFile = admin.root.appendingPathComponent(admin.stored.storeID).appendingPathComponent("pins.json")
    let goodPins = try Data(contentsOf: pinFile)
    try JSONEncoder().encode([mama.matrix.userID: "другой ключ"]).write(to: pinFile)
    do { try await a.send("не должно уйти"); try check("отправка остановлена, если ключ собеседника другой", false) }
    catch is MatrixError { try check("отправка остановлена, если ключ собеседника другой", true) }
    try goodPins.write(to: pinFile)

    print("— Звонок")
    let call = UUID().uuidString.lowercased()
    _ = try await admin.gate.startCall(id: call, to: mama.matrix.userID, video: false)
    var out = CallMachine(callID: call, peer: mama.matrix.userID, ownDevice: admin.matrix.deviceID, direction: .outgoing)
    var inc = CallMachine(callID: call, peer: admin.matrix.userID, ownDevice: mama.matrix.deviceID, direction: .incoming)
    try await admin.matrix.send(.init(callID: call, device: admin.matrix.deviceID, body: .offer(sdp: "OFFER", video: false, restart: false)), to: mama.matrix.userID, device: nil)
    try await wait("VoIP push разбудил телефон") { payload("call")?["call_id"] as? String == call }
    try await wait("предложение звонка пришло от подтверждённого устройства") {
        mama.signals.get.contains { $0.0.callID == call && $0.1.isTrusted && $0.1.userID == admin.matrix.userID }
    }
    for (s, from) in mama.signals.get { _ = inc.handle(.signal(s, from)) }
    try check("ответ принят автоматом звонка", inc.handle(.userAnswered) == [.claimAnswer, .applyOffer(sdp: "OFFER")])
    try await mama.gate.answerCall(id: call)
    try await mama.matrix.send(.init(callID: call, device: mama.matrix.deviceID, body: .answer(sdp: "ANSWER")), to: admin.matrix.userID, device: admin.matrix.deviceID)
    try await wait("ответ дошёл до звонящего") { !admin.signals.get.isEmpty }
    let (s, from) = admin.signals.get[0]
    try check("звонящий соединяется именно с маминым телефоном", out.handle(.signal(s, from)) == [.applyAnswer(sdp: "ANSWER")] && out.peerDevice == mama.matrix.deviceID)
    let ice = try await mama.gate.iceServers()
    try check("выданы адреса TURN", ice.contains { $0.credential != nil && $0.urls.contains { $0.hasPrefix("turns:") } })
    async let ended = mama.gate.waitCall(id: call, known: .answered)
    try await Task.sleep(nanoseconds: 300_000_000)
    try await admin.gate.endCall(id: call)
    let final = try await ended
    try check("отбой виден второму телефону сразу", final.state == .ended)

    print("— Новый телефон мамы")
    let phone2 = Phone("Мама, новый", root)
    let di = try await admin.gate.createDeviceInvite(userID: mama.matrix.userID)
    let c3 = try await open.claim(InviteLink(di.link)!, code: di.code, key: phone2.key, deviceModel: "iPhone 17", name: nil, birthday: Birthday(day: 8, month: 3), asksName: false)
    try check("новый телефон ждёт решения", c3.status == "pending")
    do { _ = try await open.redeem(c3.claimId, key: phone2.key); try check("до решения администратора входа нет", false) }
    catch let e as GateError { try check("до решения администратора входа нет", e.code == "state") }
    let pending = try await admin.gate.pendingClaims()
    try check("цифры для сверки совпали на двух телефонах",
              pending.first { $0.id == c3.claimId }?.pairingCode == PairingCode.make(claimID: c3.claimId, publicKey: phone2.key.publicKey))
    try await admin.gate.decide(c3.claimId, approve: true)
    try await phone2.signIn(claim: c3, server: server)
    let early = await phone2.matrix.isDeviceTrusted()
    try check("без ключа восстановления новому телефону не доверяют", phone2.matrix.userID == mama.matrix.userID && !early)
    let fake = UUID().uuidString.lowercased(), count = admin.signals.get.count
    try await phone2.matrix.start()
    try await phone2.matrix.send(.init(callID: fake, device: phone2.matrix.deviceID, body: .hangup), to: admin.matrix.userID, device: nil)
    // Контрольный сигнал от подписанного телефона уходит позже: когда он дошёл, первый точно уже обработан.
    let control = UUID().uuidString.lowercased()
    try await mama.matrix.send(.init(callID: control, device: mama.matrix.deviceID, body: .hangup), to: admin.matrix.userID, device: nil)
    try await wait("сигнал подписанного телефона дошёл") { admin.signals.get.contains { $0.0.callID == control && $0.1.isTrusted } }
    let suspicious = admin.signals.get.dropFirst(count).filter { $0.0.callID == fake }
    print("  сигнал неподписанного телефона:", suspicious.isEmpty ? "отброшен SDK" : "доставлен с пометкой")
    try check("сигналу неподписанного телефона не доверяют", suspicious.allSatisfy { !$0.1.isTrusted })
    try await a.send("Только для подписанных СЕКРЕТ-7319")
    try await wait("старый телефон новое сообщение видит") { mList.get.contains { $0.text.hasPrefix("Только для") } }
    try await wait("чат виден на новом телефоне") { phone2.chats.get.contains { $0.id == room } }
    let p2 = try await phone2.matrix.chat(room), pList = Box<[ChatMessage]>([])
    await p2.observe { pList.set($0) }
    _ = try await p2.loadOlder()
    try await Task.sleep(nanoseconds: 2_500_000_000)
    try check("неподписанный телефон не может прочитать переписку", !pList.get.isEmpty && !pList.get.contains { $0.text.contains("СЕКРЕТ") || $0.text == "Исправлено" })
    try await phone2.matrix.recover(key: recovery)
    try await wait("после ключа восстановления телефон подтверждён") { await phone2.matrix.isDeviceTrusted() }
    try await wait("старая переписка открылась") { pList.get.contains { $0.text == "Исправлено" } }

    try await twoPhones(mama, phone2, admin: admin)

    print("— Отзыв потерянного телефона")
    let revoked = Box(false)
    mama.matrix.onRevoked = { revoked.set(true) }
    try await admin.gate.revokeDevice(mama.matrix.deviceID, of: mama.matrix.userID)
    do { _ = try await mama.gate.members(); try check("отозванный телефон потерял доступ", false) }
    catch let e as GateError { try check("отозванный телефон потерял доступ", e.code == "unauthorized") }
    try await wait("приложение узнало об отзыве") { revoked.get }
    let still = try await phone2.gate.members()
    try check("новый телефон работает", still.contains { $0.userId == mama.matrix.userID })
    try await papa.matrix.start() // раньше его телефон был выключен
    try await newcomers(admin, papa, third: phone2)
}

if ProcessInfo.processInfo.environment["SDK_LOG"] != nil { try? enableSDKLog() }
do { try await run(); print("ВСЁ ПРОШЛО"); exit(0) } catch { print("СБОЙ:", error); exit(1) }
