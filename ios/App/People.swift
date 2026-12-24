import RyadomCore
import RyadomMatrix
import SwiftUI

/// Кого открыть: по @имени из текста или по карточке, где известен и номер человека.
struct PersonLink: Equatable {
    let username: String
    var id: String?
}

extension EnvironmentValues { @Entry var openPerson: (PersonLink) -> Void = { _ in } }

extension AppModel {
    /// Профиль всегда подтверждает сервер: имя в карточке пишет отправитель, а короткое имя могло перейти к другому.
    func person(at link: PersonLink) async -> Result<Member, PersonLinkError> {
        if link.username == me?.username, link.id == nil || link.id == me?.userId, let mine = members.first(where: { $0.userId == me?.userId }) { return .success(mine) }
        var found: Member?
        #if DEBUG
        if Demo.isOn { found = ([Demo.stranger] + members).first { $0.username == link.username } }
        #endif
        if found == nil {
            do { found = try await connect().1.find(username: link.username) } catch { return .failure(.init(text: error.userText)) }
        }
        guard let found else { return .failure(.init(text: link.id == nil ? "Имени @\(link.username) ни у кого нет." : "Человека с таким именем больше нет.")) }
        if let id = link.id, found.userId != id { return .failure(.init(text: "Это короткое имя теперь у другого человека.")) }
        meet([found])
        return .success(found)
    }

    func share(_ card: ContactCard, to chat: ChatSummary) async {
        do {
            try await connect().0.chat(chat.rooms).send(card)
            tab = .chats
            chatPath = [chat.id]
        } catch { alert = error.userText }
    }
}

struct PersonLinkError: Error { let text: String }

/// Текст сообщения, в котором @имена стали ссылками.
enum MentionText {
    private static let scheme = "ryadom-person"

    static func make(_ text: String) -> AttributedString {
        var result = AttributedString(text)
        for mention in Mentions.find(in: text) {
            guard let range = Range(mention.range, in: result) else { continue }
            result[range].link = URL(string: "\(scheme):\(mention.name)")
        }
        return result
    }

    static func person(_ url: URL) -> PersonLink? {
        url.scheme == scheme ? PersonLink(username: String(url.absoluteString.dropFirst(scheme.count + 1))) : nil
    }
}

/// Карточка контакта внутри сообщения.
struct ContactCardView: View {
    @Environment(AppModel.self) private var model
    @Environment(\.openPerson) private var openPerson
    let card: ContactCard

    /// Знакомого показываем под тем именем, под которым его знает этот телефон.
    private var name: String { model.known(card.userID)?.displayName ?? card.name }

    var body: some View {
        Button { openPerson(PersonLink(username: card.username, id: card.userID)) } label: {
            VStack(alignment: .leading, spacing: 8) {
                HStack(spacing: 11) {
                    Avatar(name: name, id: card.userID, size: 46)
                    VStack(alignment: .leading, spacing: 1) {
                        Text(name).font(.callout.weight(.semibold)).foregroundStyle(Color.ink).lineLimit(2)
                        Text("@" + card.username).font(.subheadline).foregroundStyle(Color.dim).lineLimit(1)
                    }
                }
                Text("Открыть профиль").font(.subheadline.weight(.semibold)).foregroundStyle(Color.link)
            }
            .frame(minWidth: 216, alignment: .leading) // справа внизу место под время
            .contentShape(Rectangle())
        }
        .buttonStyle(.plain)
        .accessibilityElement(children: .ignore)
        .accessibilityLabel("Контакт: \(name), @\(card.username)")
        .accessibilityHint("Открыть профиль")
        .accessibilityAddTraits(.isButton)
    }
}

/// Профиль, открытый из чата: свой или чужой.
struct PersonSheet: View {
    @Environment(AppModel.self) private var model
    @Environment(\.dismiss) private var dismiss
    let member: Member

    var body: some View {
        NavigationStack {
            Group { if member.userId == model.me?.userId { MyProfileScreen() } else { ProfileScreen(member: member) } }
                .toolbar { ToolbarItem(placement: .cancellationAction) { Button("Закрыть") { dismiss() } } }
        }
    }
}

/// Что можно сделать в личном чате. Полный профиль открывается отсюда же.
struct ChatActionsSheet: View {
    @State private var size = PresentationDetent.medium
    let member: Member
    let rooms: [String]
    let close: () -> Void

    var body: some View {
        NavigationStack {
            ScrollView {
                VStack(spacing: 0) {
                    HStack(spacing: 14) {
                        Avatar(name: member.displayName, id: member.userId, size: 60)
                            .overlay(alignment: .bottomTrailing) { OnlineDot(user: member.userId) }
                        VStack(alignment: .leading, spacing: 2) {
                            Text(member.displayName).font(.title3.weight(.semibold)).foregroundStyle(Color.ink).lineLimit(2)
                            SeenLabel(user: member.userId).font(.subheadline)
                        }
                        Spacer(minLength: 0)
                    }
                    .accessibilityElement(children: .combine)
                    .padding(.vertical, 12)
                    ShareContactRow(member: member, done: close)
                    // Дальше открываются целые экраны, половины листа им мало.
                    ChatContentRows(rooms: rooms) { size = .large }
                    NavigationLink { ProfileScreen(member: member, close: close).onAppear { size = .large } } label: { InfoRow(icon: "person.crop.circle", title: "Перейти в профиль") }
                }
                .buttonStyle(.plain)
                .padding(.horizontal, 20)
            }
            .background(Backdrop())
            .navigationTitle("Чат").navigationBarTitleDisplayMode(.inline)
            .toolbar { ToolbarItem(placement: .cancellationAction) { Button("Закрыть", action: close) } }
        }
        .presentationDetents([.medium, .large], selection: $size)
    }
}

