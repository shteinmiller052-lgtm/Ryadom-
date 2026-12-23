import SwiftUI
import UserNotifications

@main
struct RyadomApp: App {
    @UIApplicationDelegateAdaptor(AppDelegate.self) private var delegate
    @Environment(\.scenePhase) private var phase

    var body: some Scene {
        WindowGroup {
            RootView()
                .environment(delegate.model)
                .environment(\.locale, Locale(identifier: "ru_RU"))
                .tint(.accent)
                .onOpenURL { delegate.model.open($0) }
                .onChange(of: phase) { _, new in delegate.model.entered(new) }
        }
    }
}

final class AppDelegate: NSObject, UIApplicationDelegate, UNUserNotificationCenterDelegate {
    let model = AppModel()

    func application(_ app: UIApplication, didFinishLaunchingWithOptions _: [UIApplication.LaunchOptionsKey: Any]?) -> Bool {
        UNUserNotificationCenter.current().delegate = self
        #if !FREE_SIGNING
        app.registerForRemoteNotifications()
        #endif
        // Приложение может запуститься в фоне от звонка, когда ни одного экрана ещё нет.
        Task { await model.launch() }
        return true
    }

    func application(_: UIApplication, didRegisterForRemoteNotificationsWithDeviceToken token: Data) {
        model.received(alertToken: token.map { String(format: "%02x", $0) }.joined())
    }

    func userNotificationCenter(_: UNUserNotificationCenter, willPresent notification: UNNotification) async -> UNNotificationPresentationOptions {
        let room = notification.request.content.userInfo["room_id"] as? String
        if room != nil, model.chatPath.last == room { return [] } // этот чат и так открыт
        return [.banner, .sound, .badge]
    }

    func userNotificationCenter(_: UNUserNotificationCenter, didReceive response: UNNotificationResponse) async {
        let info = response.notification.request.content.userInfo
        switch info["kind"] as? String {
        case "message":
            if let room = info["room_id"] as? String {
                model.tab = .chats
                model.chatPath = [room]
            }
        case "missed_call": model.tab = .calls
        case "claim": model.tab = .contacts
        default: break
        }
    }
}

struct RootView: View {
    @Environment(\.accessibilityReduceMotion) private var still
    @Environment(AppModel.self) private var model

    var body: some View {
        @Bindable var model = model
        ZStack {
            Backdrop()
            Group {
                switch model.stage {
                case .launching: Wordmark(size: 44)
                case .welcome, .rejected, .waiting, .needsRecovery, .revoked: JoinFlow()
                case .main: MainTabs()
                }
            }
            .transition(still ? .opacity : .opacity.combined(with: .scale(scale: 0.98)))
            if model.isLocked { LockView().transition(.opacity) }
        }
        .animation(.smooth(duration: 0.35), value: model.stage)
        .animation(.smooth, value: model.isLocked)
        // Экран звонка выше блокировки: на вызов отвечают без Face ID.
        .fullScreenCover(isPresented: Binding(get: { model.calls.current != nil }, set: { _ in })) {
            CallScreen().environment(model)
        }
        .alert("Рядом", isPresented: Binding(get: { model.alert != nil || model.calls.notice != nil }, set: { if !$0 { model.alert = nil; model.calls.notice = nil } })) {
            Button("Понятно") {}
        } message: { Text(model.alert ?? model.calls.notice ?? "") }
    }
}

struct MainTabs: View {
    @Environment(AppModel.self) private var model

    var body: some View {
        @Bindable var model = model
        TabView(selection: $model.tab) {
            ChatsScreen().tabItem { Label("Чаты", systemImage: "bubble.left.and.bubble.right.fill") }
                .badge(model.unread).tag(AppModel.Tab.chats)
            CallsScreen().tabItem { Label("Звонки", systemImage: "phone.fill") }.tag(AppModel.Tab.calls)
            ContactsScreen().tabItem { Label("Контакты", systemImage: "person.2.fill") }
                .badge(model.pendingClaims.count).tag(AppModel.Tab.contacts)
            SettingsScreen().tabItem { Label("Настройки", systemImage: "gearshape.fill") }.tag(AppModel.Tab.settings)
        }
        .sensoryFeedback(.selection, trigger: model.tab)
    }
}

struct LockView: View {
    @Environment(AppModel.self) private var model
    var body: some View {
        ZStack {
            Backdrop()
            VStack(spacing: 28) {
                Wordmark(size: 44)
                Button("Открыть") { Task { await model.unlock() } }.buttonStyle(BigButton())
            }.padding(32)
        }
        .task { await model.unlock() }
    }
}
