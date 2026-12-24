import RyadomCore
import RyadomMatrix
import SwiftUI

/// Профиль контакта.
struct ProfileScreen: View {
    @Environment(AppModel.self) private var model
    @Environment(\.dismiss) private var dismiss
    let member: Member
    @State private var isPicking = false
    private let photos = PhotoStore.shared

    @State private var isCopied = false
    private var isContact: Bool { model.isContact(member.userId) }
    private var canChoose: Bool { model.me?.canInvite == true && member.userId != model.me?.userId }
    private var isMine: Bool { photos.hasChosen(for: member.userId) }

    var body: some View {
        ScrollView {
            VStack(spacing: 0) {
                hero
                HStack(spacing: 8) {
                    action("Написать", "bubble.left") {
                        Task {
                            await model.openChat(with: member)
                            dismiss()
                        }
                    }
                    if model.canCall(member.userId) {
                        action("Звонок", "phone") { model.calls.start(to: member) }
                        action("Видео", "video") { model.calls.start(to: member, video: true) }
                    }
                }
                .padding(.horizontal, 16).padding(.vertical, 14)

                VStack(spacing: 0) {
                    if let handle = member.handle {
                        Button { UIPasteboard.general.string = handle; isCopied = true } label: {
                            InfoRow(icon: "at", title: handle, detail: isCopied ? "Скопировано" : "Короткое имя для поиска")
                        }
                    }
                    if canChoose, !isContact {
                        Button { Task { await model.setContact(member, true) } } label: { InfoRow(icon: "person.badge.plus", title: "Добавить в контакты", detail: "После этого можно звонить") }
                    }
                    if let birthday = member.birthday {
                        InfoRow(icon: "gift", title: birthday.withYear, detail: birthdayNote(birthday.daysLeft()))
                    }
                    if let note = member.note, note != member.displayName { InfoRow(icon: "tag", title: "Приглашение для: \(note)", detail: "Пометку видите только вы") }
                    if let chat = model.chats.first(where: { $0.peerID == member.userId }) { ChatContentRows(rooms: chat.rooms) }
                    NavigationLink { SafetyScreen(member: member) } label: {
                        InfoRow(icon: "checkmark.shield", title: "Сквозное шифрование", detail: "Сравните код безопасности при встрече")
                    }
                    if model.me?.isAdmin == true {
                        NavigationLink { DevicesScreen(member: member) } label: { InfoRow(icon: "iphone", title: "Устройства и доступ") }
                    }
                    Button { isPicking = true } label: {
                        InfoRow(icon: "camera", title: isMine ? "Заменить фото для себя" : "Поставить фото для себя",
                                detail: "Увидите только вы, у других ничего не изменится")
                    }
                    ShareContactRow(member: member) { dismiss() }
                    if isMine {
                        Button { photos.choose(nil, for: member.userId) } label: { InfoRow(icon: "trash", title: "Убрать фото для себя", tint: .danger) }
                    }
                    if canChoose {
                        if isContact, !member.isAdmin {
                            Button { Task { await model.setContact(member, false) } } label: { InfoRow(icon: "person.badge.minus", title: "Убрать из контактов", detail: "Переписка останется") }
                        }
                        if !member.isAdmin || model.blocked.contains(member.userId) {
                            BlockButton(member: member) { InfoRow(icon: "hand.raised", title: model.blocked.contains(member.userId) ? "Разблокировать" : "Заблокировать", tint: .danger) }
                        }
                    }
                }
                .buttonStyle(.plain)
                .padding(.horizontal, 20)
            }
            .padding(.bottom, 24)
        }
        .background(Backdrop())
        .navigationTitle("Контакт").navigationBarTitleDisplayMode(.inline)
        .photoPicker(isPresented: $isPicking) { photos.choose($0, for: member.userId) }
        .task { await photos.refresh(member.userId) }
        .task { await model.presence.watch(member.userId) }
    }

