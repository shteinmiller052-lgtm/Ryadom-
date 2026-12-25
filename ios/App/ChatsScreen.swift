import RyadomCore
import RyadomMatrix
import QuickLook
import SwiftUI

struct ChatsScreen: View {
    @Environment(AppModel.self) private var model
    @Environment(\.isWide) private var isWide
    @State private var search = ""
    @State private var isFullShown = false
    @State private var isWriting = false
    @State private var finder = PeopleFinder()
    @State private var history = HistoryFinder()

    /// С «@» ищут только людей.
    private var words: String { search.hasPrefix("@") ? "" : search }
    /// Где искать сообщения: все чаты, первыми свежие.
    private var allRooms: [[String]] { model.visibleChats.sorted { ($0.date ?? .distantPast) > ($1.date ?? .distantPast) }.map(\.rooms) }

    private var chats: [ChatSummary] {
        let sorted = model.visibleChats.sorted {
            $0.isFavourite != $1.isFavourite ? $0.isFavourite : ($0.date ?? .distantPast) > ($1.date ?? .distantPast)
        }
        return search.isEmpty ? sorted : sorted.filter { chat in
            if let person = chat.peerID.flatMap(model.person) { return person.matches(search) }
            return model.title(of: chat).localizedCaseInsensitiveContains(search.trimmingCharacters(in: .whitespaces))
        }
    }
    /// Контакты, с которыми чата ещё нет.
    private var people: [Member] {
        if search.isEmpty { return [] }
        let peers = Set(model.visibleChats.compactMap(\.peerID))
        return model.contacts.filter { !peers.contains($0.userId) && $0.matches(search) }
            .sorted { $0.displayName.localizedStandardCompare($1.displayName) == .orderedAscending }
    }
    private var handle: String? { PeopleFinder.handle(in: search, known: people + chats.compactMap { $0.peerID.flatMap(model.person) }, model) }
    private var stranger: Member? { finder.person(for: handle) }

    var body: some View {
        @Bindable var model = model
        // На широком экране чат открывается справа, а не поверх списка.
        NavigationStack(path: isWide ? .constant([]) : $model.chatPath) {
            List {
                ForEach(chats) { chat in
                    Button { model.chatPath = [chat.id] } label: { ChatRow(chat: chat) }
                        .buttonStyle(RowButton(isSelected: isWide && chat.rooms.contains(model.chatPath.last ?? "")))
                        .plainRow()
                        .contextMenu { pin(chat) }
                        .swipeActions(edge: .leading) { pin(chat).tint(Color.accent) }
                }
                if !people.isEmpty {
                    header("Контакты")
                    ForEach(people) { person($0).plainRow() }
                }
                if let stranger {
                    header("Найден по короткому имени")
                    HStack(spacing: 0) {
                        person(stranger)
                        if !model.isContact(stranger.userId) {
                            Button { Task { await model.setContact(stranger, true) } } label: {
                                Image(systemName: "person.badge.plus").font(.system(size: 19)).foregroundStyle(Color.link).frame(width: 48, height: 48).contentShape(Rectangle())
                            }
                            .buttonStyle(PressButton())
                            .accessibilityLabel("Добавить в контакты: \(stranger.displayName)")
                        }
                    }
                    .plainRow()
                }
                if !history.hits.isEmpty || history.isLooking || history.hasMore {
                    header("Сообщения")
                    HistoryRows(finder: history, chats: allRooms, showsChat: true)
                }
            }
            .listStyle(.plain)
            .task(id: words) { await history.look(words, chats: allRooms, model) }
            .onChange(of: search.isEmpty) { _, isEmpty in if isEmpty { history.close() } }
            .environment(\.defaultMinListRowHeight, 0)
            .contentMargins(.bottom, 80, for: .scrollContent) // последний чат не прячется под кнопкой
            .clearList()
            .overlay {
                if search.isEmpty { if model.visibleChats.isEmpty { empty } } else if chats.isEmpty, people.isEmpty, stranger == nil, history.hits.isEmpty, !history.isLooking, !history.hasMore {
                    NobodyFound(isLooking: finder.isLooking(for: handle))
                }
            }
            .overlay(alignment: .bottomTrailing) {
                if !model.contacts.isEmpty, search.isEmpty { newChat }
            }
            .navigationTitle("Чаты").toolbarTitleDisplayMode(.inlineLarge)
            .toolbar {
                if MediaStore.shared.isFull {
                    ToolbarItem(placement: .topBarTrailing) { Button("Мало места") { isFullShown = true }.font(.footnote.weight(.semibold)).tint(Color.danger) }
                }
                if model.link == .offline {
                    ToolbarItem(placement: .topBarTrailing) { Label("Нет сети", systemImage: "wifi.slash").labelStyle(.titleAndIcon).font(.footnote).foregroundStyle(Color.dim) }
                }
            }
            .searchField($search)
            .textInputAutocapitalization(.never).autocorrectionDisabled()
            .task(id: handle) { await finder.look(for: handle, model) }
            .refreshable { await model.refresh() }
            .alert("На iPhone мало места", isPresented: $isFullShown) { Button("Понятно") {} } message: {
                Text("Новые фото и файлы не сохраняются, а с сервера они удаляются через неделю. Освободите место, и приложение докачает их само.")
            }
            .navigationDestination(for: String.self) { ChatScreen(roomID: $0) }
            .sheet(isPresented: $isWriting) { NewChatSheet() }
        }
    }

    private func header(_ text: String) -> some View { SectionTitle(text).padding(.horizontal, 10).padding(.top, 16).padding(.bottom, 4).plainRow() }

    private func person(_ member: Member) -> some View {
        Button {
            Task {
                await model.openChat(with: member)
                search = ""
            }
        } label: { PersonLabel(member: member) }
            .buttonStyle(RowButton())
    }

    private func pin(_ chat: ChatSummary) -> some View {
        Button(chat.isFavourite ? "Открепить" : "Закрепить", systemImage: chat.isFavourite ? "pin.slash" : "pin") { Task { await model.setPinned(chat) } }
    }

    private var newChat: some View {
        Button { isWriting = true } label: {
            Image(systemName: "square.and.pencil").font(.system(size: 22)).foregroundStyle(.white)
                .frame(width: 56, height: 56)
                .background(Color.deep, in: RoundedRectangle(cornerRadius: 20, style: .continuous))
                .shadow(color: .deep.opacity(0.35), radius: 9, y: 5)
        }
        .buttonStyle(PressButton())
        .accessibilityLabel("Новый чат")
        .padding(18)
    }

    private var empty: some View {
        ContentUnavailableView {
            Label("Здесь будут чаты", systemImage: "bubble.left").symbolVariant(.none)
        } description: {
            Text(model.contacts.isEmpty ? "Сначала пригласите кого-нибудь на вкладке «Контакты»." : "Выберите, кому написать первым.")
        } actions: {
            Button(model.contacts.isEmpty ? "Открыть контакты" : "Написать") {
                if model.contacts.isEmpty { model.tab = .contacts } else { isWriting = true }
            }
            .buttonStyle(BigButton()).frame(maxWidth: 280)
        }
    }
}

private struct ChatRow: View {
    @Environment(AppModel.self) private var model
    let chat: ChatSummary

    private var preview: Text {
        let mine = "Вы: "
        if chat.preview.isEmpty { return Text("Напишите первым").foregroundStyle(Color.dim) }
        if let sender = chat.previewSender {
            return Text(model.name(of: sender) + ": ").foregroundStyle(Color.ink) + Text(chat.preview).foregroundStyle(Color.dim)
        }
        guard chat.preview.hasPrefix(mine) else { return Text(chat.preview).foregroundStyle(Color.dim) }
        return Text(mine).foregroundStyle(Color.ink) + Text(chat.preview.dropFirst(mine.count)).foregroundStyle(Color.dim)
    }