/// Чей контакт отправить в этот чат.
struct ContactPicker: View {
    @Environment(AppModel.self) private var model
    @Environment(\.dismiss) private var dismiss
    @State private var search = ""
    @State private var isUnnamed = false
    let pick: (ContactCard) -> Void

    private var people: [Member] {
        model.members.filter { $0.matches(search) }.sorted { $0.displayName.localizedStandardCompare($1.displayName) == .orderedAscending }
    }

    var body: some View {
        NavigationStack {
            List(people) { member in
                Button {
                    guard let card = ContactCard(member) else { isUnnamed = true; return }
                    dismiss()
                    pick(card)
                } label: { PersonLabel(member: member) }
                    .buttonStyle(RowButton()).plainRow()
            }
            .listStyle(.plain).clearList()
            .overlay { if people.isEmpty { ContentUnavailableView.search(text: search) } }
            .navigationTitle("Чей контакт отправить").navigationBarTitleDisplayMode(.inline)
            .searchField($search)
            .toolbar { ToolbarItem(placement: .cancellationAction) { Button("Отмена") { dismiss() } } }
            .unnamedAlert($isUnnamed)
        }
    }
}

/// «Поделиться контактом» в профиле: дальше выбирают чат.
struct ShareContactRow: View {
    @State private var card: ContactCard?
    @State private var isUnnamed = false
    let member: Member
    let done: () -> Void

    var body: some View {
        Button { if let made = ContactCard(member) { card = made } else { isUnnamed = true } } label: {
            InfoRow(icon: "square.and.arrow.up", title: "Поделиться контактом", detail: "Отправить карточку в чат")
        }
        .sheet(isPresented: Binding(get: { card != nil }, set: { if !$0 { card = nil } })) {
            if let card { ChatPicker(card: card, done: done) }
        }
        .unnamedAlert($isUnnamed)
    }
}

private struct ChatPicker: View {
    @Environment(AppModel.self) private var model
    @Environment(\.dismiss) private var dismiss
    @State private var search = ""
    let card: ContactCard
    let done: () -> Void

    private var chats: [ChatSummary] {
        model.visibleChats.filter { search.isEmpty || model.title(of: $0).localizedCaseInsensitiveContains(search) }
            .sorted { ($0.date ?? .distantPast) > ($1.date ?? .distantPast) }
    }

    var body: some View {
        NavigationStack {
            List(chats) { chat in
                Button {
                    dismiss()
                    done()
                    Task { await model.share(card, to: chat) }
                } label: {
                    HStack(spacing: 12) {
                        Avatar(name: model.title(of: chat), id: chat.peerID ?? chat.id, size: 42)
                        Text(model.title(of: chat)).font(.callout.weight(.semibold)).foregroundStyle(Color.ink).lineLimit(1)
                        Spacer(minLength: 0)
                    }
                    .padding(.vertical, 8)
                }
                .buttonStyle(RowButton()).plainRow()
            }
            .listStyle(.plain).clearList()
            .overlay {
                if model.visibleChats.isEmpty { ContentUnavailableView("Чатов пока нет", systemImage: "bubble.left") } else if chats.isEmpty { ContentUnavailableView.search(text: search) }
            }
            .navigationTitle("Кому отправить").navigationBarTitleDisplayMode(.inline)
            .searchField($search)
            .toolbar { ToolbarItem(placement: .cancellationAction) { Button("Отмена") { dismiss() } } }
        }
    }
}

private extension View {
    func unnamedAlert(_ isShown: Binding<Bool>) -> some View {
        alert("Нет короткого имени", isPresented: isShown) { Button("Понятно") {} } message: {
            Text("Этот человек ещё не выбрал короткое имя, поэтому передать его контакт нельзя.")
        }
    }
}

/// Полоска закреплённых сообщений под шапкой чата.
struct PinnedBar: View {
    let pinned: [ChatMessage]
    let canPin: Bool
    let open: (ChatMessage) -> Void
    let unpin: (ChatMessage) -> Void
    @State private var back = 0

    private var index: Int { max(0, pinned.count - 1 - back % max(1, pinned.count)) }

    var body: some View {
        let message = pinned[index]
        Button { open(message); back = (back + 1) % pinned.count } label: {
            HStack(spacing: 10) {
                Image(systemName: "pin.fill").font(.footnote).foregroundStyle(Color.link)
                VStack(alignment: .leading, spacing: 0) {
                    HStack(spacing: 6) {
                        Text("Закреплённое сообщение").foregroundStyle(Color.link)
                        if pinned.count > 1 { Text("\(index + 1) из \(pinned.count)").monospacedDigit().foregroundStyle(Color.dim) }
                    }
                    .font(.footnote.weight(.semibold))
                    Text(message.text).font(.footnote).foregroundStyle(Color.ink).lineLimit(1)
                }
                Spacer(minLength: 0)
            }
            .padding(.horizontal, 14).frame(minHeight: 48)
            .contentShape(Rectangle())
        }
        .buttonStyle(.plain)
        .glass(RoundedRectangle(cornerRadius: 16, style: .continuous))
        .contextMenu { if canPin { Button("Открепить", systemImage: "pin.slash") { unpin(message) } } }
        .padding(.horizontal, 10).padding(.top, 4)
        .frame(maxWidth: 836)
        .accessibilityHint("Перейти к сообщению")
        .onChange(of: pinned.last?.id) { back = 0 }
    }
}