    private var hero: some View {
        ZStack(alignment: .bottomLeading) {
            Color.clear.overlay {
                if let photo = photos.image(of: member.userId, large: true) {
                    Image(uiImage: photo).resizable().scaledToFill()
                } else {
                    ZStack {
                        Rectangle().fill(Avatar.color(member.userId).gradient)
                        Text(Avatar.initials(member.displayName)).font(.system(size: 96, weight: .semibold)).foregroundStyle(.white.opacity(0.9))
                    }
                }
            }
            .clipped()
            .accessibilityHidden(true)
            LinearGradient(colors: [.clear, .black.opacity(0.6)], startPoint: .center, endPoint: .bottom).accessibilityHidden(true)
            HStack(alignment: .bottom) {
                VStack(alignment: .leading, spacing: 2) {
                    Text(member.displayName).font(.system(size: 27, weight: .bold)).accessibilityAddTraits(.isHeader)
                    if member.isAdmin { Text("Администратор").font(.subheadline) }
                    if let seen = model.presence.of(member.userId)?.text() { Text(seen).font(.subheadline) }
                }
                .foregroundStyle(.white)
                Spacer(minLength: 12)
            }
            .padding(.leading, 18).padding(.trailing, 12).padding(.bottom, 14)
        }
        .frame(height: 320)
        .frame(maxWidth: .infinity)
    }

    private func birthdayNote(_ days: Int) -> String {
        days == 0 ? "Сегодня день рождения" : "День рождения " + Birthday.left(days)
    }

    private func action(_ title: String, _ icon: String, _ run: @escaping () -> Void) -> some View {
        Button(action: run) {
            VStack(spacing: 5) {
                Image(systemName: icon).font(.system(size: 21))
                Text(title).font(.footnote.weight(.medium))
            }
            .foregroundStyle(Color.link)
            .frame(maxWidth: .infinity, minHeight: 64)
            .card()
        }
        .buttonStyle(PressButton())
    }
}

/// Блокировка с объяснением, что изменится. Разблокировка срабатывает сразу.
struct BlockButton<Content: View>: View {
    @Environment(AppModel.self) private var model
    let member: Member
    @ViewBuilder let label: () -> Content
    @State private var isAsking = false

    var body: some View {
        Button {
            if model.blocked.contains(member.userId) { Task { await model.setBlocked(member.userId, false) } } else { isAsking = true }
        } label: { label() }
        .confirmationDialog("Заблокировать: \(member.displayName)?", isPresented: $isAsking, titleVisibility: .visible) {
            Button("Заблокировать", role: .destructive) { Task { await model.setBlocked(member.userId, true) } }
        } message: { Text("Сообщения и звонки этого человека перестанут приходить, а прежние скроются. Он об этом не узнает.") }
    }
}

/// Выбор короткого имени: сразу после входа и потом из профиля.
struct UsernameScreen: View {
    @Environment(AppModel.self) private var model
    @Environment(\.dismiss) private var dismiss
    var isFirst = false
    @State private var name = ""
    @State private var error: String?
    @State private var isBusy = false

    private var clean: String? { Username.clean(name) }

    var body: some View {
        ScrollView {
            VStack(alignment: .leading, spacing: 20) {
                if isFirst { Text("Ваше короткое имя").font(.title.bold()) }
                Text("По нему вас найдут в поиске и смогут написать. Двух одинаковых имён не бывает.").font(.body)
                HStack(spacing: 2) {
                    Text("@").foregroundStyle(Color.dim)
                    TextField("marti_77", text: $name)
                        .keyboardType(.asciiCapable).textInputAutocapitalization(.never).autocorrectionDisabled()
                        .submitLabel(.done).onSubmit(save).accessibilityLabel("Короткое имя")
                }
                .font(.title3).padding(16).card()
                if let error { Label(error, systemImage: "exclamationmark.circle").foregroundStyle(Color.danger) } else {
                    Text("От 4 до 32 знаков: латинские буквы, цифры и «_». Первой идёт буква.").font(.footnote).foregroundStyle(Color.dim)
                }
                Button(isBusy ? "Сохраняем…" : "Готово", action: save).buttonStyle(BigButton()).disabled(clean == nil || isBusy)
                if isFirst { Button("Не сейчас") { model.isUsernameLater = true }.buttonStyle(BigButton(quiet: true)) }
            }
            .foregroundStyle(Color.ink)
            .padding(24).padding(.top, isFirst ? 24 : 0)
            .frame(maxWidth: 560).frame(maxWidth: .infinity)
        }
        .scrollDismissesKeyboard(.interactively)
        .background(Backdrop())
        .navigationTitle(isFirst ? "" : "Короткое имя").navigationBarTitleDisplayMode(.inline)
        .onAppear { if name.isEmpty { name = model.me?.username ?? "" } }
        .onChange(of: name) { error = nil }
    }