    var body: some View {
        HStack(spacing: 12) {
            Avatar(name: model.title(of: chat), id: chat.peerID ?? chat.id)
            VStack(alignment: .leading, spacing: 3) {
                HStack(spacing: 6) {
                    Text(model.title(of: chat)).font(.callout.weight(.semibold)).foregroundStyle(Color.ink).lineLimit(1)
                    Spacer(minLength: 6)
                    if let date = chat.date { Text(date.brief).font(.footnote.monospacedDigit()).foregroundStyle(Color.dim) }
                }
                HStack(spacing: 6) {
                    preview.font(.subheadline).lineLimit(1)
                    Spacer(minLength: 6)
                    if chat.unread > 0 {
                        Text("\(chat.unread)").font(.footnote.weight(.semibold).monospacedDigit()).foregroundStyle(.white)
                            .padding(.horizontal, 7).frame(minWidth: 22, minHeight: 22).background(Color.deep, in: Capsule())
                            .accessibilityLabel("Непрочитанных: \(chat.unread)")
                    } else if chat.isFavourite {
                        Image(systemName: "pin").font(.footnote).foregroundStyle(Color.dim).accessibilityLabel("Закреплён")
                    }
                }
            }
        }
        .padding(.vertical, 9)
        .accessibilityElement(children: .combine)
    }
}

extension Date {
    /// Время сегодня, «вчера», а раньше число и месяц.
    var brief: String {
        if Calendar.current.isDateInToday(self) { return formatted(.dateTime.hour().minute().locale(.russian)) }
        if Calendar.current.isDateInYesterday(self) { return "вчера" }
        return formatted(.dateTime.day().month(.abbreviated).locale(.russian))
    }
}

extension Locale { static let russian = Locale(identifier: "ru_RU") }

struct PersonLabel: View {
    let member: Member

    var body: some View {
        HStack(spacing: 12) {
            Avatar(name: member.displayName, id: member.userId, size: 42)
            VStack(alignment: .leading, spacing: 2) {
                Text(member.displayName).font(.callout.weight(.semibold)).foregroundStyle(Color.ink).lineLimit(1)
                if let handle = member.handle { Text(handle).font(.subheadline).foregroundStyle(Color.dim).lineLimit(1) }
            }
            Spacer(minLength: 0)
        }
        .padding(.vertical, 8)
    }
}

struct NewChatSheet: View {
    @Environment(AppModel.self) private var model
    @Environment(\.dismiss) private var dismiss
    @State private var search = ""

    private var people: [Member] {
        model.contacts.filter { $0.matches(search) }
            .sorted { $0.displayName.localizedStandardCompare($1.displayName) == .orderedAscending }
    }

    var body: some View {
        NavigationStack {
            List {
                if search.isEmpty {
                    NavigationLink { NewGroupScreen { dismiss() } } label: { InfoRow(icon: "person.3", title: "Создать группу") }.plainRow()
                }
                ForEach(people) { member in
                    Button {
                        dismiss()
                        Task { await model.openChat(with: member) }
                    } label: {
                        PersonLabel(member: member)
                    }
                    .buttonStyle(RowButton()).plainRow()
                }
            }
            .listStyle(.plain).clearList()
            .navigationTitle("Кому написать").navigationBarTitleDisplayMode(.inline)
            .searchField($search)
            .toolbar { ToolbarItem(placement: .cancellationAction) { Button("Отмена") { dismiss() } } }
        }
    }
}

@MainActor @Observable
final class ChatModel {
    private(set) var messages: [ChatMessage] = []
    private(set) var isReady = false
    /// Загружено самое начало переписки.
    private(set) var isWhole = false
    private(set) var changed: [String] = []
    private(set) var roomChange: RoomChange?
    private(set) var pinned: [ChatMessage] = []
    private(set) var canPin = false
    /// Идёт поиск старого сообщения, которое ещё не загружено.
    private(set) var isSeeking = false
    var error: String?
    private var session: MatrixSession?
    private var timeline: Dialog?
    private var isLoadingOlder = false

    func open(_ rooms: [String], _ model: AppModel) async {
        #if DEBUG
        if Demo.isOn {
            messages = Demo.messages(in: rooms.first ?? "")
            if Demo.screen == "newcomers" { roomChange = .newcomers(["@anna", "@liza"]) }
            if Demo.screen == "intruder" { roomChange = .strangers(["@oleg"]) }
            if Demo.screen == "contact" { pinned = [messages[0], messages[12]]; canPin = true }
            isReady = true
            isWhole = true
            return
        }
        #endif
        do {
            let (matrix, _) = try await model.connect()
            // Сразу после запуска комната может ещё не загрузиться из базы.
            for attempt in 0 ..< 20 {
                do { timeline = try await matrix.chat(rooms); break } catch MatrixError.notReady where attempt < 19 { try await Task.sleep(for: .milliseconds(250)) }
            }
            await timeline?.observe { list in Task { @MainActor [weak self] in self?.messages = list } }
            isReady = true // писать можно сразу, старые сообщения подгрузятся следом
            session = matrix
            loadOlder()
            changed = await timeline?.changedIdentities() ?? []
            await checkPeople()
            await timeline?.markRead()
            try await timeline?.observePinned { list in Task { @MainActor [weak self] in self?.pinned = list } }
            canPin = await timeline?.canPin() ?? false
        } catch is CancellationError {} catch { self.error = error.userText }
    }

    /// Лишний человек в личном чате или новый в группе.
    func checkPeople() async { if let found = try? await timeline?.change() { roomChange = found } else { roomChange = nil } }

    private func fail(_ error: Error) {
        // О составе чата подробно говорит карточка над полем ввода.
        if case let MatrixError.roomChanged(change) = error { roomChange = change } else { self.error = error.userText }
    }

    func acceptNewcomers() {
        guard case let .newcomers(people)? = roomChange else { return }
        timeline?.acceptNewcomers(people)
        roomChange = nil
    }

    func expelStrangers() {
        guard case let .strangers(people)? = roomChange, let timeline else { return }
        Task {
            do { try await timeline.expel(people) } catch { fail(error) }
            await checkPeople()
        }
    }

    /// Кто добавил человека, если это видно в загруженной переписке.
    func host(of user: String) -> String? { messages.last { $0.event == .added(user) }?.sender }

    func act(_ work: @escaping (Dialog) async throws -> Void, onError: @escaping () -> Void = {}) {
        guard let timeline else { return }
        Task {
            do { try await work(timeline) } catch {
                fail(error)
                onError()
            }
        }
    }

    /// Находит сообщение, догружая историю назад, пока оно не встретится.
    /// - Returns: номер строки ленты или `nil`, если сообщения нет.
    func seek(_ eventID: String) async -> String? {
        func row() -> String? { messages.first { $0.eventID == eventID }?.id }
        if let id = row() { return id }
        guard let timeline, !isSeeking else { return nil }
        isSeeking = true
        defer { isSeeking = false }
        do {
            while !Task.isCancelled {
                let isStart = try await timeline.loadOlder()
                isWhole = isStart
                try await Task.sleep(for: .milliseconds(150)) // лента приходит следом за ответом
                if let id = row() { return id }
                if isStart { error = "Этого сообщения здесь больше нет."; return nil }
            }
        } catch is CancellationError {} catch { self.error = error.userText }
        return nil
    }

    /// Голосовое сразу за данным, если следующее сообщение тоже голосовое.
    func voice(after id: String) -> (id: String, item: Attachment)? {
        guard let index = messages.firstIndex(where: { $0.id == id }), index + 1 < messages.count else { return nil }
        let next = messages[index + 1]
        guard next.eventID != nil, let item = next.attachment, item.kind == .voice else { return nil }
        return (next.id, item)
    }

