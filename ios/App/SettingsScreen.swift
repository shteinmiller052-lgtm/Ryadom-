import RyadomCore
import RyadomMatrix
import SwiftUI
import UserNotifications

struct SettingsScreen: View {
    @Environment(AppModel.self) private var model
    @AppStorage(LookKey.theme) private var theme = Theme.light
    @State private var isLeaving = false

    var body: some View {
        @Bindable var model = model
        NavigationStack {
            ScrollView {
                VStack(spacing: 0) {
                    if let me = model.me {
                        NavigationLink { MyProfileScreen() } label: {
                            HStack(spacing: 12) {
                                Avatar(name: me.displayName, id: me.userId)
                                VStack(alignment: .leading, spacing: 2) {
                                    Text(me.displayName).font(.callout.weight(.semibold)).foregroundStyle(Color.ink)
                                    Text(me.username.flatMap { $0.isEmpty ? nil : "@" + $0 } ?? "Фото и день рождения").font(.subheadline).foregroundStyle(Color.dim)
                                }
                                Spacer(minLength: 0)
                            }
                            .padding(.vertical, 10)
                        }
                    }
                    if model.me?.isAdmin == true, model.me?.canInvite == true {
                        NavigationLink { EveryoneScreen() } label: { InfoRow(icon: "person.3", title: "Все участники") }
                    }
                    NavigationLink { NotificationCheckScreen() } label: { InfoRow(icon: "bell", title: "Уведомления") }
                    NavigationLink { AppearanceScreen() } label: { InfoRow(icon: "paintpalette", title: "Оформление", value: theme.title) }
                    NavigationLink { DevicesScreen(member: nil) } label: { InfoRow(icon: "iphone", title: "Мои устройства") }
                    NavigationLink { RecoveryKeyScreen() } label: { InfoRow(icon: "key", title: "Ключ восстановления") }
                    if !model.blocked.isEmpty {
                        NavigationLink { BlockedScreen() } label: { InfoRow(icon: "hand.raised", title: "Заблокированные", value: "\(model.blocked.count)") }
                    }
                    Toggle(isOn: $model.lockEnabled) { InfoRow(icon: "faceid", title: "Вход по Face ID") }.tint(Color.accent).padding(.horizontal, 8)
                }
                .buttonStyle(RowButton())
                .padding(.horizontal, 12)
                Rectangle().fill(Color.wall).frame(height: 8).padding(.vertical, 8)
                VStack(spacing: 0) {
                    NavigationLink { AboutScreen() } label: { InfoRow(icon: "info.circle", title: "О приложении") }
                    Button { isLeaving = true } label: { InfoRow(icon: "rectangle.portrait.and.arrow.right", title: "Выйти на этом телефоне", tint: .danger) }
                }
                .buttonStyle(RowButton())
                .padding(.horizontal, 12)
                Text("Рядом \(AppInfo.version)")
                    .font(.footnote).foregroundStyle(Color.dim).padding(16)
            }
            .background(Backdrop())
            .navigationTitle("Настройки").toolbarTitleDisplayMode(.inlineLarge)
            .confirmationDialog("Выйти?", isPresented: $isLeaving, titleVisibility: .visible) {
                Button("Выйти и удалить переписку с телефона", role: .destructive) { Task { await model.signOut() } }
            } message: { Text("Чтобы вернуться, понадобятся новое приглашение и ключ восстановления. Фото и файлы, сохранённые только на этом телефоне, вернуть не получится.") }
        }
    }
}

private struct BlockedScreen: View {
    @Environment(AppModel.self) private var model

    var body: some View {
        List {
            ForEach(model.blocked.sorted { model.name(of: $0) < model.name(of: $1) }, id: \.self) { user in
                HStack(spacing: 12) {
                    Avatar(name: model.name(of: user), id: user, size: 42)
                    Text(model.name(of: user)).font(.callout.weight(.semibold)).foregroundStyle(Color.ink).lineLimit(1)
                    Spacer(minLength: 6)
                    Button("Разблокировать") { Task { await model.setBlocked(user, false) } }
                        .font(.subheadline.weight(.semibold)).foregroundStyle(Color.link).buttonStyle(.plain).frame(minHeight: 44)
                }
                .listRowBackground(Color.clear)
            }
        }
        .listStyle(.plain).clearList()
        .overlay { if model.blocked.isEmpty { ContentUnavailableView("Никто не заблокирован", systemImage: "hand.raised") } }
        .navigationTitle("Заблокированные").navigationBarTitleDisplayMode(.inline)
    }
}

struct AppearanceScreen: View {
    @AppStorage(LookKey.theme) private var theme = Theme.light
    @AppStorage(LookKey.textSize) private var textSize = 16.0
    @AppStorage(LookKey.pattern) private var pattern = true
    @ScaledMetric(relativeTo: .callout) private var systemScale = 1.0

