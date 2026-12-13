import Foundation
import Security

/// The person's own Gemini API key, in the keychain. Readable after the
/// phone's first unlock, so the supervisor can reconnect while it's
/// locked; never leaves this phone, and is never logged.
enum GeminiKey {
    private static let service = "com.hudack.crew.gemini"
    private static let account = "api-key"

    private static var query: [String: Any] {
        [kSecClass as String: kSecClassGenericPassword,
         kSecAttrService as String: service,
         kSecAttrAccount as String: account]
    }

    static func load() -> String? {
        var query = query
        query[kSecReturnData as String] = true
        query[kSecMatchLimit as String] = kSecMatchLimitOne
        var item: CFTypeRef?
        guard SecItemCopyMatching(query as CFDictionary, &item) == errSecSuccess, let data = item as? Data else { return nil }
        let key = String(decoding: data, as: UTF8.self)
        return key.isEmpty ? nil : key
    }

    /// Saves it, trimmed of what pasting brings along. False if the
    /// keychain refused.
    @discardableResult
    static func save(_ key: String) -> Bool {
        let key = clean(key)
        guard !key.isEmpty else { return false }
        delete()
        var item = query
        item[kSecValueData as String] = Data(key.utf8)
        item[kSecAttrAccessible as String] = kSecAttrAccessibleAfterFirstUnlockThisDeviceOnly
        return SecItemAdd(item as CFDictionary, nil) == errSecSuccess
    }

    static func delete() {
        SecItemDelete(query as CFDictionary)
    }

    /// Without spaces, line breaks or quotes, which a paste can carry.
    static func clean(_ key: String) -> String {
        key.filter { !$0.isWhitespace && !$0.isNewline && $0 != "\"" && $0 != "'" }
    }

    /// Enough of it to recognize: the last four characters.
    static func hint(_ key: String) -> String { "…" + key.suffix(4) }
}

/// The voice's settings that aren't secret.
enum VoiceSettings {
    private static let voiceKey = "voiceName"

    static var voice: String {
        get { UserDefaults.standard.string(forKey: voiceKey) ?? "Puck" }
        set { UserDefaults.standard.set(newValue, forKey: voiceKey) }
    }

    private static let languageKey = "voiceLanguage"

    /// What it speaks and listens for: empty follows the phone's language.
    static var language: String {
        get { UserDefaults.standard.string(forKey: languageKey) ?? "" }
        set { UserDefaults.standard.set(newValue, forKey: languageKey) }
    }
}