    /// Файлы уходят по порядку, подпись и ответ у первого.
    func send(_ files: [Outgoing], caption: String, replyTo: String?) {
        guard let timeline else { return files.forEach(MediaPrep.discard) }
        Task {
            for (index, file) in files.enumerated() {
                do { try await timeline.send(file, caption: index == 0 ? caption : nil, replyTo: index == 0 ? replyTo : nil) } catch { fail(error) }
                MediaPrep.discard(file) // очередь уже держит свою зашифрованную копию
            }
        }
    }

    func acceptKeys() {
        guard let session else { return }
        Task {
            do {
                for user in changed { try await session.acceptIdentity(of: user) }
                changed = []
            } catch { self.error = error.userText }
        }
    }

    /// Сколько порций истории пришло. В порции может не оказаться ни одной видимой строки, тогда нужна следующая.
    private(set) var portions = 0

    func loadOlder() {
        guard isReady, !isLoadingOlder, let timeline else { return }
        isLoadingOlder = true
        Task {
            let isStart = try? await timeline.loadOlder()
            if isStart != nil { try? await Task.sleep(for: .milliseconds(150)) } // лента приходит следом за ответом
            isLoadingOlder = false
            if let isStart { isWhole = isStart; portions += 1 }
        }
    }
}

/// Написать может любой, кто знает короткое имя. Поэтому видно, что человека нет в контактах, и что с этим сделать.
private struct StrangerBar: View {
    @Environment(AppModel.self) private var model
    let member: Member

    private var isBlocked: Bool { model.blocked.contains(member.userId) }

    var body: some View {
        if model.me?.canInvite == true, isBlocked || !model.isContact(member.userId) {
            HStack(spacing: 6) {
                VStack(alignment: .leading, spacing: 0) {
                    Text(isBlocked ? "Вы заблокировали" : "Нет в контактах").font(.footnote.weight(.semibold)).foregroundStyle(Color.ink)
                    if let handle = member.handle { Text(handle).font(.footnote).foregroundStyle(Color.dim).lineLimit(1) }
                }
                Spacer(minLength: 0)
                if !isBlocked {
                    Button("Добавить") { Task { await model.setContact(member, true) } }.foregroundStyle(Color.link).frame(minHeight: 44).padding(.horizontal, 6)
                }
                BlockButton(member: member) { Text(isBlocked ? "Разблокировать" : "Заблокировать").frame(minHeight: 44) }.foregroundStyle(isBlocked ? Color.link : .danger)
            }
            .font(.footnote.weight(.semibold))
            .padding(.leading, 14).padding(.trailing, 12)
            .background(Color.panel, in: RoundedRectangle(cornerRadius: 16, style: .continuous))
            .padding(.horizontal, 10).padding(.top, 6)
            .frame(maxWidth: 836)
        }
    }
}

/// В чате появился кто-то новый. До решения человека ничего не отправляется.
private struct RoomChangeCard: View {
    @Environment(AppModel.self) private var model
    let change: RoomChange
    let chat: ChatModel

    private func names(_ people: [String]) -> String { people.map(model.name(of:)).formatted(.list(type: .and).locale(.russian)) }

    var body: some View {
        VStack(alignment: .leading, spacing: 10) {
            switch change {
            case let .newcomers(people):
                Label("Новые в группе: \(names(people))", systemImage: "person.badge.plus").font(.headline)
                let hosts = Set(people.compactMap(chat.host(of:))).sorted()
                Text((hosts.isEmpty ? "" : "Кто добавил: \(names(hosts)). ") + "Они увидят следующие сообщения, прежние им не видны.").font(.subheadline)
                Button("Понятно", action: chat.acceptNewcomers).font(.headline).frame(minHeight: 44)
            case let .strangers(people):
                Label("В чате посторонний: \(names(people))", systemImage: "exclamationmark.shield").font(.headline)
                Text("Это личный чат на двоих. Отправка и звонки остановлены, пока здесь есть кто-то ещё.").font(.subheadline)
                Button("Убрать из чата", role: .destructive, action: chat.expelStrangers).font(.headline).frame(minHeight: 44)
            case .renamed:
                Label("Личный чат стал группой", systemImage: "exclamationmark.shield").font(.headline)
                Text("Так бывает только при вмешательстве. Отправка и звонки остановлены. Расскажите администратору.").font(.subheadline)
            }
        }
        .fixedSize(horizontal: false, vertical: true) // имена видны все, без многоточия
        .padding(16).frame(maxWidth: .infinity, alignment: .leading)
        .background(Color.panel, in: RoundedRectangle(cornerRadius: 20, style: .continuous))
    }
}

struct ChatScreen: View {
    @Environment(AppModel.self) private var model
    @Environment(\.accessibilityReduceMotion) private var still
    @State private var chat = ChatModel()
    @State private var draft = ""
    @State private var replyTo: ChatMessage?
    @State private var editing: ChatMessage?
    @State private var toDelete: ChatMessage?
    @State private var showsProfile = false
    @State private var attach = AttachDraft()
    @State private var preview: URL?
    @State private var sent = 0
    @State private var shift: CGFloat = 0
    @State private var showsPanel = false
    @State private var reacting: ChatMessage?
    @State private var person: Member?
    @State private var showsContacts = false
    @State private var flashed: String?
    @State private var isAtEnd = true
    @State private var isNearTop = false
    /// Верхняя из показанных строк. Пусто: показаны последние.
    @State private var first: String?
    @State private var jump: Task<Void, Never>?
    @FocusState private var isTyping: Bool
    /// Группа, из которой нас удалили, исчезает из списка, и чат закрывается.
    @State private var wasInGroup = false
    let roomID: String

    private var summary: ChatSummary? { model.chats.first { $0.rooms.contains(roomID) } }
    private var peer: Member? { summary?.peerID.flatMap(model.person) }
    private var isGroup: Bool { summary?.isGroup == true }
    private var recorder: VoiceRecorder { .of(roomID) }
    private var title: String { summary.map(model.title(of:)) ?? "Чат" }
    private var canSend: Bool { chat.isReady && !draft.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty }

    var body: some View {
        ScrollViewReader { proxy in
            thread(proxy)
                .environment(\.openPerson) { open($0) }
        }
    }

