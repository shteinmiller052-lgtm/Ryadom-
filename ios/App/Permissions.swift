import AVFoundation
import Observation
import SwiftUI
import UserNotifications

/// Приложение само по очереди просит всё, что ему нужно, чтобы никому не пришлось искать это в настройках.
@MainActor @Observable
final class Permissions {
    enum Kind: String, CaseIterable {
        case notifications, microphone, camera

        var icon: String {
            switch self {
            case .notifications: "bell"
            case .microphone: "mic"
            case .camera: "video"
            }
        }
        var title: String {
            switch self {
            case .notifications: "Уведомления"
            case .microphone: "Микрофон"
            case .camera: "Камера"
            }
        }
        var reason: String {
            switch self {
            // Без push сборка может показать только число на значке, поэтому большего не обещаем.
            case .notifications: AppInfo.supportsPush ? "Чтобы вы не пропустили сообщение или звонок." : "Чтобы на значке «Рядом» было видно, сколько сообщений вас ждёт."
            case .microphone: "Чтобы вас было слышно в звонках и голосовых сообщениях."
            case .camera: "Чтобы вас видели в видеозвонке и чтобы снимать фото прямо в чате."
            }
        }
    }

    enum Status { case granted, unasked, denied }
    struct Step: Equatable {
        let kind: Kind
        /// Раньше человек отказал: iOS больше не спросит, помогут только настройки.
        let isDenied: Bool
    }

    /// Что ещё предстоит спросить, по порядку.
    private(set) var steps: [Step] = []
    private(set) var total = 0
    private(set) var isAsking = false

    private static let key = "permissions-offered"
    /// Что человек уже видел: второй раз приложение само об этом не напоминает.
    private var offered: Set<String> {
        get { Set(UserDefaults.standard.stringArray(forKey: Self.key) ?? []) }
        set { UserDefaults.standard.set(newValue.sorted(), forKey: Self.key) }
    }

    static func status(_ kind: Kind) async -> Status {
        switch kind {
        case .notifications:
            switch await UNUserNotificationCenter.current().notificationSettings().authorizationStatus {
            case .notDetermined: .unasked
            case .denied: .denied
            default: .granted
            }
        case .microphone:
            switch AVAudioApplication.shared.recordPermission {
            case .undetermined: .unasked
            case .denied: .denied
            default: .granted
            }
        case .camera:
            switch AVCaptureDevice.authorizationStatus(for: .video) {
            case .notDetermined: .unasked
            case .denied: .denied
            default: .granted // .restricted: запрет родителей или работодателя, просить бесполезно
            }
        }
    }

    /// Вызывается после входа и при каждом возвращении в приложение, например из настроек.
    func check() async {
        #if DEBUG
        if Demo.isOn, Demo.screen != "permissions" { return }
        #endif
        guard !isAsking else { return }
        var found: [Step] = []
        for kind in Kind.allCases {
            let status = await Self.status(kind)
            if status != .granted, !offered.contains(kind.rawValue) { found.append(Step(kind: kind, isDenied: status == .denied)) }
        }
        guard !isAsking else { return }
        if steps.isEmpty { total = found.count } else { total = max(total, found.count) }
        steps = found
    }

    func ask(_ kind: Kind) async {
        guard !isAsking else { return }
        isAsking = true
        switch kind {
        case .notifications: _ = try? await UNUserNotificationCenter.current().requestAuthorization(options: [.alert, .sound, .badge])
        case .microphone: _ = await AVAudioApplication.requestRecordPermission()
        case .camera: _ = await AVCaptureDevice.requestAccess(for: .video)
        }
        isAsking = false
        skip(kind)
    }

    func skip(_ kind: Kind) {
        offered.insert(kind.rawValue)
        steps.removeAll { $0.kind == kind }
    }

    /// Страница «Рядом» в настройках, а не весь их список.
    static func openSettings() {
        if let url = URL(string: UIApplication.openSettingsURLString) { UIApplication.shared.open(url) }
    }
}

struct PermissionsScreen: View {
    @Environment(\.accessibilityReduceMotion) private var still
    let permissions: Permissions

    var body: some View {
        ZStack {
            Backdrop()
            if let step = permissions.steps.first {
                page(step).id(step.kind)
                    .transition(still ? .opacity : .asymmetric(insertion: .move(edge: .trailing).combined(with: .opacity), removal: .move(edge: .leading).combined(with: .opacity)))
            }
        }
        .animation(still ? nil : .smooth(duration: 0.3), value: permissions.steps.first)
    }

    private func page(_ step: Permissions.Step) -> some View {
        VStack(spacing: 0) {
            ScrollView { // крупный шрифт в настройках iPhone не обрежет текст
                VStack(spacing: 16) {
                    Image(systemName: step.kind.icon).font(.system(size: 52)).foregroundStyle(.white)
                        .frame(width: 120, height: 120)
                        .background(Color.deep, in: RoundedRectangle(cornerRadius: 36, style: .continuous))
                        .padding(.top, 72).padding(.bottom, 16).accessibilityHidden(true)
                    Text(step.kind.title).font(.largeTitle.bold()).foregroundStyle(Color.ink).accessibilityAddTraits(.isHeader)
                    Text(step.kind.reason).font(.title3).foregroundStyle(Color.ink)
                    if step.isDenied { Text("Раньше это было запрещено. Включите в настройках.").font(.title3).foregroundStyle(Color.dim) }
                }
                .multilineTextAlignment(.center)
                .frame(maxWidth: .infinity)
            }
            .scrollBounceBehavior(.basedOnSize)
            VStack(spacing: 12) {
                if permissions.total > 1 {
                    Text("Шаг \(permissions.total - permissions.steps.count + 1) из \(permissions.total)").font(.footnote).foregroundStyle(Color.dim)
                }
                if step.isDenied {
                    Button("Открыть настройки") { Permissions.openSettings() }.buttonStyle(BigButton())
                    Button("Не сейчас") { permissions.skip(step.kind) }.buttonStyle(BigButton(quiet: true))
                } else {
                    Text("Телефон сейчас спросит разрешение. Нажмите «Разрешить».").font(.callout).foregroundStyle(Color.dim).multilineTextAlignment(.center)
                    Button("Продолжить") { Task { await permissions.ask(step.kind) } }.buttonStyle(BigButton()).disabled(permissions.isAsking)
                }
            }
        }
        .padding(24)
        .frame(maxWidth: 560)
    }
}
