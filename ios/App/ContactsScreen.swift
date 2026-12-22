import CoreImage.CIFilterBuiltins
import RyadomCore
import SwiftUI

/// Главный экран для старших: крупный портрет, имя и две большие кнопки.
struct ContactsScreen: View {
    @Environment(AppModel.self) private var model
    @State private var isInviting = false

    var body: some View {
        NavigationStack {
            ScrollView {
                VStack(spacing: 16) {
                    ForEach(model.pendingClaims) { ClaimCard(claim: $0) }
                    LazyVGrid(columns: [GridItem(.adaptive(minimum: 300), spacing: 16)], spacing: 16) {
                        ForEach(model.contacts) { MemberCard(member: $0) }
                    }
                    if model.contacts.isEmpty {
                        ContentUnavailableView("Пока здесь только вы", systemImage: "person.2",
                                               description: Text(model.me?.isAdmin == true ? "Пригласите первого человека." : "Администратор скоро пригласит остальных."))
                    }
                    if model.me?.isAdmin == true {
                        Button("Пригласить человека") { isInviting = true }.buttonStyle(BigButton())
                    }
                }
                .padding(16)
            }
            .background(Backdrop())
            .navigationTitle(model.me?.familyName ?? "Семья")
            .refreshable { await model.refresh() }
            .task(id: model.me?.isAdmin) {
                guard model.me?.isAdmin == true else { return }
                while !Task.isCancelled { // пока экран открыт, новые заявки появляются сами
                    try? await Task.sleep(for: .seconds(8))
                    if !Task.isCancelled { await model.refresh() }
                }
            }
            .sheet(isPresented: $isInviting) { InviteSheet() }
        }
    }
}

private struct MemberCard: View {
    @Environment(AppModel.self) private var model
    let member: Member

    var body: some View {
        VStack(spacing: 18) {
            HStack(spacing: 18) {
                Avatar(name: member.displayName, id: member.userId, size: 92)
                VStack(alignment: .leading, spacing: 4) {
                    Text(member.displayName).font(.title.weight(.semibold)).lineLimit(2).minimumScaleFactor(0.7)
                    if let birthday = member.birthday { Label(birthday.shown, systemImage: "gift").foregroundStyle(.secondary) }
                }
                Spacer(minLength: 0)
            }
            HStack(spacing: 12) {
                Button { model.calls.start(to: member) } label: { Label("Позвонить", systemImage: "phone.fill").lineLimit(1).minimumScaleFactor(0.7) }.buttonStyle(BigButton())
                Button { Task { await model.openChat(with: member) } } label: { Label("Написать", systemImage: "bubble.left.fill").lineLimit(1).minimumScaleFactor(0.7) }.buttonStyle(BigButton(quiet: true))
            }
        }
        .padding(18).card()
    }
}

private struct ClaimCard: View {
    @Environment(AppModel.self) private var model
    let claim: PendingClaim

    var body: some View {
        VStack(alignment: .leading, spacing: 14) {
            Text(claim.newDevice ? "\(claim.displayName) входит с нового телефона" : "\(claim.displayName) просит разрешения войти").font(.title2.bold())
            Text("Позвоните этому человеку. На его экране должны быть те же цифры:")
            Text(claim.pairingCode).font(.system(size: 44, weight: .bold, design: .rounded).monospacedDigit()).frame(maxWidth: .infinity)
            Text("\(claim.deviceModel), \(Date(timeIntervalSince1970: Double(claim.createdAt)).formatted(date: .omitted, time: .shortened)), адрес \(claim.ip)")
                .font(.footnote).foregroundStyle(.secondary)
            HStack(spacing: 12) {
                Button("Впустить") { Task { await model.decide(claim, approve: true) } }.buttonStyle(BigButton())
                Button("Отклонить") { Task { await model.decide(claim, approve: false) } }.buttonStyle(BigButton(quiet: true))
            }
        }
        .padding(18).card()
        .overlay(RoundedRectangle(cornerRadius: 26, style: .continuous).stroke(.accent, lineWidth: 2))
    }
}

struct InviteSheet: View {
    @Environment(AppModel.self) private var model
    @Environment(\.dismiss) private var dismiss
    /// Заполнен, если приглашается новый телефон того, кто уже в семье.
    var member: Member?
    @State private var name = ""
    @State private var invite: NewInvite?
    @State private var error: String?
    @State private var isBusy = false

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
            Text("\(member.displayName) сможет войти с нового телефона. Старый продолжит работать, пока вы его не отключите.").font(.title3)
        } else {
            Text("Каждое приглашение только для одного человека. Как его называть в семье?").font(.title3)
            TextField("Например, бабушка Нина", text: $name).font(.title2).padding(18).card()
        }
        if let error { Text(error).foregroundStyle(Color.callEnd) }
        Button(isBusy ? "Создаём…" : "Создать приглашение") {
            isBusy = true
            Task {
                do {
                    let (_, gate) = try await model.connect()
                    if let member { invite = try await gate.createDeviceInvite(userID: member.userId) } else { invite = try await gate.createInvite(name: name) }
                } catch { self.error = error.localizedDescription }
                isBusy = false
            }
        }
        .buttonStyle(BigButton()).disabled(isBusy || (member == nil && name.trimmingCharacters(in: .whitespaces).isEmpty))
    }

    @ViewBuilder private func ready(_ invite: NewInvite) -> some View {
        Text("1. Отправьте ссылку").font(.title2.bold())
        if let qr = Self.qr(invite.link) {
            Image(uiImage: qr).interpolation(.none).resizable().scaledToFit().frame(maxWidth: 220).padding(14).background(.white, in: RoundedRectangle(cornerRadius: 20))
                .frame(maxWidth: .infinity).accessibilityLabel("QR-код приглашения")
        }
        ShareLink(item: invite.link) { Text("Отправить ссылку") }.buttonStyle(BigButton())
        Text("2. Код назовите голосом").font(.title2.bold())
        Text(invite.code).font(.system(size: 52, weight: .bold, design: .rounded).monospacedDigit()).frame(maxWidth: .infinity)
        Text("Не пишите код рядом со ссылкой: по отдельности они бесполезны для посторонних. Приглашение сработает один раз и действует 48 часов. Потом вы увидите заявку и решите, впустить ли человека.").foregroundStyle(.secondary)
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
        return date.formatted(.dateTime.day().month(.wide).locale(Locale(identifier: "ru_RU")))
    }
}