    private func thread(_ proxy: ScrollViewProxy) -> some View {
        let lines = lines, start = start(of: lines)
        return ScrollView {
            // LazyVStack здесь нельзя: он угадывает высоту строк, и вместе с привязкой к низу при смене высоты клавиатуры
            // угадывание иногда не сходится, экран замирает навсегда. Здесь все высоты настоящие.
            VStack(spacing: 0) {
                ForEach(Array(lines.enumerated().dropFirst(start)), id: \.element.id) { index, line in
                    MessageRow { row(index, lines) { seek($0, proxy) } }
                        .background(Color.accent.opacity(flashed == line.id ? 0.18 : 0).padding(.horizontal, -12))
                }
                Color.clear.frame(height: 1).id(Self.end)
            }
            .padding(.horizontal, 12).padding(.bottom, 8)
            .frame(maxWidth: 824)
            .frame(maxWidth: .infinity)
            .animation(still ? nil : .snappy(duration: 0.22), value: lines.count)
            // Считаем по положению прокрутки. Появление последней строки не годится: ленивый список создаёт и убирает её с запасом,
            // и у границы этого запаса кнопка «Вниз» могла без конца появляться и пропадать.
            .onGeometryChange(for: Bool.self) { place in
                place.size.height - (place.bounds(of: .scrollView(axis: .vertical))?.maxY ?? place.size.height) < 160
            } action: { now in
                isAtEnd = now
                // Пока читают старое, верхняя строка не уходит из-за новых сообщений внизу.
                if !now, first == nil { first = lines.dropFirst(start).first?.id }
            }
            .onGeometryChange(for: Bool.self) { place in
                (place.bounds(of: .scrollView(axis: .vertical))?.minY ?? .infinity) < 1200
            } action: { isNearTop = $0 }
            .background(PlaceKeeper(top: lines.dropFirst(start).first?.id))
        }
        .defaultScrollAnchor(.bottom)
        .scrollDismissesKeyboard(.immediately)
        .task(id: Reach(isNearTop: isNearTop, start: start, count: lines.count, portions: chat.portions, isReady: chat.isReady)) {
            guard isNearTop else { return }
            if start > 0 { first = lines[max(0, start - Self.portion)].id } else if !chat.isWhole { chat.loadOlder() }
        }
        .background(ChatWall())
        .overlay(alignment: .bottomTrailing) { if !isAtEnd { downButton(proxy) } }
        .overlay(alignment: .top) { if chat.isSeeking { seeking } }
        .safeAreaInset(edge: .bottom, spacing: 0) { bottom }
        .safeAreaInset(edge: .top) {
            VStack(spacing: 0) {
                if let peer { StrangerBar(member: peer) }
                if !chat.pinned.isEmpty {
                    PinnedBar(pinned: chat.pinned, canPin: chat.canPin, open: { if let id = $0.eventID { seek(id, proxy) } }, unpin: { pin($0, false) })
                }
            }
        }
        .navigationTitle(title)
        .navigationBarTitleDisplayMode(.inline)
        .toolbar {
            ToolbarItem(placement: .principal) { header }
            if let peer, model.canCall(peer.userId) {
                ToolbarItemGroup(placement: .topBarTrailing) {
                    Button { model.calls.start(to: peer, video: true) } label: { Label("Видеозвонок", systemImage: "video").symbolVariant(.none) }
                    Button { model.calls.start(to: peer) } label: { Label("Позвонить", systemImage: "phone").symbolVariant(.none) }
                }
            }
        }
        .toolbar(.hidden, for: .tabBar)
        .task(id: summary?.rooms ?? [roomID]) { await chat.open(summary?.rooms ?? [roomID], model) }
        .onChange(of: chat.messages.last?.id) {
            chat.act { await $0.markRead() }
            if chat.messages.last?.event != nil { Task { await chat.checkPeople() } }
        }
        .task(id: peer?.userId) { if let id = peer?.userId { await model.presence.watch(id) } }
        .modifier(VoiceGuard(chat: chat, recorder: recorder))
        .onChange(of: isGroup, initial: true) { _, now in watchGroup(now) }
        .sensoryFeedback(.impact(weight: .light), trigger: sent)
        .quickLookPreview($preview)
        .sheet(isPresented: $attach.isShown, onDismiss: attach.cancel) { attachSheet }
        .sheet(isPresented: $showsProfile) { profileSheet }
        .sheet(item: $person) { PersonSheet(member: $0) }
        .sheet(isPresented: $showsContacts) { ContactPicker { send($0) } }
        .onDisappear { jump?.cancel() }
        .onChange(of: chat.isReady ? model.jump : nil, initial: true) { _, target in
            guard let target, target.rooms.contains(roomID) else { return }
            model.jump = nil
            showsProfile = false
            person = nil
            seek(target.eventID, proxy)
        }
        .sheet(item: $reacting) { message in ReactionSheet { emoji in if let id = message.eventID { chat.act { try await $0.react(id, emoji: emoji) } } } }
        .confirmationDialog("Удалить сообщение у всех?", isPresented: Binding(get: { toDelete != nil }, set: { if !$0 { toDelete = nil } }), titleVisibility: .visible) {
            Button("Удалить у всех", role: .destructive) {
                if let message = toDelete, let id = message.eventID { chat.act { try await $0.delete(id); await model.deleteMedia(of: message) } }
            }
        }
        .alert("Рядом", isPresented: Binding(get: { chat.error != nil }, set: { if !$0 { chat.error = nil } })) { Button("Понятно") {} } message: { Text(chat.error ?? "") }
    }

    private static let end = "end"
    /// Столько строк показываем сразу и столько добавляем, когда долистали почти до верха.
    private static let portion = 40

    private struct Reach: Equatable {
        let isNearTop: Bool, start: Int, count: Int, portions: Int, isReady: Bool
    }

    private func start(of lines: [ChatLine]) -> Int {
        first.flatMap { first in lines.firstIndex { $0.id == first } } ?? max(0, lines.count - Self.portion)
    }

    private func open(_ link: PersonLink) {
        Task {
            switch await model.person(at: link) {
            case let .success(found): person = found
            case let .failure(reason): chat.error = reason.text
            }
        }
    }

    /// Прокручивает к сообщению и на секунду подсвечивает его.
    private func seek(_ eventID: String, _ proxy: ScrollViewProxy) {
        jump?.cancel()
        jump = Task {
            guard let id = await chat.seek(eventID) else { return }
            let lines = lines
            if let place = lines.firstIndex(where: { $0.id == id }), place < start(of: lines) + Self.portion / 2 {
                first = lines[max(0, place - Self.portion / 2)].id
                try? await Task.sleep(for: .milliseconds(100)) // строки сначала должны появиться
            }
            proxy.scrollTo(id, anchor: .center)
            withAnimation(still ? nil : .easeIn(duration: 0.15)) { flashed = id }
            try? await Task.sleep(for: .seconds(1))
            withAnimation(still ? nil : .easeOut(duration: 0.4)) { flashed = nil }
        }
    }

    private func pin(_ message: ChatMessage, _ isOn: Bool) {
        guard let id = message.eventID else { return }
        if isOn, chat.pinned.count >= 50 { chat.error = "Закрепить можно не больше 50 сообщений."; return }
        chat.act { try await $0.pin(id, isOn) }
    }

    private func send(_ card: ContactCard) {
        let reply = replyTo?.eventID
        chat.act { try await $0.send(card, replyTo: reply) }
        replyTo = nil
        sent += 1
    }

    private var seeking: some View {
        HStack(spacing: 10) {
            ProgressView()
            Text("Ищем сообщение…").font(.footnote.weight(.medium)).foregroundStyle(Color.ink)
            Button("Отмена") { jump?.cancel() }.font(.footnote.weight(.semibold)).foregroundStyle(Color.link).frame(minHeight: 44)
        }
        .padding(.horizontal, 16).glass(Capsule()).padding(.top, 8)
    }

    private func downButton(_ proxy: ScrollViewProxy) -> some View {
        Button {
            jump?.cancel()
            proxy.scrollTo(Self.end, anchor: .bottom)
            first = nil
        } label: {
            Image(systemName: "chevron.down").font(.system(size: 18, weight: .semibold)).foregroundStyle(Color.link).frame(width: 44, height: 44).contentShape(Circle())
        }
        .buttonStyle(PressButton())
        .glass(Circle())
        .padding(12)
        .accessibilityLabel("Вниз")
    }

    /// Сообщения и звонки этому человеку по порядку времени. Звонки хранит только сам телефон, в чат и на сервер они не уходят.
    private var lines: [ChatLine] {
        var lines = chat.messages.map(ChatLine.message)
        guard !isGroup, let peer = summary?.peerID else { return lines }
        let calls = model.calls.history.filter { $0.peer == peer }
        for (shift, place) in CallHistoryItem.places(of: calls, among: chat.messages.map(\.date), isWhole: chat.isWhole).enumerated() {
            lines.insert(.call(place.call), at: place.before + shift)
        }
        return lines
    }

    @ViewBuilder private func row(_ index: Int, _ lines: [ChatLine], seek: @escaping (String) -> Void) -> some View {
        let isFirst = startsGroup(index, lines), isLast = index == lines.count - 1 || startsGroup(index + 1, lines)
        if startsDay(index, lines) { DayMark(date: lines[index].date) }
        switch lines[index] {
        case let .call(call): CallBubble(call: call) { model.callBack(call) }.padding(.top, isFirst ? 10 : 3)
        case let .message(message): row(message, isFirst: isFirst, isLast: isLast, seek: seek)
        }
    }

