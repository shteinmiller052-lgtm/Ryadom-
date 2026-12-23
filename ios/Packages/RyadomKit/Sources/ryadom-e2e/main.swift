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
    let asked = try await admin.gate.pendingClaims().first { $0.id == claim.claimId }
    try check("администратор видит имя и свою пометку", asked?.name == name && asked?.note == "Папа")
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
    let seen = try await admin.gate.members().first { $0.userId == user }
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
    do { _ = try await open.redeem(c2.claimId, key: mama.key); try check("до решения администратора входа нет", false) }
    catch let e as GateError { try check("до решения администратора входа нет", e.code == "state") }
    try await wait("администратор получил push о заявке") { payload("claim") != nil }
    let pending = try await admin.gate.pendingClaims()
    try check("цифры для сверки совпали на двух телефонах",
              pending.first { $0.id == c2.claimId }?.pairingCode == PairingCode.make(claimID: c2.claimId, publicKey: mama.key.publicKey))
    try await admin.gate.decide(c2.claimId, approve: true)
    let status = try await open.claimStatus(c2.claimId, key: mama.key)
    try check("заявка одобрена", status == "approved")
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
    try await admin.gate.decide(c4.claimId, approve: true)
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
        try await Task.sleep(for: .seconds(45))
        print("  при обрыве статус: \(at1.get.last.map { "\($0.status)" } ?? "нет")")
        try FileManager.default.removeItem(atPath: flag)
        try await at.send("Связь вернулась")
        try await wait("после обрыва сообщения ушли сами", seconds: 90) { pt1.get.contains { $0.text == "Без связи" } && pt1.get.contains { $0.text == "Связь вернулась" } }
    }

    print("— Человек ещё входит")
    let ni = try await admin.gate.createInvite(note: "Новый")
    let newKey = DeviceKey()
    let cn = try await open.claim(InviteLink(ni.link)!, code: ni.code, key: newKey, deviceModel: "iPhone", name: nil, birthday: Birthday(day: 2, month: 2), asksName: false)
    try await admin.gate.decide(cn.claimId, approve: true)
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
            let small = try await mama.matrix.preview(of: attachment)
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
}

if ProcessInfo.processInfo.environment["SDK_LOG"] != nil { try? enableSDKLog() }
do { try await run(); print("ВСЁ ПРОШЛО"); exit(0) } catch { print("СБОЙ:", error); exit(1) }
