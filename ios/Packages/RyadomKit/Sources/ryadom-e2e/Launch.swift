import Foundation
import RyadomCore
import RyadomMatrix

/// Запуск приложения, когда сервер не отвечает: список чатов обязан появиться сразу, а «на связи» только после ответа.
func launchOffline(_ phone: Phone) async throws {
    await phone.matrix.stop()
    let began = Date(), stored: StoredSession = phone.stored!, chats = Box<Int>(0), online = Box<Bool>(false)
    let again = try await MatrixSession.restore(stored, root: phone.root, process: .app, load: { stored }, save: { _ in })
    again.onChats = { chats.set($0.count) }
    again.onLink = { online.set($0 == .online) }
    try await again.start()
    try await wait("без связи чаты видны сразу", seconds: 5) { chats.get > 0 }
    try check("запуск без связи не ждёт сервера", -began.timeIntervalSinceNow < 5)
    try await Task.sleep(for: .seconds(14)) // за это время соединение дважды начинают заново
    try check("«на связи» не показано раньше ответа", !online.get)
    await again.stop()
    try await phone.matrix.start()
}