    @ViewBuilder private func row(_ message: ChatMessage, isFirst: Bool, isLast: Bool, seek: @escaping (String) -> Void) -> some View {
        if let event = message.event { EventMark(text: model.text(event, by: message.sender)) } else {
            bubble(message, isFirst: isFirst, isLast: isLast, seek: seek)
                .padding(.leading, isGroup && !message.isOwn ? 38 : 0)
                .overlay(alignment: .bottomLeading) {
                    if isGroup, !message.isOwn, isLast { Avatar(name: model.name(of: message.sender), id: message.sender, size: 32) }
                }
                .padding(.top, isFirst ? 10 : 3)
        }
    }

    private func bubble(_ message: ChatMessage, isFirst: Bool, isLast: Bool, seek: @escaping (String) -> Void) -> some View {
        Bubble(message: message, showsSender: isGroup && isFirst, isLast: isLast, menu: { menu(message) }, open: { open($0) }, seek: seek,
               resend: { chat.act { try await $0.resend(message.id) } }, discard: { chat.act { try await $0.discard(message.id) } }) { emoji in
            if let id = message.eventID { chat.act { try await $0.react(id, emoji: emoji) } }
        }
    }

    private var attachSheet: some View {
        AttachSheet(draft: attach) { files, caption in
            chat.send(files, caption: caption, replyTo: replyTo?.eventID)
            replyTo = nil
            sent += 1
        }
    }

    @ViewBuilder private var profileSheet: some View {
        if let peer {
            ChatActionsSheet(member: peer, rooms: summary?.rooms ?? [roomID]) { showsProfile = false }
        } else {
            NavigationStack {
                GroupScreen(roomID: roomID)
                    .toolbar { ToolbarItem(placement: .cancellationAction) { Button("Закрыть") { showsProfile = false } } }
            }
        }
    }

    private func watchGroup(_ isShown: Bool) {
        if isShown { wasInGroup = true } else if wasInGroup {
            Task { // список может на миг опустеть при обновлении
                try? await Task.sleep(for: .seconds(2))
                guard summary == nil, model.chatPath.last == roomID else { return }
                showsProfile = false
                model.chatPath = []
            }
        }
    }

    private func open(_ item: Attachment) {
        Task { do { if let file = try await MediaStore.shared.file(item) { preview = file } } catch { chat.error = error.userText } }
    }

    private func startsDay(_ index: Int, _ lines: [ChatLine]) -> Bool {
        index == 0 || !Calendar.current.isDate(lines[index].date, inSameDayAs: lines[index - 1].date)
    }

    /// Сообщения одного человека подряд стоят плотнее.
    private func startsGroup(_ index: Int, _ lines: [ChatLine]) -> Bool { startsDay(index, lines) || lines[index].side != lines[index - 1].side }

    private var header: some View {
        Button { showsProfile = peer != nil || isGroup } label: {
            HStack(spacing: 10) {
                Avatar(name: title, id: summary?.peerID ?? roomID, size: 36)
                    .overlay(alignment: .bottomTrailing) { if let peer { OnlineDot(user: peer.userId) } }
                VStack(alignment: .leading, spacing: 0) {
                    Text(title).font(.callout.weight(.semibold)).foregroundStyle(Color.ink).lineLimit(1)
                    if model.link != .online {
                        Text(model.link == .offline ? "нет сети" : "соединяем…").font(.caption).foregroundStyle(Color.dim)
                    } else if let size = summary?.groupSize { Text(size.people).font(.caption).foregroundStyle(Color.dim) }
                    else if let peer { SeenLabel(user: peer.userId).font(.caption) }
                }
                Spacer(minLength: 0)
            }
            .frame(maxWidth: .infinity, minHeight: 44, alignment: .leading)
            .contentShape(Rectangle())
        }
        .buttonStyle(.plain)
        .accessibilityHint(isGroup ? "Открыть сведения о группе" : peer == nil ? "" : "Открыть действия чата")
    }

    @ViewBuilder
    private func menu(_ message: ChatMessage) -> some View {
        if let id = message.eventID, message.isContent {
            let quick = StickerBox.shared.catalog?.quickReactions ?? ["❤️", "👍", "😂", "😮"]
            ForEach(Array(stride(from: 0, to: quick.count, by: 4)), id: \.self) { start in
                ControlGroup {
                    ForEach(quick[start ..< min(start + 4, quick.count)], id: \.self) { emoji in Button(emoji) { chat.act { try await $0.react(id, emoji: emoji) } } }
                }
            }
            Button("Другая реакция", systemImage: "face.smiling") { reacting = message }
            Button("Ответить", systemImage: "arrowshape.turn.up.left") { replyTo = message; editing = nil }
            if message.gif == nil, message.attachment == nil || message.attachment?.caption != nil {
                Button("Скопировать", systemImage: "doc.on.doc") { UIPasteboard.general.string = message.contact.map { "@" + $0.username } ?? message.text }
            }
            if chat.canPin {
                let isPinned = chat.pinned.contains { $0.eventID == id }
                Button(isPinned ? "Открепить" : "Закрепить", systemImage: isPinned ? "pin.slash" : "pin") { pin(message, !isPinned) }
            }
            if message.isOwn {
                if message.attachment == nil, message.contact == nil, message.gif == nil { Button("Изменить", systemImage: "pencil") { editing = message; replyTo = nil; draft = message.text } }
                Button("Удалить у всех", systemImage: "trash", role: .destructive) { toDelete = message }
            }
        } else if message.eventID == nil, message.attachment != nil {
            Button("Отменить отправку", systemImage: "xmark.circle", role: .destructive) { chat.act { try await $0.discard(message.id) } }
        }
    }

    /// Поле ввода, а под ним панель стикеров вместо клавиатуры.
    private var bottom: some View {
        VStack(spacing: 0) {
            composer
                // Клавиатуру убирает и движение вниз по самому полю. Длинный черновик так листают, поэтому его не трогаем.
                .simultaneousGesture(DragGesture(minimumDistance: 14).onEnded { drag in
                    guard isTyping || showsPanel, recorder.state == .idle, draft.count < 160, drag.translation.height > 24, drag.translation.height > abs(drag.translation.width) else { return }
                    isTyping = false
                    withAnimation(still ? nil : .snappy(duration: 0.25)) { showsPanel = false }
                })
            if showsPanel {
                StickerPanel(type: { draft += $0; StickerBox.shared.used($0) }, erase: { if !draft.isEmpty { draft.removeLast() } }, send: send, sendGif: send)
                    .frame(height: 300)
                    .frame(maxWidth: .infinity)
                    .background(Color.canvas.ignoresSafeArea(edges: .bottom))
                    .transition(still ? .opacity : .move(edge: .bottom).combined(with: .opacity))
            }
        }
        .onChange(of: isTyping) { _, now in if now { showsPanel = false } }
        .onAppear { if Self.opensPanel { showsPanel = true } }
    }

    private static var opensPanel: Bool {
        #if DEBUG
        Demo.isOn && Demo.screen.hasPrefix("panel")
        #else
        false
        #endif
    }

    private func send(_ gif: GifLink) {
        let reply = replyTo?.eventID
        chat.act { try await $0.send(gif.body, replyTo: reply) }
        replyTo = nil
        sent += 1
    }

    private func send(_ sticker: StickerID) {
        let reply = replyTo?.eventID
        replyTo = nil
        sent += 1
        Task {
            do { chat.send([try await StickerBox.shared.outgoing(sticker)], caption: "", replyTo: reply) } catch { chat.error = error.userText; return }
            StickerBox.shared.used(sticker)
        }
    }

