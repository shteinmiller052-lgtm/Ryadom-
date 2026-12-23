import CoreImage.CIFilterBuiltins
import RyadomCore
import SwiftUI

struct ContactsScreen: View {
    @Environment(AppModel.self) private var model
    @State private var isInviting = false
    @State private var search = ""
    @State private var path: [Member] = []

    private var isAdmin: Bool { model.me?.isAdmin == true }
    private var people: [Member] {
        model.contacts.filter { search.isEmpty || $0.displayName.localizedCaseInsensitiveContains(search) }
            .sorted { $0.displayName.localizedStandardCompare($1.displayName) == .orderedAscending }
    }
    private var letters: [(letter: String, people: [Member])] {
        Dictionary(grouping: people) { $0.displayName.first.map { $0.isLetter ? $0.uppercased() : "#" } ?? "#" }
            .map { (letter: $0.key, people: $0.value) }
            .sorted { $0.letter.localizedStandardCompare($1.letter) == .orderedAscending }
    }
    private var soon: [(member: Member, days: Int)] {
        model.contacts.compactMap { member in member.birthday.map { (member: member, days: $0.daysLeft()) } }
            .filter { $0.days <= 30 }.sorted { $0.days < $1.days }
    }

    var body: some View {
        NavigationStack(path: $path) {
            List {
                ForEach(model.pendingClaims) { ClaimCard(claim: $0).padding(.horizontal, 8).padding(.vertical, 6).plainRow() }
                if isAdmin, search.isEmpty {
                    Button { isInviting = true } label: { InfoRow(icon: "qrcode", title: "Пригласить человека", detail: "Личная ссылка или QR-код") }
                        .buttonStyle(RowButton()).plainRow()
                }
                if search.isEmpty, !soon.isEmpty {
                    header("Скоро день рождения")
                    ForEach(soon, id: \.member.id) { item in ContactRow(member: item.member, note: Birthday.left(item.days)) { path = [item.member] } }
                }
                ForEach(letters, id: \.letter) { group in
                    header(group.letter)
                    ForEach(group.people) { member in ContactRow(member: member) { path = [member] } }
                }
            }
            .listStyle(.plain).clearList()
            .environment(\.defaultMinListRowHeight, 0)
            .overlay {
                if model.contacts.isEmpty, model.pendingClaims.isEmpty {
                    ContentUnavailableView {
                        Label("Пока здесь только вы", systemImage: "person.2").symbolVariant(.none)
                    } description: { Text(isAdmin ? "Пригласите первого человека." : "Администратор скоро пригласит остальных.") }
                } else if !search.isEmpty, people.isEmpty { ContentUnavailableView.search(text: search) }
            }
            .navigationTitle("Контакты").toolbarTitleDisplayMode(.inlineLarge)
            .toolbar {
                if isAdmin {
                    ToolbarItem(placement: .topBarTrailing) { Button { isInviting = true } label: { Label("Пригласить человека", systemImage: "plus") } }
                }
            }
            .searchable(text: $search, placement: .navigationBarDrawer(displayMode: .always), prompt: "Найти контакт")
            .refreshable { await model.refresh() }
            .navigationDestination(for: Member.self) { ProfileScreen(member: $0) }
            .task(id: isAdmin) {
                guard isAdmin else { return }
                while !Task.isCancelled { // пока экран открыт, новые заявки появляются сами
                    try? await Task.sleep(for: .seconds(8))
                    if !Task.isCancelled { await model.refresh() }
                }
            }
            .sheet(isPresented: $isInviting) { InviteSheet() }
        }
    }

    private func header(_ text: String) -> some View { SectionTitle(text).padding(.horizontal, 10).padding(.top, 16).padding(.bottom, 4).plainRow() }
}

private struct ContactRow: View {
    @Environment(AppModel.self) private var model
    let member: Member
    var note: String?
    let open: () -> Void

    var body: some View {
        HStack(spacing: 0) {
            Button(action: open) {
                HStack(spacing: 12) {
                    Avatar(name: member.displayName, id: member.userId, size: 42)
                    VStack(alignment: .leading, spacing: 2) {
                        Text(member.displayName).font(.callout.weight(.semibold)).foregroundStyle(Color.ink).lineLimit(1)
                        if let birthday = member.birthday { Text(birthday.shown).font(.subheadline).foregroundStyle(Color.dim) }
                    }
                    Spacer(minLength: 6)
                    if let note { Text(note).font(.footnote).foregroundStyle(Color.dim) }
                }
                .padding(.vertical, 8)
            }
            .buttonStyle(RowButton())
            if note == nil {
                Button { model.calls.start(to: member) } label: {
                    Image(systemName: "phone").font(.system(size: 19)).foregroundStyle(Color.link).frame(width: 48, height: 48).contentShape(Rectangle())
                }
                .buttonStyle(PressButton())
                .accessibilityLabel("Позвонить: \(member.displayName)")
            }
        }
        .plainRow()
    }
}

private struct ClaimCard: View {
    @Environment(AppModel.self) private var model
    let claim: PendingClaim