    var body: some View {
        ScrollView {
            VStack(alignment: .leading, spacing: 14) {
                SectionTitle("Тема")
                Picker("Тема", selection: $theme) { ForEach(Theme.allCases) { Text($0.title).tag($0) } }
                    .pickerStyle(.segmented).labelsHidden()
                SectionTitle("Размер текста в чате").padding(.top, 10)
                HStack(spacing: 14) {
                    Text("А").font(.system(size: 14))
                    Slider(value: $textSize, in: 14 ... 24, step: 1) { Text("Размер текста") }.tint(Color.accent)
                    Text("А").font(.system(size: 24))
                }
                .foregroundStyle(Color.ink)
                VStack(spacing: 6) {
                    sample("Так будут выглядеть сообщения", isOwn: false)
                    sample("Отлично, всё видно", isOwn: true)
                }
                .padding(14)
                .background { ChatWall().clipShape(RoundedRectangle(cornerRadius: 20, style: .continuous)) }
                .clipShape(RoundedRectangle(cornerRadius: 20, style: .continuous))
                Toggle("Рисунок на фоне чата", isOn: $pattern).font(.callout).foregroundStyle(Color.ink).tint(Color.accent).frame(minHeight: 44)
            }
            .padding(20)
        }
        .background(Backdrop())
        .navigationTitle("Оформление").navigationBarTitleDisplayMode(.inline)
    }

    private func sample(_ text: String, isOwn: Bool) -> some View {
        Text(text).font(.system(size: textSize * systemScale)).foregroundStyle(Color.ink)
            .padding(.horizontal, 12).padding(.vertical, 8)
            .background(isOwn ? Color.bubbleOwn : .bubbleOther, in: RoundedRectangle(cornerRadius: 18, style: .continuous))
            .frame(maxWidth: .infinity, alignment: isOwn ? .trailing : .leading)
    }
}

struct NotificationCheckScreen: View {
    @Environment(AppModel.self) private var model
    @State private var checks: [Check] = []
    @State private var testResult: String?
    @State private var isBusy = false

    struct Check: Identifiable {
        let id: String
        let isOK: Bool
        let detail: String
    }

    var body: some View {
        List {
            Group {
                Section {
                    ForEach(checks) { check in
                        HStack(alignment: .top, spacing: 14) {
                            Image(systemName: check.isOK ? "checkmark.circle" : "exclamationmark.triangle")
                                .foregroundStyle(check.isOK ? Color.accent : .orange).font(.title2)
                            VStack(alignment: .leading, spacing: 3) {
                                Text(check.id).font(.headline)
                                Text(check.detail).font(.subheadline).foregroundStyle(Color.dim)
                            }
                        }
                        .accessibilityElement(children: .combine)
                    }
                }
                if AppInfo.supportsPush {
                    Section {
                        Button("Прислать пробное уведомление") {
                            isBusy = true
                            Task {
                                do {
                                    let (_, gate) = try await model.connect()
                                    try await gate.sendTestPush()
                                    testResult = "Отправлено. Уведомление должно появиться в течение нескольких секунд. Заблокируйте телефон и повторите, чтобы проверить звук."
                                } catch { testResult = error.userText }
                                isBusy = false
                            }
                        }
                        .disabled(isBusy)
                        if let testResult { Text(testResult).font(.subheadline) }
                    }
                }
                if let last = ErrorLog.last {
                    Section("Последняя ошибка") {
                        Text(last.date.formatted(Date.FormatStyle(date: .abbreviated, time: .standard, locale: .russian))).font(.subheadline)
                        Text(last.text).font(.footnote.monospaced()).textSelection(.enabled)
                    }
                }
                Section { Button("Открыть настройки iPhone") { if let url = URL(string: UIApplication.openNotificationSettingsURLString) { UIApplication.shared.open(url) } } }
            }
            .listRowBackground(Color.field)
        }
        .clearList()
        .navigationTitle("Уведомления").navigationBarTitleDisplayMode(.inline)
        .refreshable { await run() }
        .task { await run() }
    }