    private var panelButton: some View {
        Button {
            isTyping = showsPanel
            withAnimation(still ? nil : .snappy(duration: 0.25)) { showsPanel.toggle() }
        } label: {
            Image(systemName: showsPanel ? "keyboard" : "face.smiling").font(.system(size: 20)).foregroundStyle(Color.dim).frame(width: 40, height: 44).contentShape(Rectangle())
        }
        .buttonStyle(PressButton())
        .accessibilityLabel(showsPanel ? "Клавиатура" : "Стикеры и эмодзи")
    }

    private var composer: some View {
        VStack(spacing: 8) {
            if let user = chat.changed.first {
                VStack(alignment: .leading, spacing: 10) {
                    Label("Ключ безопасности изменился: \(model.name(of: user))", systemImage: "exclamationmark.shield").font(.headline)
                    Text("Отправка остановлена. Позвоните этому человеку обычным звонком и спросите, менял ли он телефон.").font(.subheadline)
                    Button("Да, это точно он") { chat.acceptKeys() }.font(.headline).frame(minHeight: 44)
                }
                .padding(16).frame(maxWidth: .infinity, alignment: .leading)
                .background(Color.panel, in: RoundedRectangle(cornerRadius: 20, style: .continuous))
            }
            if let change = chat.roomChange { RoomChangeCard(change: change, chat: chat) }
            VStack(spacing: 0) {
                if let context = editing ?? replyTo {
                    HStack(spacing: 10) {
                        Image(systemName: editing != nil ? "pencil" : "arrowshape.turn.up.left").foregroundStyle(Color.link)
                        VStack(alignment: .leading, spacing: 0) {
                            Text(editing != nil ? "Изменить сообщение" : model.name(of: context.sender)).font(.footnote.weight(.semibold)).foregroundStyle(Color.link)
                            Text(context.text).lineLimit(1).font(.footnote).foregroundStyle(Color.dim)
                        }
                        Spacer(minLength: 0)
                        Button { if editing != nil { draft = "" }; editing = nil; replyTo = nil } label: {
                            Image(systemName: "xmark").font(.footnote.weight(.semibold)).foregroundStyle(Color.dim).frame(width: 44, height: 40)
                        }
                        .accessibilityLabel("Отменить")
                    }
                    .padding(.leading, 14).padding(.top, 4)
                }
                HStack(alignment: .bottom, spacing: 0) {
                    entry
                    if showsMic { mic } else { sendButton }
                }
            }
            // Одна строка даёт ровную капсулу высотой 44, как у поиска. С цитатой и длинным текстом поле растёт вверх.
            .glass(RoundedRectangle(cornerRadius: 22, style: .continuous))
            .animation(still ? nil : .snappy(duration: 0.2), value: (editing ?? replyTo)?.id)
        }
        .padding(.horizontal, 12).padding(.bottom, 8)
        .frame(maxWidth: 836)
    }

    private var entry: some View {
        HStack(alignment: .bottom, spacing: 0) {
            if editing == nil { AttachButton(draft: attach) { showsContacts = true }.disabled(!chat.isReady) }
            TextField("Сообщение", text: $draft, axis: .vertical)
                .lineLimit(1 ... 6).font(.callout).foregroundStyle(Color.ink).focused($isTyping)
                .padding(.leading, editing == nil ? 2 : 16).padding(.trailing, 6).padding(.vertical, 11)
                .frame(minHeight: 44)
            panelButton
        }
        // Поле остаётся на месте, чтобы клавиатура не прыгала.
        .opacity(recorder.state == .idle ? 1 : 0).allowsHitTesting(recorder.state == .idle).accessibilityHidden(recorder.state != .idle)
        .overlay { RecordingBar(recorder: recorder, shift: shift) }
    }

    private var mic: some View {
        MicButton(recorder: recorder, shift: $shift, send: sendVoice).disabled(!chat.isReady).opacity(chat.isReady ? 1 : 0.45)
    }

    private var sendButton: some View {
        Button { if recorder.state == .idle { send() } else { sendVoice() } } label: {
            Image(systemName: editing == nil ? "arrow.up" : "checkmark").font(.system(size: 17, weight: .semibold)).foregroundStyle(.white)
                .frame(width: 36, height: 36).background(Color.deep, in: Circle())
                .frame(width: 44, height: 44).contentShape(Rectangle())
        }
        .buttonStyle(PressButton())
        .accessibilityLabel("Отправить")
        .disabled(recorder.state == .idle ? !canSend : !chat.isReady)
    }

    /// Пустое поле предлагает микрофон. Пока палец держит кнопку, менять её нельзя: касание бы оборвалось.
    private var showsMic: Bool { recorder.state == .holding || recorder.state == .idle && editing == nil && draft.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty }

    private func sendVoice() {
        guard let voice = recorder.take() else { return }
        chat.send([voice], caption: "", replyTo: replyTo?.eventID)
        replyTo = nil
        sent += 1
    }

    private func send() {
        let text = draft.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !text.isEmpty else { return }
        if let id = editing?.eventID { chat.act { try await $0.edit(id, text: text) } } else {
            let reply = replyTo?.eventID
            // Неотправленный текст возвращается в поле, если там ещё не начали новый.
            chat.act({ try await $0.send(text, replyTo: reply) }, onError: { if draft.isEmpty { draft = text } })
        }
        draft = ""
        editing = nil
        replyTo = nil
        sent += 1
    }
}

/// Звонок и уход из чата останавливают запись и прослушивание. Записанное остаётся неотправленным.
private struct VoiceGuard: ViewModifier {
    @Environment(AppModel.self) private var model
    let chat: ChatModel
    let recorder: VoiceRecorder

    func body(content: Content) -> some View {
        content
            .onChange(of: model.calls.current?.id) { _, call in if call != nil { halt() } }
            .onAppear { VoicePlayer.shared.next = { [chat] in chat.voice(after: $0) } }
            .onDisappear(perform: halt)
    }

    private func halt() {
        recorder.stop()
        VoicePlayer.shared.stop()
    }
}

private struct DayMark: View {
    let date: Date
    private var text: String {
        if Calendar.current.isDateInToday(date) { return "Сегодня" }
        if Calendar.current.isDateInYesterday(date) { return "Вчера" }
        let isThisYear = Calendar.current.isDate(date, equalTo: .now, toGranularity: .year)
        let style = Date.FormatStyle.dateTime.day().month(.wide).locale(.russian)
        return date.formatted(isThisYear ? style : style.year())
    }
    var body: some View {
        Text(text).font(.footnote.weight(.medium)).foregroundStyle(Color.ink)
            .padding(.horizontal, 12).padding(.vertical, 4)
            .background(Color.panel.opacity(0.85), in: RoundedRectangle(cornerRadius: 12, style: .continuous))
            .padding(.top, 14).padding(.bottom, 2)
    }
}

/// Служебная строка группы.
/// Строка переписки: сообщение или звонок.
/// Когда сверху добавляются старые сообщения, то, что сейчас читают, остаётся на месте. ScrollView сам держит только низ.
private struct PlaceKeeper: UIViewRepresentable {
    let top: String?

    func makeUIView(context: Context) -> Probe { Probe() }

    func updateUIView(_ view: Probe, context: Context) {
        if view.top != top, view.top != nil { view.isWaiting = true }
        view.top = top
    }

    final class Probe: UIView {
        var top: String?
        var isWaiting = false
        private var watch: NSKeyValueObservation?

        override func didMoveToWindow() {
            super.didMoveToWindow()
            var parent = superview
            while let view = parent, !(view is UIScrollView) { parent = view.superview }
            guard window != nil, let scroll = parent as? UIScrollView else { watch = nil; return }
            watch = scroll.observe(\.contentSize, options: [.old, .new]) { [weak self] scroll, change in
                MainActor.assumeIsolated {
                    guard let self, self.isWaiting, let old = change.oldValue, let new = change.newValue, old.height != new.height else { return }
                    self.isWaiting = false
                    // Через bounds, а не contentOffset: так не обрывается прокрутка по инерции.
                    scroll.bounds.origin.y += new.height - old.height
                }
            }
        }
    }
}

