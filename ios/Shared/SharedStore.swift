import Foundation
import RyadomMatrix
import Security

/// Данные, общие для приложения и расширения уведомлений.
enum SharedStore {
    /// В пробной сборке с бесплатной подписью общей группы нет, и всё лежит в самом приложении.
    static let root: URL = {
        let group = Bundle.main.object(forInfoDictionaryKey: "RyadomAppGroup") as? String ?? ""
        let base = (group.isEmpty ? nil : FileManager.default.containerURL(forSecurityApplicationGroupIdentifier: group))
            ?? URL.applicationSupportDirectory
        var folder = base.appendingPathComponent("Ryadom", isDirectory: true)
        try? FileManager.default.createDirectory(at: folder, withIntermediateDirectories: true,
                                                 attributes: [.protectionKey: FileProtectionType.completeUntilFirstUserAuthentication])
        var values = URLResourceValues()
        values.isExcludedFromBackup = true // ключи базы не попадают в копию, поэтому и сама база там бесполезна
        try? folder.setResourceValues(values)
        return folder
    }()

    static func write(_ value: some Encodable, _ name: String) {
        guard let data = try? JSONEncoder().encode(value) else { return }
        try? data.write(to: root.appendingPathComponent(name), options: [.atomic, .completeFileProtectionUntilFirstUserAuthentication])
    }

    static func read<T: Decodable>(_ type: T.Type, _ name: String) -> T? {
        (try? Data(contentsOf: root.appendingPathComponent(name))).flatMap { try? JSONDecoder().decode(type, from: $0) }
    }

    /// Имена нужны, чтобы показать звонящего на заблокированном экране: в push их нет.
    static var names: [String: String] {
        get { read([String: String].self, "names.json") ?? [:] }
        set { write(newValue, "names.json") }
    }

    static func loadSession() throws -> StoredSession {
        guard let session = Keychain.read(StoredSession.self, "session") else { throw CocoaError(.fileNoSuchFile) }
        return session
    }
    static func saveSession(_ session: StoredSession) { Keychain.write(session, "session") }
}

enum Keychain {
    private static let group: String? = {
        let value = Bundle.main.object(forInfoDictionaryKey: "RyadomKeychainGroup") as? String ?? ""
        return value.isEmpty ? nil : value
    }()

    private static func query(_ key: String, synced: Bool) -> [CFString: Any] {
        var q: [CFString: Any] = [kSecClass: kSecClassGenericPassword, kSecAttrService: "ryadom", kSecAttrAccount: key,
                                  kSecAttrSynchronizable: synced]
        if let group { q[kSecAttrAccessGroup] = group }
        return q
    }

    @discardableResult
    static func write(_ value: some Encodable, _ key: String, synced: Bool = false) -> Bool {
        guard let data = try? JSONEncoder().encode(value) else { return false }
        // После первой разблокировки: звонок должен прийти и на заблокированный телефон.
        let attributes: [CFString: Any] = [
            kSecValueData: data,
            kSecAttrAccessible: synced ? kSecAttrAccessibleAfterFirstUnlock : kSecAttrAccessibleAfterFirstUnlockThisDeviceOnly,
        ]
        let status = SecItemUpdate(query(key, synced: synced) as CFDictionary, attributes as CFDictionary)
        if status == errSecSuccess { return true }
        return SecItemAdd(query(key, synced: synced).merging(attributes) { $1 } as CFDictionary, nil) == errSecSuccess
    }

    static func read<T: Decodable>(_ type: T.Type, _ key: String, synced: Bool = false) -> T? {
        var q = query(key, synced: synced)
        q[kSecReturnData] = true
        var result: CFTypeRef?
        guard SecItemCopyMatching(q as CFDictionary, &result) == errSecSuccess, let data = result as? Data else { return nil }
        return try? JSONDecoder().decode(type, from: data)
    }

    static func delete(_ key: String) { SecItemDelete(query(key, synced: false) as CFDictionary) }
}