    private func run() async {
        var list: [Check] = []
        let settings = await UNUserNotificationCenter.current().notificationSettings()
        let allowed = settings.authorizationStatus == .authorized
        list.append(.init(id: "Разрешение на уведомления", isOK: allowed, detail: allowed ? "Включены" : "Выключены. Включите их в настройках iPhone."))
        list.append(.init(id: "Звук", isOK: settings.soundSetting == .enabled, detail: settings.soundSetting == .enabled ? "Включён" : "Выключен для этого приложения"))
        list.append(.init(id: "На заблокированном экране", isOK: settings.lockScreenSetting == .enabled, detail: settings.lockScreenSetting == .enabled ? "Показываются" : "Не показываются"))
        do {
            let (_, gate) = try await model.connect()
            let push = try await gate.isHealthy()
            list.append(.init(id: "Связь с сервером", isOK: true, detail: "Есть"))
            list.append(.init(id: "Отправка через Apple", isOK: push, detail: push ? "Настроена" : "На сервере ещё нет ключа APNs"))
        } catch { list.append(.init(id: "Связь с сервером", isOK: false, detail: error.userText)) }
        if AppInfo.supportsPush {
            list.append(.init(id: "Адрес для сообщений", isOK: model.hasAlertToken, detail: model.hasAlertToken ? "Получен от Apple" : "Apple ещё не выдала адрес. Проверьте интернет."))
            list.append(.init(id: "Адрес для звонков", isOK: model.calls.hasVoIPToken, detail: model.calls.hasVoIPToken ? "Получен от Apple" : "Apple ещё не выдала адрес. Проверьте интернет."))
        } else {
            list.append(.init(id: "Пробная сборка", isOK: false, detail: "Бесплатная подпись не даёт push. Сообщения и звонки приходят, только пока приложение открыто."))
        }
        checks = list
    }
}

/// Удаление человека. Тех, кого он пригласил, сервер не трогает: там могут быть родные, поэтому выбирает администратор.
struct RemoveSheet: View {
    @Environment(AppModel.self) private var model
    @Environment(\.dismiss) private var dismiss
    let member: Member
    let done: () -> Void
    @State private var invited: [Member]?
    @State private var chosen: Set<String> = []
    @State private var people: [Member] = []
    @State private var isBusy = false
    @State private var error: String?

    var body: some View {
        NavigationStack {
            List {
                Group {
                    Section {
                        Text("\(member.displayName) потеряет доступ на всех телефонах. Отменить это нельзя, можно только пригласить заново.")
                    }
                    if let invited, !invited.isEmpty {
                        Section {
                            ForEach(invited) { person in
                                Button { chosen.formSymmetricDifference([person.userId]) } label: {
                                    HStack(spacing: 12) {
                                        Image(systemName: chosen.contains(person.userId) ? "checkmark.circle.fill" : "circle").font(.title3).foregroundStyle(chosen.contains(person.userId) ? Color.danger : .dim)
                                        VStack(alignment: .leading, spacing: 0) {
                                            Text(person.displayName).foregroundStyle(Color.ink)
                                            if person.invitedBy != member.userId, let host = people.first(where: { $0.userId == person.invitedBy }) { Text("от: \(host.displayName)").font(.footnote).foregroundStyle(Color.dim) }
                                        }
                                        Spacer(minLength: 0)
                                    }
                                    .contentShape(Rectangle())
                                }
                                .accessibilityAddTraits(chosen.contains(person.userId) ? .isSelected : [])
                            }
                        } header: { Text("Пришли по приглашению") } footer: { Text("Они останутся в круге, если их не отметить.") }
                    } else if invited == nil, error == nil { ProgressView() }
                    Section {
                        Button(chosen.isEmpty ? "Удалить из круга" : "Удалить вместе с отмеченными: \(chosen.count)", role: .destructive, action: remove).disabled(isBusy || invited == nil)
                    } footer: { if let error { Text(error).foregroundStyle(Color.danger) } }
                }
                .listRowBackground(Color.field)
            }
            .clearList()
            .navigationTitle("Удалить \(member.displayName)?").navigationBarTitleDisplayMode(.inline)
            .toolbar { ToolbarItem(placement: .cancellationAction) { Button("Отмена") { dismiss() }.disabled(isBusy) } }
        }
        .interactiveDismissDisabled(isBusy)
        .task { await load() }
    }

    private func load() async {
        #if DEBUG
        if Demo.isOn { people = Demo.members; invited = Array(Demo.members.suffix(3)); chosen = [Demo.members[4].userId]; return }
        #endif
        do {
            people = try await model.connect().1.everyone()
            invited = Member.invited(by: member.userId, among: people).filter { $0.userId != model.me?.userId }
            error = nil
        } catch { self.error = error.userText }
    }

    private func remove() {
        isBusy = true
        Task {
            defer { isBusy = false }
            do {
                let gate = try await model.connect().1
                // Сначала приглашённые: если связь оборвётся, сам человек останется в списке и удаление можно повторить.
                for person in invited ?? [] where chosen.contains(person.userId) {
                    try await gate.removeMember(person.userId)
                    chosen.remove(person.userId)
                    invited?.removeAll { $0.userId == person.userId }
                }
                try await gate.removeMember(member.userId)
                await model.refresh()
                dismiss()
                done()
            } catch { self.error = error.userText }
        }
    }
}