/// Строка вдали от экрана заменяется пустым местом той же высоты: не занимает память и не крутит анимации.
private struct MessageRow<Content: View>: View {
    @ViewBuilder let content: () -> Content
    @State private var isNear = true
    @State private var size: CGSize?

    var body: some View {
        Group {
            if isNear || size == nil {
                VStack(spacing: 0, content: content).frame(maxWidth: .infinity)
                    .onGeometryChange(for: CGSize.self, of: \.size) { size = $0 }
            } else {
                Color.clear.frame(height: size?.height)
            }
        }
        .onGeometryChange(for: Row.self) { place in
            guard let seen = place.bounds(of: .scrollView(axis: .vertical)) else { return Row(isNear: true, width: place.size.width) }
            return Row(isNear: seen.maxY > -900 && seen.minY < place.size.height + 900, width: place.size.width)
        } action: { row in
            // Телефон повернули: прежняя высота больше не верна.
            if let size, abs(size.width - row.width) > 0.5 { self.size = nil }
            isNear = row.isNear
        }
    }

    private struct Row: Equatable { let isNear: Bool, width: CGFloat }
}

private enum ChatLine: Identifiable {
    case message(ChatMessage), call(CallHistoryItem)

    var id: String { switch self { case let .message(message): message.id; case let .call(call): "call " + call.id } }
    var date: Date { switch self { case let .message(message): message.date; case let .call(call): call.startedAt } }
    /// Соседние строки с одинаковым значением стоят плотнее.
    var side: String { switch self { case let .message(message): (message.event == nil ? "" : "event ") + message.sender; case let .call(call): "call " + call.direction.rawValue } }
}

private struct CallBubble: View {
    let call: CallHistoryItem
    let callBack: () -> Void

    private var isOwn: Bool { call.direction == .outgoing }
    private var details: String {
        let time = call.startedAt.formatted(.dateTime.hour().minute().locale(.russian))
        guard let duration = call.duration else { return time }
        return time + ", " + Duration.seconds(duration.rounded()).formatted(.time(pattern: .minuteSecond))
    }

    var body: some View {
        Button(action: callBack) {
            HStack(spacing: 12) {
                VStack(alignment: .leading, spacing: 2) {
                    Text(call.title).font(.callout.weight(.medium)).foregroundStyle(call.isMissed ? Color.danger : .ink)
                    HStack(spacing: 4) {
                        Image(systemName: isOwn ? "arrow.up.right" : "arrow.down.left").font(.caption2.weight(.semibold))
                        Text(details).font(.footnote.monospacedDigit())
                    }
                    .foregroundStyle(Color.dim)
                }
                Image(systemName: call.isVideo == true ? "video" : "phone").font(.system(size: 19)).foregroundStyle(Color.link)
            }
            .padding(.horizontal, 14).padding(.vertical, 8)
            .background(isOwn ? Color.bubbleOwn : .bubbleOther, in: RoundedRectangle(cornerRadius: 18, style: .continuous))
            .shadow(color: .black.opacity(0.06), radius: 0.8, y: 1)
        }
        .buttonStyle(PressButton())
        .accessibilityElement(children: .combine)
        .accessibilityHint("Перезвонить")
        .frame(maxWidth: .infinity, alignment: isOwn ? .trailing : .leading)
        .padding(isOwn ? .leading : .trailing, 36)
    }
}

private struct EventMark: View {
    let text: String
    var body: some View {
        Text(text).font(.footnote).foregroundStyle(Color.dim).multilineTextAlignment(.center)
            .padding(.horizontal, 12).padding(.vertical, 3)
            .background(Color.panel.opacity(0.7), in: RoundedRectangle(cornerRadius: 11, style: .continuous))
            .padding(.top, 5).padding(.horizontal, 24)
    }
}

struct Bubble<Menu: View>: View {
    @Environment(AppModel.self) private var model
    @Environment(\.accessibilityReduceMotion) private var still
    @Environment(\.openPerson) private var openPerson
    @AppStorage(LookKey.textSize) private var textSize = 16.0
    @ScaledMetric(relativeTo: .callout) private var systemScale = 1.0
    let message: ChatMessage
    let showsSender: Bool
    let isLast: Bool
    @ViewBuilder let menu: Menu
    let open: (Attachment) -> Void
    let seek: (String) -> Void
    let resend: () -> Void
    let discard: () -> Void
    let react: (String) -> Void

    private var time: String { message.date.formatted(.dateTime.hour().minute().locale(.russian)) }
    private var shape: UnevenRoundedRectangle {
        UnevenRoundedRectangle(topLeadingRadius: 18, bottomLeadingRadius: isLast && !message.isOwn ? 6 : 18,
                               bottomTrailingRadius: isLast && message.isOwn ? 6 : 18, topTrailingRadius: 18, style: .continuous)
    }

    private var sticker: (id: StickerID, item: Attachment)? { message.attachment.flatMap { item in item.sticker.map { ($0, item) } } }
    private var bigEmoji: [String]? { message.isContent && message.attachment == nil && message.event == nil ? BigEmoji.parse(message.text) : nil }

    private var isBare: Bool { sticker != nil || bigEmoji != nil || message.gif != nil }

    var body: some View {
        VStack(alignment: message.isOwn ? .trailing : .leading, spacing: 4) {
            if isBare { bare } else { filled }
            if case let .failed(reason) = message.status {
                Text(reason).font(.footnote).foregroundStyle(Color.danger).multilineTextAlignment(.trailing)
                HStack(spacing: 20) {
                    Button("Повторить", action: resend)
                    Button("Убрать", action: discard)
                }
                .font(.footnote.weight(.semibold)).foregroundStyle(Color.link).frame(minHeight: 32)
            }
        }
        .frame(maxWidth: 520, alignment: message.isOwn ? .trailing : .leading)
        .padding(message.isOwn ? .leading : .trailing, 36)
        .frame(maxWidth: .infinity, alignment: message.isOwn ? .trailing : .leading)
        .transition(still ? .opacity : .opacity.combined(with: .offset(y: 14)))
    }

    /// Стикеры, гифки и крупные эмодзи стоят прямо на фоне чата, без пузыря.
    private var bare: some View {
        VStack(alignment: message.isOwn ? .trailing : .leading, spacing: 3) {
            if showsSender && !message.isOwn || message.quote != nil {
                VStack(alignment: .leading, spacing: 4) { heading }.padding(7).background(Color.panel, in: RoundedRectangle(cornerRadius: 14, style: .continuous))
            }
            if let gif = message.gif { GifMessage(link: gif) } else if let sticker { StickerMessage(id: sticker.id, item: sticker.item) } else if let bigEmoji { BigEmojiMessage(emoji: bigEmoji) }
            meta.padding(.horizontal, 8).padding(.vertical, 3).background(Color.panel.opacity(0.85), in: Capsule())
            if !message.reactions.isEmpty { reactions }
        }
        .contentShape(.contextMenuPreview, RoundedRectangle(cornerRadius: 18, style: .continuous))
        .contextMenu { menu }
    }

