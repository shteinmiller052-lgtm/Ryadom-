import RyadomMatrix
import UserNotifications

/// Расшифровывает сообщение на телефоне. До Apple доходит только «Новое сообщение».
final class NotificationService: UNNotificationServiceExtension {
    private var handler: ((UNNotificationContent) -> Void)?
    private var content = UNMutableNotificationContent()
    private var task: Task<Void, Never>?

    override func didReceive(_ request: UNNotificationRequest, withContentHandler handler: @escaping (UNNotificationContent) -> Void) {
        self.handler = handler
        content = (request.content.mutableCopy() as? UNMutableNotificationContent) ?? content
        let info = request.content.userInfo
        switch info["kind"] as? String {
        case "message":
            guard let room = info["room_id"] as? String, let event = info["event_id"] as? String else { return finish() }
            content.threadIdentifier = room
            task = Task {
                if let text = try? await Self.decrypt(room: room, event: event) {
                    content.title = text.sender
                    if let name = text.room { content.subtitle = name }
                    content.body = text.body
                }
                finish()
            }
        case "missed_call":
            if let from = info["from"] as? String, let name = SharedStore.names[from] { content.title = name }
            finish()
        default:
            finish()
        }
    }

    private static func decrypt(room: String, event: String) async throws -> (sender: String, room: String?, body: String)? {
        let session = try await MatrixSession.restore(try SharedStore.loadSession(), root: SharedStore.root, process: .notifications, roomID: room,
                                                      load: { try SharedStore.loadSession() }, save: { SharedStore.saveSession($0) })
        return try await session.notificationText(roomID: room, eventID: event)
    }

    override func serviceExtensionTimeWillExpire() {
        task?.cancel()
        finish() // останется нейтральный текст
    }

    private func finish() {
        handler?(content)
        handler = nil
    }
}
