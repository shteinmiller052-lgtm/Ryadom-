import RyadomCore
import RyadomMatrix
import SwiftUI

struct ChatsScreen: View {
    @Environment(AppModel.self) private var model
    @State private var search = ""

    private var chats: [ChatSummary] {
        let sorted = model.chats.sorted {
            $0.isFavourite != $1.isFavourite ? $0.isFavourite : ($0.date ?? .distantPast) > ($1.date ?? .distantPast)
        }
        return search.isEmpty ? sorted : sorted.filter { model.title(of: $0).localizedCaseInsensitiveContains(search) }
    }

    var body: some View {
        @Bindable var model = model
        NavigationStack(path: $model.chatPath) {
            List(chats) { chat in
                NavigationLink(value: chat.id) { ChatRow(chat: chat) }
                    .listRowBackground(Color.clear)
                    .listRowSeparator(.hidden)
            }
            .listStyle(.plain)
            .clearList()
            .overlay {
                if model.chats.isEmpty {
                    ContentUnavailableView {
                        Label("Здесь будут чаты", systemImage: "bubble.left.and.bubble.right")
                    } description: { Text("Откройте вкладку «Семья» и напишите первым.") } actions: {
                        Button("Выбрать, кому написать") { model.tab = .contacts }.buttonStyle(BigButton()).padding(.horizontal, 32)
                    }
                }
            }
            .navigationTitle("Чаты")
            .toolbar { if model.link == .offline { ToolbarItem(placement: .topBarTrailing) { Label("Нет сети", systemImage: "wifi.slash").labelStyle(.titleAndIcon).font(.footnote) } } }
            .searchable(text: $search, prompt: "Найти чат")
            .refreshable { await model.refresh() }
            .navigationDestination(for: String.self) { ChatScreen(roomID: $0) }
        }
    }
}

private struct ChatRow: View {
    @Environment(AppModel.self) private var model
    let chat: ChatSummary

    var body: some View {
        HStack(spacing: 14) {
            Avatar(name: model.title(of: chat), id: chat.peerID ?? chat.id, size: 62)
            VStack(alignment: .leading, spacing: 4) {
                HStack {
                    Text(model.title(of: chat)).font(.title3.weight(.semibold)).lineLimit(1)
                    if chat.isFavourite { Image(systemName: "pin.fill").font(.caption).foregroundStyle(.secondary) }
                    Spacer()
                    if let date = chat.date {
                        Text(date, format: Calendar.current.isDateInToday(date) ? .dateTime.hour().minute() : .dateTime.day().month(.abbreviated))
                            .font(.subheadline).foregroundStyle(.secondary)
                    }
                }
                HStack {
                    Text(chat.preview.isEmpty ? "Напишите первым" : chat.preview).foregroundStyle(.secondary).lineLimit(2)
                    Spacer()
                    if chat.unread > 0 {
                        Text("\(chat.unread)").font(.subheadline.bold().monospacedDigit()).foregroundStyle(Color.onAccent)
                            .padding(.horizontal, 9).padding(.vertical, 3).background(.accent, in: Capsule())
                    }
                }
            }
        }
        .padding(.vertical, 6)
        .accessibilityElement(children: .combine)
    }
}

@MainActor @Observable
final class ChatModel {
    private(set) var messages: [ChatMessage] = []
    private(set) var isReady = false
    private(set) var changed: [String] = []
    var error: String?
    private var session: MatrixSession?
    private var timeline: ChatTimeline?
    private var isLoadingOlder = false

    func open(_ room: String, _ model: AppModel) async {
        do {
            let (matrix, _) = try await model.connect()
            // Сразу после запуска комната может ещё не загрузиться из базы.
            for attempt in 0 ..< 20 {
                do { timeline = try await matrix.chat(room); break } catch MatrixError.notReady where attempt < 19 { try await Task.sleep(for: .milliseconds(250)) }
            }
            await timeline?.observe { list in Task { @MainActor [weak self] in self?.messages = list } }
            isReady = true
            session = matrix
            changed = await timeline?.changedIdentities() ?? []
            await timeline?.markRead()
        } catch is CancellationError {} catch { self.error = error.localizedDescription }
    }

    func act(_ work: @escaping (ChatTimeline) async throws -> Void) {
        guard let timeline else { return }
        Task { do { try await work(timeline) } catch { self.error = error.localizedDescription } }
    }

    func acceptKeys() {
        guard let session else { return }
        Task {
            do {
                for user in changed { try await session.acceptIdentity(of: user) }
                changed = []
            } catch { self.error = error.localizedDescription }
        }
    }