    private func save() {
        guard let clean, !isBusy else { return }
        isBusy = true
        Task {
            error = await model.takeUsername(clean)
            isBusy = false
            if error == nil, !isFirst { dismiss() }
        }
    }
}

/// Все участники. Экран есть только у администратора.
struct EveryoneScreen: View {
    @Environment(AppModel.self) private var model
    @State private var people: [Member] = []
    @State private var error: String?
    @State private var search = ""

    private var shown: [Member] {
        people.filter { search.isEmpty || $0.displayName.localizedCaseInsensitiveContains(search) || $0.username?.localizedCaseInsensitiveContains(search) == true }
    }

    var body: some View {
        List {
            ForEach(shown) { person in
                NavigationLink { ProfileScreen(member: person) } label: {
                    HStack(spacing: 12) {
                        Avatar(name: person.displayName, id: person.userId, size: 42)
                        VStack(alignment: .leading, spacing: 2) {
                            Text(person.displayName).font(.callout.weight(.semibold)).foregroundStyle(Color.ink).lineLimit(1)
                            if let detail = detail(person) { Text(detail).font(.subheadline).foregroundStyle(Color.dim).lineLimit(1) }
                        }
                    }
                }
                .listRowBackground(Color.clear)
            }
        }
        .listStyle(.plain).clearList()
        .overlay {
            if let error { ContentUnavailableView("Список не загрузился", systemImage: "wifi.exclamationmark", description: Text(error)) }
            else if people.isEmpty { ProgressView() } else if shown.isEmpty { ContentUnavailableView.search(text: search) }
        }
        .searchable(text: $search, placement: .navigationBarDrawer(displayMode: .always), prompt: "Имя или короткое имя")
        .navigationTitle("Все участники").navigationBarTitleDisplayMode(.inline)
        .task { await load() }.refreshable { await load() }
    }

    private func detail(_ person: Member) -> String? {
        let host = people.first { $0.userId == person.invitedBy }.map { "от: " + $0.displayName }
        let parts = [person.handle, host].compactMap { $0 }
        return parts.isEmpty ? nil : parts.joined(separator: ", ")
    }

    private func load() async {
        #if DEBUG
        if Demo.isOn { people = Demo.members; return }
        #endif
        do {
            people = try await model.connect().1.everyone()
            error = nil
        } catch { self.error = people.isEmpty ? error.userText : nil }
    }
}

/// Код, который двое сравнивают вслух или глядя на оба экрана.
struct SafetyScreen: View {
    @Environment(AppModel.self) private var model
    let member: Member
    @State private var code: [String]?
    @State private var note: String?
    @State private var isChanged = false

    var body: some View {
        ScrollView {
            VStack(alignment: .leading, spacing: 20) {
                Text("Откройте этот экран на двух телефонах. Если числа совпали, переписку и звонки читаете и слышите только вы двое.").font(.body)
                if let code {
                    LazyVGrid(columns: Array(repeating: GridItem(.flexible()), count: 4), spacing: 14) {
                        ForEach(Array(code.enumerated()), id: \.offset) { Text($0.element).font(.title3.weight(.semibold).monospacedDigit()).minimumScaleFactor(0.6).lineLimit(1) }
                    }
                    .padding(.vertical, 22).padding(.horizontal, 10).card()
                    .accessibilityElement(children: .combine)
                } else if let note { Text(note).foregroundStyle(Color.dim) } else { ProgressView().frame(maxWidth: .infinity) }
                if isChanged {
                    Label("Ключ этого человека изменился. Так бывает после нового входа, но лучше позвонить и проверить.", systemImage: "exclamationmark.shield").foregroundStyle(Color.danger)
                }
                Text("Если числа разные, не пишите ничего важного и скажите администратору.").font(.subheadline).foregroundStyle(Color.dim)
            }
            .foregroundStyle(Color.ink)
            .padding(20)
        }
        .background(Backdrop())
        .navigationTitle("Код безопасности").navigationBarTitleDisplayMode(.inline)
        .task { await load() }
    }

