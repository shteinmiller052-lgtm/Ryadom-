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
                    action("Звонок", "phone") { model.calls.start(to: member) }
                    action("Видео", "video") { model.calls.start(to: member, video: true) }
                }
                .padding(.horizontal, 16).padding(.vertical, 14)

                VStack(spacing: 0) {
                    if let birthday = member.birthday {
                        InfoRow(icon: "gift", title: birthday.withYear, detail: birthdayNote(birthday.daysLeft()))
                    }
                    if let note = member.note, note != member.displayName { InfoRow(icon: "tag", title: "Приглашение для: \(note)", detail: "Видят только администраторы") }
                    NavigationLink { SafetyScreen(member: member) } label: {
                        InfoRow(icon: "checkmark.shield", title: "Сквозное шифрование", detail: "Сравните код безопасности при встрече")
                    }
                    if model.me?.isAdmin == true {
                        NavigationLink { DevicesScreen(member: member) } label: { InfoRow(icon: "iphone", title: "Устройства и доступ") }
                    }
                    Button { isPicking = true } label: {
                        InfoRow(icon: "camera", title: photos.image(of: member.userId) == nil ? "Выбрать фото" : "Заменить фото",
                                detail: isMine ? "Это фото выбрали вы, его видите только вы." : "Новое фото будете видеть только вы.")
                    }
                    if isMine {
                        Button { photos.choose(nil, for: member.userId) } label: { InfoRow(icon: "trash", title: "Убрать моё фото", tint: .danger) }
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
                }
                .foregroundStyle(.white)
                Spacer(minLength: 12)
                Button { isPicking = true } label: {
                    Image(systemName: "camera").font(.system(size: 19)).foregroundStyle(.white).frame(width: 44, height: 44)
                        .background(.black.opacity(0.5), in: RoundedRectangle(cornerRadius: 14, style: .continuous))
                }
                .buttonStyle(PressButton())
                .accessibilityLabel("Выбрать фото")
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
                        Button { name = me.displayName; isRenaming = true } label: { InfoRow(icon: "pencil", title: "Изменить имя", detail: "Его видят все контакты") }
                    }
                    let hasPhoto = PhotoStore.shared.image(of: me.userId) != nil
                    Button { isPicking = true } label: { InfoRow(icon: "camera", title: hasPhoto ? "Заменить фото" : "Выбрать фото", detail: "Его увидят все контакты") }
                    if hasPhoto { Button { save(nil) } label: { InfoRow(icon: "trash", title: "Убрать фото", tint: .danger) } }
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