    func loadOlder() {
        guard isReady, !isLoadingOlder, let timeline else { return }
        isLoadingOlder = true
        Task {
            _ = try? await timeline.loadOlder()
            isLoadingOlder = false
        }
    }
}

struct ChatScreen: View {
    @Environment(AppModel.self) private var model
    @State private var chat = ChatModel()
    @State private var draft = ""
    @State private var replyTo: ChatMessage?
    @State private var editing: ChatMessage?
    @State private var toDelete: ChatMessage?
    @State private var sent = 0
    let roomID: String

    private var summary: ChatSummary? { model.chats.first { $0.id == roomID } }
    private var peer: Member? { summary?.peerID.flatMap { id in model.members.first { $0.userId == id } } }

    var body: some View {
        ScrollView {
            LazyVStack(spacing: 4) {
                Color.clear.frame(height: 1).onAppear { chat.loadOlder() }
                ForEach(Array(chat.messages.enumerated()), id: \.element.id) { index, message in
                    if index == 0 || !Calendar.current.isDate(message.date, inSameDayAs: chat.messages[index - 1].date) {
                        Text(message.date, format: .dateTime.day().month(.wide)).font(.subheadline.weight(.medium))
                            .foregroundStyle(.secondary).padding(.vertical, 12)
                    }
                    Bubble(message: message, showsSender: peer == nil) { emoji in
                        if let id = message.eventID { chat.act { try await $0.react(id, emoji: emoji) } }
                    }
                        .contextMenu { menu(message) }
                }
            }
            .padding(.horizontal, 12)
            .animation(.snappy(duration: 0.25), value: chat.messages.count)
        }
        .defaultScrollAnchor(.bottom)
        .scrollDismissesKeyboard(.interactively)
        .background(Backdrop())
        .safeAreaInset(edge: .bottom) { composer }
        .navigationTitle(summary.map(model.title(of:)) ?? "Чат")
        .navigationBarTitleDisplayMode(.inline)
        .toolbar {
            if let peer {
                ToolbarItem(placement: .topBarTrailing) {
                    Button { model.calls.start(to: peer) } label: { Label("Позвонить", systemImage: "phone.fill") }
                }
            }
        }
        .toolbar(.hidden, for: .tabBar)
        .task(id: roomID) { await chat.open(roomID, model) }
        .onChange(of: chat.messages.last?.id) { chat.act { await $0.markRead() } }
        .sensoryFeedback(.impact(weight: .light), trigger: sent)
        .confirmationDialog("Удалить сообщение у всех?", isPresented: Binding(get: { toDelete != nil }, set: { if !$0 { toDelete = nil } }), titleVisibility: .visible) {
            Button("Удалить у всех", role: .destructive) { if let id = toDelete?.eventID { chat.act { try await $0.delete(id) } } }
        }
        .alert("Рядом", isPresented: Binding(get: { chat.error != nil }, set: { if !$0 { chat.error = nil } })) { Button("Понятно") {} } message: { Text(chat.error ?? "") }
    }

    @ViewBuilder
    private func menu(_ message: ChatMessage) -> some View {
        if let id = message.eventID, message.isContent {
            ControlGroup {
                ForEach(["❤️", "👍", "😂", "😮"], id: \.self) { emoji in Button(emoji) { chat.act { try await $0.react(id, emoji: emoji) } } }
            }
            Button("Ответить", systemImage: "arrowshape.turn.up.left") { replyTo = message; editing = nil }
            Button("Скопировать", systemImage: "doc.on.doc") { UIPasteboard.general.string = message.text }
            if message.isOwn {
                Button("Изменить", systemImage: "pencil") { editing = message; replyTo = nil; draft = message.text }
                Button("Удалить у всех", systemImage: "trash", role: .destructive) { toDelete = message }
            }
        }
    }

