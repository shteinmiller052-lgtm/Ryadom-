import SwiftUI
import UserNotifications

@main
struct RyadomApp: App {
    @UIApplicationDelegateAdaptor(AppDelegate.self) private var delegate
    @Environment(\.scenePhase) private var phase

    var body: some Scene {
        WindowGroup {
            RootView()
                .modifier(PresenceReporter())
                .environment(delegate.model)
                .environment(\.locale, Locale(identifier: "ru_RU"))
                .tint(Color.link)
                .onOpenURL { delegate.model.open($0) }
                .onChange(of: phase) { _, new in
                    delegate.model.entered(new)
                    if new == .active, delegate.model.stage == .main { Task { await delegate.model.permissions.check() } }
                    delegate.callWindow?.update()
                }
        }
    }
}

final class AppDelegate: NSObject, UIApplicationDelegate, UNUserNotificationCenterDelegate {
    let model = AppModel()
    private(set) var callWindow: CallWindow?

    func application(_ app: UIApplication, didFinishLaunchingWithOptions _: [UIApplication.LaunchOptionsKey: Any]?) -> Bool {
        UNUserNotificationCenter.current().delegate = self
        // Крупный заголовок экрана: 24 вместо системных 34, с учётом размера текста в настройках iPhone.
        UINavigationBar.appearance().largeTitleTextAttributes = [.font: UIFontMetrics(forTextStyle: .title1).scaledFont(for: .systemFont(ofSize: 24, weight: .bold))]
        callWindow = CallWindow(model)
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
        if let room, let open = model.chatPath.last, open == room || model.chats.contains(where: { $0.rooms.contains(room) && $0.rooms.contains(open) }) { return [] } // этот чат и так открыт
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

/// Экран звонка в отдельном окне: он появляется поверх любых открытых листов и выше блокировки,
/// на вызов отвечают без Face ID.
@MainActor
final class CallWindow {
    private let model: AppModel
    private var window: UIWindow?

    init(_ model: AppModel) {
        self.model = model
        watch()
    }

    private func watch() {
        withObservationTracking { _ = model.calls.current } onChange: { [weak self] in
            Task { @MainActor in
                self?.update()
                self?.watch()
            }
        }
    }

    /// Вызывается и при появлении интерфейса: звонок мог поднять приложение в фоне, когда сцены ещё нет.
    func update() {
        let fade = UIAccessibility.isReduceMotionEnabled ? 0 : 0.22
        guard let call = model.calls.current else {
            guard let old = window else { return }
            window = nil
            UIView.animate(withDuration: fade) { old.alpha = 0 } completion: { _ in old.isHidden = true }
            return
        }
        guard window == nil, let scene = UIApplication.shared.connectedScenes.compactMap({ $0 as? UIWindowScene }).first else { return }
        scene.windows.forEach { $0.endEditing(true) }
        let new = UIWindow(windowScene: scene)
        new.windowLevel = .normal + 1
        new.overrideUserInterfaceStyle = .dark
        let screen = UIHostingController(rootView: CallScreen(call: call).environment(model).environment(\.locale, .russian))
        screen.view.backgroundColor = UIColor(Color.hex(0x17212B)) // без чёрной вспышки до первого кадра
        new.rootViewController = screen
        new.alpha = 0
        new.makeKeyAndVisible()
        UIView.animate(withDuration: fade) { new.alpha = 1 }
        window = new
    }
}

/// Приложение открыто и разблокировано: человек в сети.
private struct PresenceReporter: ViewModifier {
    @Environment(AppModel.self) private var model
    @Environment(\.scenePhase) private var phase
    private var isHere: Bool { phase != .background && model.stage == .main && !model.isLocked }

    func body(content: Content) -> some View {
        content.onChange(of: isHere, initial: true) { _, now in if now { model.presence.start() } else { model.presence.stop() } }
    }
}

struct RootView: View {
    @Environment(\.accessibilityReduceMotion) private var still
    @Environment(\.scenePhase) private var phase
    @Environment(AppModel.self) private var model
    @AppStorage(LookKey.theme) private var theme = Theme.light

    @ViewBuilder private var main: some View {
        #if DEBUG
        if Demo.isOn, Demo.hasDetail { Demo.detail } else { MainScreen() }
        #else
        MainScreen()
        #endif
    }

    var body: some View {
        ZStack {
            Backdrop()
            Group {
                switch model.stage {
                case .launching: Wordmark(size: 40)
                case .welcome, .rejected, .waiting, .needsRecovery, .revoked: JoinFlow()
                case .main: main
                }
            }
            .transition(.opacity)
            if model.isLocked { LockView().transition(.opacity) }
        }
        .preferredColorScheme(theme.scheme)
        .animation(still ? nil : .smooth(duration: 0.22), value: model.stage)
        .animation(still ? nil : .smooth(duration: 0.22), value: model.isLocked)
        .task(id: model.stage) { if model.stage == .main { await model.permissions.check() } }
        .task(id: model.stage == .main && phase == .active) { if model.stage == .main, phase == .active { await model.keepFresh() } }
        .fullScreenCover(isPresented: Binding(get: { model.stage == .main && !model.isLocked && (model.needsName || model.needsUsername || !model.permissions.steps.isEmpty) }, set: { _ in })) {
            Group { if model.needsName { NameScreen() } else if model.needsUsername { NavigationStack { UsernameScreen(isFirst: true) } } else { PermissionsScreen(permissions: model.permissions) } }.preferredColorScheme(theme.scheme)
        }
        .alert("Рядом", isPresented: Binding(get: { model.alert != nil || model.calls.notice != nil }, set: { if !$0 { model.alert = nil; model.calls.notice = nil; model.calls.isForbidden = false } })) {
            if model.calls.isForbidden {
                Button("Открыть настройки") { Permissions.openSettings() }
                Button("Не сейчас", role: .cancel) {}
            } else { Button("Понятно") {} }
        } message: { Text(model.alert ?? model.calls.notice ?? "") }
    }
}

/// На iPhone вкладки, на широком экране iPad слева список, справа чат.
struct MainScreen: View {
    @Environment(\.horizontalSizeClass) private var size
    @Environment(AppModel.self) private var model

    var body: some View {
        if size == .regular {
            GeometryReader { place in
                let isWide = place.size.width >= 700
                HStack(spacing: 0) {
                    MainTabs()
                        .environment(\.horizontalSizeClass, .compact) // вкладки остаются внизу, а не над списком
                        .environment(\.isWide, isWide)
                        .frame(width: isWide ? max(292, place.size.width * 0.3) : place.size.width)
                    if isWide {
                        Rectangle().fill(Color.ink.opacity(0.08)).frame(width: 1).ignoresSafeArea()
                        detail
                    }
                }
            }
        } else {
            MainTabs()
        }
    }

    private var detail: some View {
        NavigationStack {
            if let room = model.chatPath.last { ChatScreen(roomID: room).id(room) } else {
                ZStack {
                    ChatWall()
                    Text("Выберите чат").font(.callout).foregroundStyle(Color.dim)
                }
            }
        }
        .environment(\.isWide, true)
    }
}

struct MainTabs: View {
    @Environment(AppModel.self) private var model

    var body: some View {
        @Bindable var model = model
        TabView(selection: $model.tab) {
            ChatsScreen().tabItem { label("Чаты", "bubble.left") }.badge(model.unread).tag(AppModel.Tab.chats)
            ContactsScreen().tabItem { label("Контакты", "person.2") }.badge(model.pendingClaims.count).tag(AppModel.Tab.contacts)
            CallsScreen().tabItem { label("Звонки", "phone") }.tag(AppModel.Tab.calls)
            SettingsScreen().tabItem { label("Настройки", "slider.horizontal.3") }.tag(AppModel.Tab.settings)
        }
        .sensoryFeedback(.selection, trigger: model.tab)
    }

    /// Система сама заливает значки вкладок, а здесь нужны контурные.
    private func label(_ title: String, _ icon: String) -> some View {
        Label(title, systemImage: icon).environment(\.symbolVariants, .none)
    }
}

struct LockView: View {
    @Environment(AppModel.self) private var model
    var body: some View {
        ZStack {
            Backdrop()
            VStack(spacing: 28) {
                Wordmark(size: 40)
                Button("Открыть") { Task { await model.unlock() } }.buttonStyle(BigButton()).frame(maxWidth: 420)
            }.padding(32)
        }
        .task { await model.unlock() }
    }
}