    private func load() async {
        #if DEBUG
        if Demo.isOn { code = SafetyCode.make((user: "a", key: "a"), (user: "b", key: "b")); return }
        #endif
        do {
            let (matrix, _) = try await model.connect()
            code = try await matrix.safetyCode(with: member.userId)
            if code == nil { note = "Кода пока нет: \(member.displayName) ещё не завершает настройку на своём телефоне." }
            isChanged = try await matrix.hasChangedIdentity(member.userId)
        } catch { note = error.userText }
    }
}

/// Своя страница: фото, которое видят все.
struct MyProfileScreen: View {
    @Environment(AppModel.self) private var model
    @Environment(\.dismiss) private var dismiss
    @State private var isPicking = false
    @State private var isBusy = false
    @State private var isRenaming = false
    @State private var name = ""

    var body: some View {
        ScrollView {
            if let me = model.me {
                VStack(spacing: 6) {
                    Avatar(name: me.displayName, id: me.userId, size: 120).overlay { if isBusy { ProgressView().tint(.white) } }
                    Text(me.displayName).font(.title2.bold()).foregroundStyle(Color.ink).multilineTextAlignment(.center)
                    Text(me.isAdmin ? "Администратор" : me.familyName).font(.subheadline).foregroundStyle(Color.dim)
                }
                .padding(.vertical, 22)
                VStack(spacing: 0) {
                    if me.canRename == true {
                        Button { name = me.displayName; isRenaming = true } label: { InfoRow(icon: "pencil", title: "Изменить имя", detail: "Его видят все, с кем вы общаетесь") }
                    }
                    if me.canInvite == true {
                        let username = me.username ?? ""
                        NavigationLink { UsernameScreen() } label: {
                            InfoRow(icon: "at", title: username.isEmpty ? "Выбрать короткое имя" : "@" + username, detail: "По нему вас можно найти в поиске")
                        }
                    }
                    let hasPhoto = PhotoStore.shared.image(of: me.userId) != nil
                    Button { isPicking = true } label: { InfoRow(icon: "camera", title: hasPhoto ? "Заменить фото" : "Выбрать фото", detail: "Его увидят все контакты") }
                    if hasPhoto { Button { save(nil) } label: { InfoRow(icon: "trash", title: "Убрать фото", tint: .danger) } }
                    if let mine = model.members.first(where: { $0.userId == me.userId }) { ShareContactRow(member: mine) { dismiss() } }
                    if let birthday = model.members.first(where: { $0.userId == me.userId })?.birthday {
                        InfoRow(icon: "gift", title: birthday.withYear, detail: "День рождения " + Birthday.left(birthday.daysLeft()))
                    }
                }
                .buttonStyle(.plain).disabled(isBusy)
                .padding(.horizontal, 20)
                Text("Сообщения и звонки зашифрованы так, что сервер их не видит. Фото профиля хранится на вашем сервере открыто, иначе новые контакты его бы не увидели.")
                    .font(.footnote).foregroundStyle(Color.dim).padding(20)
            }
        }
        .background(Backdrop())
        .navigationTitle("Мой профиль").navigationBarTitleDisplayMode(.inline)
        .photoPicker(isPresented: $isPicking) { save($0) }
        .alert("Как вас называть?", isPresented: $isRenaming) {
            TextField("Имя или прозвище", text: $name).textInputAutocapitalization(.words)
            Button("Отмена", role: .cancel) {}
            Button("Сохранить") {
                isBusy = true
                Task {
                    await model.rename(name)
                    isBusy = false
                }
            }
            .disabled(name.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty)
        }
    }

    private func save(_ photo: UIImage?) {
        isBusy = true
        Task {
            await model.setMyPhoto(photo)
            isBusy = false
        }
    }
}