    private var composer: some View {
        VStack(spacing: 8) {
            if let user = chat.changed.first {
                VStack(alignment: .leading, spacing: 10) {
                    Label("Ключ безопасности изменился: \(model.name(of: user))", systemImage: "exclamationmark.shield.fill").font(.headline)
                    Text("Отправка остановлена. Позвоните этому человеку обычным звонком и спросите, менял ли он телефон.").font(.subheadline)
                    Button("Да, это точно он") { chat.acceptKeys() }.font(.headline).frame(minHeight: 44)
                }
                .padding(16).frame(maxWidth: .infinity, alignment: .leading).card()
            }
            if let context = editing ?? replyTo {
                HStack {
                    VStack(alignment: .leading) {
                        Text(editing != nil ? "Изменить сообщение" : "Ответ: " + model.name(of: context.sender)).font(.subheadline.bold()).foregroundStyle(.accent)
                        Text(context.text).lineLimit(1).font(.subheadline)
                    }
                    Spacer()
                    Button { if editing != nil { draft = "" }; editing = nil; replyTo = nil } label: { Label("Отменить", systemImage: "xmark").labelStyle(.iconOnly).frame(width: 44, height: 44) }
                }
                .padding(.leading, 18).glass(RoundedRectangle(cornerRadius: 22, style: .continuous))
            }
            GlassGroup(spacing: 10) {
                HStack(alignment: .bottom, spacing: 10) {
                    TextField("Сообщение", text: $draft, axis: .vertical)
                        .lineLimit(1 ... 6).font(.title3)
                        .padding(.horizontal, 20).padding(.vertical, 13)
                        .glass(RoundedRectangle(cornerRadius: 26, style: .continuous))
                    RoundButton(icon: editing == nil ? "arrow.up" : "checkmark", title: "Отправить", size: 52, tint: .accent, foreground: .onAccent, action: send)
                        .disabled(draft.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty || !chat.isReady)
                }
            }
        }
        .padding(.horizontal, 12).padding(.bottom, 8)
    }

    private func send() {
        let text = draft.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !text.isEmpty else { return }
        if let id = editing?.eventID { chat.act { try await $0.edit(id, text: text) } } else {
            let reply = replyTo?.eventID
            chat.act { try await $0.send(text, replyTo: reply) }
        }
        draft = ""
        editing = nil
        replyTo = nil
        sent += 1
    }
}

private struct Bubble: View {
    @Environment(AppModel.self) private var model
    let message: ChatMessage
    let showsSender: Bool
    let react: (String) -> Void

    var body: some View {
        HStack {
            if message.isOwn { Spacer(minLength: 48) }
            VStack(alignment: message.isOwn ? .trailing : .leading, spacing: 4) {
                VStack(alignment: .leading, spacing: 6) {
                    if showsSender, !message.isOwn { Text(model.name(of: message.sender)).font(.subheadline.bold()).foregroundStyle(.accent) }
                    if let quote = message.quote {
                        HStack(spacing: 8) {
                            Capsule().frame(width: 3)
                            VStack(alignment: .leading) {
                                Text(model.name(of: quote.sender)).font(.subheadline.bold())
                                Text(quote.text).font(.subheadline).lineLimit(2)
                            }
                        }
                        .fixedSize(horizontal: false, vertical: true).opacity(0.85)
                    }
                    Text(message.text).font(.title3).italic(!message.isContent).opacity(message.isContent ? 1 : 0.7)
                    HStack(spacing: 5) {
                        if message.isEdited { Text("изменено") }
                        Text(message.date, format: .dateTime.hour().minute())
                        if message.isOwn { StatusMark(status: message.status) }
                    }
                    .font(.caption).opacity(0.75)
                }
                .padding(.horizontal, 15).padding(.vertical, 10)
                .foregroundStyle(message.isOwn ? .white : .primary)
                .background(message.isOwn ? Color.bubbleOwn : .bubbleOther, in: RoundedRectangle(cornerRadius: 22, style: .continuous))
                if case let .failed(reason) = message.status { Text(reason).font(.footnote).foregroundStyle(Color.callEnd) }
                if !message.reactions.isEmpty {
                    HStack(spacing: 6) {
                        ForEach(message.reactions) { r in
                            Button { react(r.emoji) } label: { Text(r.count > 1 ? "\(r.emoji) \(r.count)" : r.emoji) }
                                .buttonStyle(.plain).padding(.horizontal, 9).padding(.vertical, 4)
                                .background(r.isMine ? Color.accent.opacity(0.25) : Color.bubbleOther, in: Capsule())
                        }
                    }
                }
            }
            if !message.isOwn { Spacer(minLength: 48) }
        }
        .padding(.vertical, 2)
    }
}

private struct StatusMark: View {
    let status: ChatMessage.Status
    var body: some View {
        switch status {
        case .sending: Image(systemName: "clock").accessibilityLabel("Отправляется")
        case .sent: Image(systemName: "checkmark").accessibilityLabel("Отправлено")
        case .read: Image(systemName: "eye.fill").accessibilityLabel("Прочитано")
        case .failed: Image(systemName: "exclamationmark.triangle.fill").accessibilityLabel("Не отправлено")
        }
    }
}