struct DevicesScreen: View {
    @Environment(AppModel.self) private var model
    @Environment(\.dismiss) private var dismiss
    let member: Member?
    @State private var devices: [FamilyDevice] = []
    @State private var target: FamilyDevice?
    @State private var isRemoving = false
    @State private var isInviting = false

    var body: some View {
        List {
            Group {
                Section {
                    ForEach(devices) { device in
                        HStack {
                            VStack(alignment: .leading) {
                                Text(device.displayName ?? "Телефон").font(.headline)
                                if let seen = device.lastSeen { Text("Был в сети \(Date(timeIntervalSince1970: Double(seen) / 1000).formatted(Date.FormatStyle(date: .abbreviated, time: .shortened, locale: .russian)))").font(.subheadline).foregroundStyle(Color.dim) }
                            }
                            Spacer()
                            if member == nil, device.id == model.me?.deviceId { Text("Этот телефон").font(.subheadline) } else {
                                Button("Отключить", role: .destructive) { target = device }.buttonStyle(.borderless)
                            }
                        }
                    }
                } footer: { Text("Отключённый телефон сразу теряет доступ. Переписка на нём удалится, когда он выйдет в сеть.") }
                if member == nil {
                    Section {
                        if model.me?.isAdmin == true { Button("Добавить ещё один телефон") { isInviting = true } }
                    } footer: {
                        Text((model.me?.isAdmin == true ? "" : "Чтобы войти ещё с одного телефона, попросите администратора прислать приглашение для него. ")
                            + "Старые фото и файлы на новый телефон не попадут, они хранятся на прежнем.")
                    }
                } else {
                    Section {
                        Button("Пригласить новый телефон") { isInviting = true }
                        Button("Удалить из круга", role: .destructive) { isRemoving = true }
                    }
                }
            }
            .listRowBackground(Color.field)
        }
        .clearList()
        .navigationTitle(member?.displayName ?? "Мои устройства").navigationBarTitleDisplayMode(.inline)
        .task { await load() }
        .sheet(isPresented: $isInviting) { InviteSheet(member: member ?? model.members.first { $0.userId == model.me?.userId }) }
        .confirmationDialog("Отключить этот телефон?", isPresented: Binding(get: { target != nil }, set: { if !$0 { target = nil } }), titleVisibility: .visible) {
            Button("Отключить", role: .destructive) { if let id = target?.id { act { if let member { try await $0.revokeDevice(id, of: member.userId) } else { try await $0.revokeDevice(id) } } } }
        }
        .sheet(isPresented: $isRemoving) { if let member { RemoveSheet(member: member) { dismiss() } } }
    }

    private func load() async {
        do {
            let (_, gate) = try await model.connect()
            if let member { devices = try await gate.devices(of: member.userId) } else { devices = try await gate.devices() }
        } catch { model.alert = error.userText }
    }

    private func act(thenClose: Bool = false, _ work: @escaping (GateClient) async throws -> Void) {
        Task {
            do {
                let (_, gate) = try await model.connect()
                try await work(gate)
            } catch { model.alert = error.userText }
            await model.refresh()
            if thenClose { dismiss() } else { await load() }
        }
    }
}

struct RecoveryKeyScreen: View {
    @Environment(AppModel.self) private var model
    @State private var isShown = false
    @State private var isBusy = false

    var body: some View {
        ScrollView {
            VStack(alignment: .leading, spacing: 20) {
                Text("С этим ключом новый телефон откроет старую переписку. Он хранится в Связке ключей, а если включён iCloud, перейдёт на новый iPhone сам.").font(.body)
                if let key = model.recoveryKey {
                    Text(isShown ? key : String(repeating: "•", count: 24)).font(.body.monospaced()).textSelection(.enabled)
                        .frame(maxWidth: .infinity, alignment: .leading).padding(18).card().privacySensitive()
                    Button(isShown ? "Скрыть" : "Показать") { isShown.toggle() }.buttonStyle(BigButton())
                    Text("Запишите ключ на бумаге и храните с документами. Никому его не пересылайте: ни администратору, ни «поддержке».").foregroundStyle(Color.dim)
                } else {
                    Button(isBusy ? "Создаём…" : "Создать ключ") {
                        isBusy = true
                        Task {
                            do { try await model.makeRecoveryKey() } catch { model.alert = error.userText }
                            isBusy = false
                        }
                    }
                    .buttonStyle(BigButton()).disabled(isBusy)
                    if isBusy { Text("При слабой связи это занимает до пары минут. Экран можно закрыть.").foregroundStyle(Color.dim) }
                }
            }
            .padding(24)
        }
        .background(Backdrop())
        .navigationTitle("Ключ восстановления").navigationBarTitleDisplayMode(.inline)
    }
}
