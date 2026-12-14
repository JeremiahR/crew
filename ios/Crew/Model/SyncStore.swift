import CrewKit
import Foundation
import Security

/// Local storage for sync credentials and metadata.
/// The hub bearer token stays in the keychain (readable after first unlock,
/// device-only); non-secret settings and the cached directory live in UserDefaults.
enum SyncStore {
    private static let service = "com.hudack.crew.sync"
    private static let account = "hub-token"

    private static let hubURLKey = "syncHubURL"
    private static let emailKey = "syncEmail"
    private static let directoryKey = "syncDirectory"
    private static let configKey = "syncConfig"

    private static var tokenQuery: [String: Any] {
        [kSecClass as String: kSecClassGenericPassword,
         kSecAttrService as String: service,
         kSecAttrAccount as String: account]
    }

    static func loadToken() -> String? {
        var query = tokenQuery
        query[kSecReturnData as String] = true
        query[kSecMatchLimit as String] = kSecMatchLimitOne
        var item: CFTypeRef?
        guard SecItemCopyMatching(query as CFDictionary, &item) == errSecSuccess,
              let data = item as? Data else {
            return nil
        }
        let token = String(decoding: data, as: UTF8.self)
        return token.isEmpty ? nil : token
    }

    @discardableResult
    static func saveToken(_ raw: String) -> Bool {
        let token = cleanToken(raw)
        guard !token.isEmpty else { return false }
        deleteToken()
        var item = tokenQuery
        item[kSecValueData as String] = Data(token.utf8)
        item[kSecAttrAccessible as String] = kSecAttrAccessibleAfterFirstUnlockThisDeviceOnly
        return SecItemAdd(item as CFDictionary, nil) == errSecSuccess
    }

    static func deleteToken() {
        SecItemDelete(tokenQuery as CFDictionary)
    }

    /// Strips whitespace, line breaks, quotes, and an accidental `Bearer ` prefix.
    static func cleanToken(_ raw: String) -> String {
        var trimmed = raw.trimmingCharacters(in: .whitespacesAndNewlines)
        if trimmed.lowercased().hasPrefix("bearer ") {
            trimmed = String(trimmed.dropFirst(7))
        }
        return trimmed.filter { !$0.isWhitespace && !$0.isNewline && $0 != "\"" && $0 != "'" }
    }

    static var hubURL: String {
        get { UserDefaults.standard.string(forKey: hubURLKey) ?? "" }
        set { UserDefaults.standard.set(newValue, forKey: hubURLKey) }
    }

    static var email: String {
        get { UserDefaults.standard.string(forKey: emailKey) ?? "" }
        set { UserDefaults.standard.set(newValue, forKey: emailKey) }
    }

    static func loadDirectory() -> Directory? {
        guard let data = UserDefaults.standard.data(forKey: directoryKey) else { return nil }
        return try? JSONDecoder().decode(Directory.self, from: data)
    }

    static func saveDirectory(_ directory: Directory?) {
        if let directory, let data = try? JSONEncoder().encode(directory) {
            UserDefaults.standard.set(data, forKey: directoryKey)
        } else {
            UserDefaults.standard.removeObject(forKey: directoryKey)
        }
    }

    static func loadConfig() -> SyncedConfig? {
        guard let data = UserDefaults.standard.data(forKey: configKey) else { return nil }
        return try? JSONDecoder().decode(SyncedConfig.self, from: data)
    }

    static func saveConfig(_ config: SyncedConfig?) {
        if let config, let data = try? JSONEncoder().encode(config) {
            UserDefaults.standard.set(data, forKey: configKey)
        } else {
            UserDefaults.standard.removeObject(forKey: configKey)
        }
    }
}