    /// Имя отправителя и цитата.
    @ViewBuilder private var heading: some View {
        if showsSender, !message.isOwn { Text(model.name(of: message.sender)).font(.footnote.weight(.semibold)).foregroundStyle(Avatar.color(message.sender)) }
        if let quote = message.quote {
            VStack(alignment: .leading, spacing: 0) {
                if !quote.sender.isEmpty { Text(model.name(of: quote.sender)).font(.footnote.weight(.semibold)).foregroundStyle(Color.link) }
                Text(quote.text).font(.footnote).foregroundStyle(Color.ink).lineLimit(1)
            }
            .padding(.horizontal, 10).padding(.vertical, 5)
            .background(Color.highlight, in: RoundedRectangle(cornerRadius: 10, style: .continuous))
            .contentShape(Rectangle())
            .onTapGesture { if let id = quote.eventID { seek(id) } }
            .accessibilityElement(children: .combine)
            .accessibilityAddTraits(.isButton)
            .accessibilityHint("Перейти к исходному сообщению")
        }
    }

    private var filled: some View {
        VStack(alignment: .leading, spacing: 5) {
            heading
            if let voice = message.attachment, voice.kind == .voice {
                VoiceView(message: message, item: voice).overlay(alignment: .bottomTrailing) { meta.offset(y: 2) }
            } else if let attachment = message.attachment {
                AttachmentView(item: attachment, upload: message.progress, isSending: message.status == .sending)
                    .contentShape(Rectangle())
                    .onTapGesture { if message.eventID != nil { open(attachment) } }
                    .accessibilityAddTraits(.isButton)
                    .padding(.horizontal, isPicture ? -8 : 0).padding(.top, isPicture ? -4 : 0)
                    .overlay(alignment: .bottomTrailing) {
                        if attachment.caption == nil { if isPicture { pictureTime } else { meta.offset(y: 4) } }
                    }
                if let caption = attachment.caption { words(caption).frame(maxWidth: isPicture ? attachment.shownSize.width - 16 : nil, alignment: .leading) }
            } else if let contact = message.contact {
                ContactCardView(card: contact).overlay(alignment: .bottomTrailing) { if !hasFooter { meta } }
            } else { words(message.text) }
            if !message.reactions.isEmpty { reactions.frame(maxWidth: isPicture ? message.attachment.map { $0.shownSize.width - 16 } : nil, alignment: .leading) }
        }
        .overlay(alignment: .bottomTrailing) { if hasFooter { meta } }
        .padding(.horizontal, 12).padding(.top, 8).padding(.bottom, isPicture && message.attachment?.caption == nil && message.reactions.isEmpty ? 4 : 7)
        .background(message.isOwn ? Color.bubbleOwn : .bubbleOther, in: shape)
        .shadow(color: .black.opacity(0.06), radius: 0.8, y: 1)
        .contentShape(.contextMenuPreview, shape)
        .contextMenu { menu }
    }

    /// Под текстом есть реакции: тогда время стоит в их строке, а не в строке текста.
    private var hasFooter: Bool { !message.reactions.isEmpty && (message.attachment == nil || message.attachment?.caption != nil) && !isBare }

    /// Время стоит в последней строке справа, а если не помещается, на своей строке.
    /// Место под него держит невидимый хвост из тех же знаков. Галочки в нём заменяют цифры: пробелы в конце строки система не считает.
    private func words(_ text: String) -> some View {
        let tail = hasFooter ? "" : "\u{2003}" + (message.isEdited ? "изменено\u{00A0}" : "") + time + (message.isOwn ? "000" : "")
        let font = Font.system(size: textSize * systemScale)
        return (Text(message.isContent ? MentionText.make(text) : AttributedString(text)).font(message.isContent ? font : font.italic()).foregroundStyle(message.isContent ? Color.ink : .dim)
            + Text(tail).font(.caption.monospacedDigit()).foregroundStyle(.clear))
            .tint(Color.link)
            .environment(\.openURL, OpenURLAction { url in
                guard let link = MentionText.person(url) else { return .discarded }
                openPerson(link)
                return .handled
            })
            .accessibilityLabel(text)
            .accessibilityActions {
                ForEach(message.isContent ? Mentions.find(in: text).map(\.name) : [], id: \.self) { name in Button("Открыть профиль @\(name)") { openPerson(.init(username: name)) } }
            }
            .overlay(alignment: .bottomTrailing) { if !hasFooter { meta } }
    }

    private var meta: some View {
        HStack(spacing: 3) {
            if message.isEdited { Text("изменено") }
            Text(time)
            if message.isOwn { StatusMark(status: message.status) }
        }
        .font(.caption.monospacedDigit()).foregroundStyle(message.isOwn ? Color.bubbleOwnDim : .dim)
        .lineLimit(1).fixedSize()
    }

    private var isPicture: Bool { message.attachment?.kind == .photo || message.attachment?.kind == .video }

    /// Время прямо на фото, если подписи нет.
    private var pictureTime: some View {
        HStack(spacing: 3) {
            Text(time)
            if message.isOwn { StatusMark(status: message.status, tint: .white) }
        }
        .font(.caption.monospacedDigit()).foregroundStyle(.white)
        .padding(.horizontal, 8).padding(.vertical, 3).background(.black.opacity(0.45), in: Capsule())
        .padding(.bottom, 8)
    }

    private var reactions: some View {
        ReactionRows(spacing: 4) {
            ForEach(message.reactions) { reaction in
                Button { react(reaction.emoji) } label: {
                    Text(reaction.count > 1 ? "\(reaction.emoji) \(reaction.count)" : reaction.emoji).font(.footnote.weight(.medium))
                        .foregroundStyle(reaction.isMine ? .white : Color.ink)
                        .padding(.horizontal, 9).frame(minHeight: 28)
                        .background(reaction.isMine ? Color.deep : .highlight, in: Capsule())
                }
                .buttonStyle(PressButton())
                .accessibilityLabel("\(reaction.emoji), \(reaction.count)")
            }
            if hasFooter { meta.hidden().padding(.leading, 8) } // место под время: само оно стоит у правого края пузыря
        }
        .padding(.top, 1)
    }
}

/// Реакции идут слева направо и переносятся на новую строку, когда места нет.
private struct ReactionRows: Layout {
    let spacing: CGFloat

    private func arrange(_ width: CGFloat, _ views: Subviews) -> (spots: [CGPoint], size: CGSize) {
        var spots: [CGPoint] = [], x: CGFloat = 0, y: CGFloat = 0, row: CGFloat = 0, widest: CGFloat = 0
        for view in views {
            let size = view.sizeThatFits(.unspecified)
            if x > 0, x + size.width > width { x = 0; y += row + spacing; row = 0 }
            spots.append(CGPoint(x: x, y: y))
            widest = max(widest, x + size.width)
            x += size.width + spacing
            row = max(row, size.height)
        }
        return (spots, CGSize(width: widest, height: y + row))
    }

    func sizeThatFits(proposal: ProposedViewSize, subviews: Subviews, cache _: inout ()) -> CGSize { arrange(proposal.width ?? .infinity, subviews).size }

    func placeSubviews(in bounds: CGRect, proposal: ProposedViewSize, subviews: Subviews, cache _: inout ()) {
        for (view, spot) in zip(subviews, arrange(proposal.width ?? bounds.width, subviews).spots) {
            view.place(at: CGPoint(x: bounds.minX + spot.x, y: bounds.minY + spot.y), proposal: .unspecified)
        }
    }
}

private struct StatusMark: View {
    let status: ChatMessage.Status
    var tint = Color.tick
    var body: some View {
        switch status {
        case .sending: Image(systemName: "clock").accessibilityLabel("Отправляется")
        case .sent: Image(systemName: "checkmark").foregroundStyle(tint).accessibilityLabel("Отправлено")
        case .read:
            HStack(spacing: -7) {
                Image(systemName: "checkmark")
                Image(systemName: "checkmark")
            }
            .foregroundStyle(tint)
            .accessibilityElement(children: .ignore).accessibilityLabel("Прочитано")
        case .failed: Image(systemName: "exclamationmark.triangle").foregroundStyle(Color.danger).accessibilityLabel("Не отправлено")
        }
    }
}
