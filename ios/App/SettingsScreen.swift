import RyadomCore
import RyadomMatrix
import SwiftUI
import UserNotifications

struct SettingsScreen: View {
    @Environment(AppModel.self) private var model
    @State private var isLeaving = false

    var body: some View {
        @Bindable var model = model
        NavigationStack {
            List {
                if let me = model.me {
                    HStack(spacing: 16) {
                        Avatar(name: me.displayName, id: me.userId, size: 76)
                        VStack(alignment: .leading) {
                            Text(me.displayName).font(.title2.bold())
                            Text(me.isAdmin ? "Администратор" : me.familyName).foregroundStyle(.secondary)
                        }
                    }
                }
                Section {
                    NavigationLink { NotificationCheckScreen() } label: { Label("Проверка уведомлений", systemImage: "bell.badge") }
                    NavigationLink { DevicesScreen(member: nil) } label: { Label("Мои устройства", systemImage: "iphone") }
                    NavigationLink { RecoveryKeyScreen() } label: { Label("Ключ восстановления", systemImage: "key") }
                    Toggle(isOn: $model.lockEnabled) { Label("Вход по Face ID", systemImage: "faceid") }
                }
                if model.me?.isAdmin == true {
                    Section("Участники") {
                        ForEach(model.contacts) { member in NavigationLink(member.displayName) { DevicesScreen(member: member) } }
                    }
                }
                Section { Button("Выйти на этом телефоне", role: .destructive) { isLeaving = true } } footer: {
                    Text("Рядом \(Bundle.main.infoDictionary?["CFBundleShortVersionString"] as? String ?? "") (\(Bundle.main.infoDictionary?["CFBundleVersion"] as? String ?? ""))")
                }
            }
            .font(.title3).clearList()
            .navigationTitle("Настройки")
            .confirmationDialog("Выйти?", isPresented: $isLeaving, titleVisibility: .visible) {
                Button("Выйти и удалить переписку с телефона", role: .destructive) { Task { await model.signOut() } }
            } message: { Text("Чтобы вернуться, понадобятся новое приглашение и ключ восстановления.") }
        }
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
            Section {
                ForEach(checks) { check in
                    HStack(alignment: .top, spacing: 14) {
                        Image(systemName: check.isOK ? "checkmark.circle.fill" : "exclamationmark.triangle.fill")
                            .foregroundStyle(check.isOK ? Color.accent : .orange).font(.title2)
                        VStack(alignment: .leading, spacing: 3) {
                            Text(check.id).font(.headline)
                            Text(check.detail).font(.subheadline).foregroundStyle(.secondary)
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
                    Text(last.date.formatted(date: .abbreviated, time: .standard)).font(.subheadline)
                    Text(last.text).font(.footnote.monospaced()).textSelection(.enabled)
                }
            }
            Section { Button("Открыть настройки iPhone") { if let url = URL(string: UIApplication.openNotificationSettingsURLString) { UIApplication.shared.open(url) } } }
        }
        .clearList()
        .navigationTitle("Проверка уведомлений")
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
            Section {
                ForEach(devices) { device in
                    HStack {
                        VStack(alignment: .leading) {
                            Text(device.displayName ?? "Телефон").font(.headline)
                            if let seen = device.lastSeen { Text("Был в сети \(Date(timeIntervalSince1970: Double(seen) / 1000).formatted(date: .abbreviated, time: .shortened))").font(.subheadline).foregroundStyle(.secondary) }
                        }
                        Spacer()
                        if member == nil, device.id == model.me?.deviceId { Text("Этот телефон").font(.subheadline) } else {
                            Button("Отключить", role: .destructive) { target = device }.buttonStyle(.borderless)
                        }
                    }
                }
            } footer: { Text("Отключённый телефон сразу теряет доступ. Переписка на нём удалится, когда он выйдет в сеть.") }
            if member != nil {
                Section {
                    Button("Пригласить новый телефон") { isInviting = true }
                    Button("Удалить из круга", role: .destructive) { isRemoving = true }
                }
            }
        }
        .clearList()
        .navigationTitle(member?.displayName ?? "Мои устройства")
        .task { await load() }
        .sheet(isPresented: $isInviting) { InviteSheet(member: member) }
        .confirmationDialog("Отключить этот телефон?", isPresented: Binding(get: { target != nil }, set: { if !$0 { target = nil } }), titleVisibility: .visible) {
            Button("Отключить", role: .destructive) { if let id = target?.id { act { if let member { try await $0.revokeDevice(id, of: member.userId) } else { try await $0.revokeDevice(id) } } } }
        }
        .confirmationDialog("Удалить \(member?.displayName ?? "")?", isPresented: $isRemoving, titleVisibility: .visible) {
            Button("Удалить из круга", role: .destructive) { act(thenClose: true) { if let member { try await $0.removeMember(member.userId) } } }
        } message: { Text("Человек потеряет доступ на всех телефонах. Отменить это нельзя, можно только пригласить заново.") }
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
                Text("С этим ключом новый телефон откроет старую переписку. Он хранится в Связке ключей, а если включён iCloud, перейдёт на новый iPhone сам.").font(.title3)
                if let key = model.recoveryKey {
                    Text(isShown ? key : String(repeating: "•", count: 24)).font(.title3.monospaced()).textSelection(.enabled)
                        .frame(maxWidth: .infinity, alignment: .leading).padding(18).card().privacySensitive()
                    Button(isShown ? "Скрыть" : "Показать") { isShown.toggle() }.buttonStyle(BigButton())
                    Text("Запишите ключ на бумаге и храните с документами. Никому его не пересылайте: ни администратору, ни «поддержке».").foregroundStyle(.secondary)
                } else {
                    Button(isBusy ? "Создаём…" : "Создать ключ") {
                        isBusy = true
                        Task {
                            do { try await model.makeRecoveryKey() } catch { model.alert = error.userText }
                            isBusy = false
                        }
                    }
                    .buttonStyle(BigButton()).disabled(isBusy)
                    if isBusy { Text("При слабой связи это занимает до пары минут. Экран можно закрыть.").foregroundStyle(.secondary) }
                }
            }
            .padding(24)
        }
        .background(Backdrop())
        .navigationTitle("Ключ восстановления")
    }
}