    var body: some View {
        VStack(alignment: .leading, spacing: 14) {
            Text(claim.newDevice ? "\(claim.name) входит с нового телефона" : "\(claim.name) просит разрешения войти").font(.headline)
            if let note = claim.note, !note.isEmpty { Label("Приглашение для: \(note)", systemImage: "tag").font(.subheadline) }
            Text("Позвоните этому человеку. На его экране должны быть те же цифры:").font(.subheadline)
            Text(claim.pairingCode).font(.system(size: 40, weight: .bold).monospacedDigit()).frame(maxWidth: .infinity)
            Text("\(claim.deviceModel), \(Date(timeIntervalSince1970: Double(claim.createdAt)).formatted(.dateTime.hour().minute().locale(.russian))), адрес \(claim.ip)")
                .font(.footnote).foregroundStyle(Color.dim)
            HStack(spacing: 12) {
                Button("Впустить") { Task { await model.decide(claim, approve: true) } }.buttonStyle(BigButton())
                Button("Отклонить") { Task { await model.decide(claim, approve: false) } }.buttonStyle(BigButton(quiet: true))
            }
        }
        .foregroundStyle(Color.ink)
        .padding(16).card()
        .overlay(RoundedRectangle(cornerRadius: 16, style: .continuous).stroke(Color.accent, lineWidth: 1.5))
    }
}

struct InviteSheet: View {
    @Environment(AppModel.self) private var model
    @Environment(\.dismiss) private var dismiss
    /// Заполнен, если приглашается новый телефон того, кто уже есть в контактах.
    var member: Member?
    @State private var note = ""
    @State private var invite: NewInvite?
    @State private var error: String?
    @State private var isBusy = false
    /// Нового человека впускают ссылка и код. Новый телефон ждёт решения, а прежний сервер ждёт его всегда.
    private var isImmediate: Bool { member == nil && model.me?.canRename == true }
    private var isMe: Bool { member != nil && member?.userId == model.me?.userId }

    var body: some View {
        NavigationStack {
            ScrollView {
                VStack(alignment: .leading, spacing: 22) {
                    if let invite { ready(invite) } else { form }
                }
                .padding(24)
            }
            .background(Backdrop())
            .navigationTitle(member == nil ? "Приглашение" : "Новый телефон")
            .navigationBarTitleDisplayMode(.inline)
            .toolbar { ToolbarItem(placement: .cancellationAction) { Button("Закрыть") { dismiss() } } }
        }
        .interactiveDismissDisabled(invite != nil) // код показывается один раз
    }

    @ViewBuilder private var form: some View {
        if let member {
            Text(isMe ? "Вы сможете войти ещё с одного телефона. Этот продолжит работать, переписка и звонки будут на обоих."
                : "\(member.displayName) сможет войти с нового телефона. Старый продолжит работать, пока вы его не отключите.").font(.body)
        } else {
            Text("Для кого приглашение?").font(.title3.bold())
            Text("Пометка только для вас: вы увидите её в профиле человека. Имя он выберет сам.").font(.body)
            TextField("Например, сосед Коля", text: $note).font(.body).padding(16).card()
        }
        if let error { Text(error).foregroundStyle(Color.danger) }
        Button(isBusy ? "Создаём…" : "Создать приглашение") {
            isBusy = true
            Task {
                do {
                    let (_, gate) = try await model.connect()
                    if let member { invite = try await gate.createDeviceInvite(userID: member.userId) } else { invite = try await gate.createInvite(note: note) }
                } catch { self.error = error.userText }
                isBusy = false
            }
        }
        .buttonStyle(BigButton()).disabled(isBusy)
    }

    @ViewBuilder private func ready(_ invite: NewInvite) -> some View {
        Text("1. Отправьте ссылку").font(.title3.bold())
        if let qr = Self.qr(invite.link) {
            Image(uiImage: qr).interpolation(.none).resizable().scaledToFit().frame(maxWidth: 220).padding(14).background(.white, in: RoundedRectangle(cornerRadius: 20))
                .frame(maxWidth: .infinity).accessibilityLabel("QR-код приглашения")
        }
        ShareLink(item: invite.link) { Text("Отправить ссылку") }.buttonStyle(BigButton())
        Text("2. Код назовите голосом").font(.title3.bold())
        Text(invite.code).font(.system(size: 52, weight: .bold, design: .default).monospacedDigit()).frame(maxWidth: .infinity)
        Text("Не пишите код рядом со ссылкой: по отдельности они бесполезны для посторонних. Приглашение сработает один раз и действует 48 часов. " + (isImmediate ? "Как только человек введёт код, он сразу войдёт." : "Потом вы увидите заявку и решите, впустить ли человека.")).foregroundStyle(Color.dim)
        if member != nil {
            Text("3. Ключ восстановления").font(.title3.bold())
            Text("Новый телефон спросит его, чтобы открыть старую переписку. Ключ показан на \(isMe ? "этом" : "прежнем") телефоне: Настройки, «Ключ восстановления».").font(.body)
        }
    }

    static func qr(_ text: String) -> UIImage? {
        let filter = CIFilter.qrCodeGenerator()
        filter.message = Data(text.utf8)
        guard let image = filter.outputImage, let cg = CIContext().createCGImage(image, from: image.extent) else { return nil }
        return UIImage(cgImage: cg)
    }
}

extension Birthday {
    var shown: String {
        let date = DateComponents(calendar: .current, year: 2000, month: month, day: day).date ?? .now
        return date.formatted(.dateTime.day().month(.wide).locale(.russian))
    }

    var withYear: String { year.map { "\(shown) \($0) г." } ?? shown }

    static func left(_ days: Int) -> String {
        switch days {
        case 0: return "сегодня"
        case 1: return "завтра"
        default:
            let word = (11 ... 14).contains(days % 100) ? "дней" : days % 10 == 1 ? "день" : (2 ... 4).contains(days % 10) ? "дня" : "дней"
            return "через \(days) \(word)"
        }
    }
}
