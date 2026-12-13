import Foundation

/// Palette assigned to new accounts, in order.
let accountPalette: [String] = [
    "#3B82F6", "#22C55E", "#F59E0B", "#EF4444",
    "#8B5CF6", "#EC4899", "#14B8A6", "#F97316"
]

/// A single Muse account with its own isolated cookie jar.
/// Each account gets its own WKWebView + persistent WKWebsiteDataStore
/// (keyed by the account UUID), which is the source of truth for the login.
/// `cookies` below is only a guarded mirror, kept for backup export.
struct MuseAccount: Identifiable, Codable, Equatable {
    var id: UUID
    var name: String
    var email: String?
    var colorHex: String
    var cookies: [StoredCookie]
    var createdAt: Date
    var lastOpenedAt: Date?
    /// Optional on purpose: accounts.json written before per-account
    /// proxy existed has no such key and must keep decoding (the
    /// hand-written decoder below uses decodeIfPresent). The proxy
    /// PASSWORD is never in here — it lives in the Keychain
    /// (AccountStore.swift), so it cannot leak into accounts.json or
    /// the plain cookie backup, whose format (PlainCookieBackupAccount
    /// below) has no proxy field at all and is deliberately unchanged.
    var proxy: AccountProxySettings?
    /// Per-account auto-approve opt-in (v1.7.6), three states:
    /// OFF (autoApprove false, the default), Filtered (autoApprove
    /// true, autoApproveFull false — danger cards stay manual), Full
    /// (both true — every standard one-time Allow/Approve card is
    /// clicked, payment/delete/password included; "Always allow"
    /// still never). An account that was simply ON before modes
    /// existed decodes as Filtered. Local to this device — the plain
    /// cookie backup has neither field, so the mode never travels
    /// with an export/import.
    var autoApprove: Bool = false
    var autoApproveFull: Bool = false

    /// Badge wording for the account card.
    var autoApproveModeLabel: String {
        if !autoApprove { return "OFF" }
        return autoApproveFull ? "Full" : "Filtered"
    }

    init(
        id: UUID = UUID(),
        name: String,
        email: String? = nil,
        colorHex: String,
        cookies: [StoredCookie] = [],
        createdAt: Date = Date(),
        lastOpenedAt: Date? = nil,
        proxy: AccountProxySettings? = nil,
        autoApprove: Bool = false,
        autoApproveFull: Bool = false
    ) {
        self.id = id
        self.name = name
        self.email = email
        self.colorHex = colorHex
        self.cookies = cookies
        self.createdAt = createdAt
        self.lastOpenedAt = lastOpenedAt
        self.proxy = proxy
        self.autoApprove = autoApprove
        self.autoApproveFull = autoApproveFull
    }

    // proxy MUST stay in CodingKeys: with a hand-written decoder the
    // synthesized encoder encodes exactly these keys, so omitting
    // proxy here would silently drop it on every save.
    enum CodingKeys: String, CodingKey {
        case id, name, email, colorHex, cookies, createdAt, lastOpenedAt, proxy, autoApprove, autoApproveFull
    }

    /// Hand-written so accounts.json from older builds (no proxy /
    /// autoApprove keys) still decodes, proxy nil + setting OFF.
    init(from decoder: Decoder) throws {
        let c = try decoder.container(keyedBy: CodingKeys.self)
        id = try c.decode(UUID.self, forKey: .id)
        name = try c.decode(String.self, forKey: .name)
        email = try c.decodeIfPresent(String.self, forKey: .email)
        colorHex = try c.decode(String.self, forKey: .colorHex)
        cookies = try c.decodeIfPresent([StoredCookie].self, forKey: .cookies) ?? []
        createdAt = try c.decodeIfPresent(Date.self, forKey: .createdAt) ?? Date()
        lastOpenedAt = try c.decodeIfPresent(Date.self, forKey: .lastOpenedAt)
        proxy = try c.decodeIfPresent(AccountProxySettings.self, forKey: .proxy)
        autoApprove = try c.decodeIfPresent(Bool.self, forKey: .autoApprove) ?? false
        // Absent in older accounts.json: ON meant Filtered, never Full.
        autoApproveFull = try c.decodeIfPresent(Bool.self, forKey: .autoApproveFull) ?? false
    }

    var isLoggedIn: Bool { !cookies.isEmpty }
    var cookieCount: Int { cookies.count }
}

/// One auto-approved click, for the audit log. Time + account + the
/// button label only — never the approval card's text.
struct AutoApproveLogEntry: Identifiable, Codable, Equatable {
    var id: UUID = UUID()
    var accountID: UUID
    var accountName: String
    var at: Date
    var label: String
}

/// One stored cookie.
///
/// The coding keys match the Mac app's PlainCookieBackup format, so a backup
/// exported on the Mac can be imported here and vice versa.
struct StoredCookie: Codable, Equatable {
    var name: String
    var value: String
    var domain: String
    var path: String
    var expiresDate: TimeInterval?
    var isSecure: Bool
    var isHTTPOnly: Bool
    var sameSite: String?
    /// Optional on purpose: accounts.json written by older builds has
    /// neither field, and must keep decoding. Keys match the Mac app's
    /// CookieSpec (hostOnly / session).
    var hostOnly: Bool?
    var session: Bool?

    enum CodingKeys: String, CodingKey {
        case name
        case value
        case domain
        case path
        case expiresDate = "expirationDate"
        case isSecure = "secure"
        case isHTTPOnly = "httpOnly"
        case sameSite
        case hostOnly
        case session
    }

    init(
        name: String,
        value: String,
        domain: String,
        path: String = "/",
        expiresDate: TimeInterval? = nil,
        isSecure: Bool = false,
        isHTTPOnly: Bool = false,
        sameSite: String? = nil,
        hostOnly: Bool? = nil,
        session: Bool? = nil
    ) {
        self.name = name
        self.value = value
        self.domain = domain
        self.path = path
        self.expiresDate = expiresDate
        self.isSecure = isSecure
        self.isHTTPOnly = isHTTPOnly
        self.sameSite = sameSite
        self.hostOnly = hostOnly
        self.session = session
    }
}

/// Plain (unencrypted) backup format, identical to the Mac app's export.
/// Treat a backup file like a password: whoever holds it is logged in.
struct PlainCookieBackup: Codable {
    var app: String = "Muse Switcher"
    var version: Int = 1
    var exportedAt: String
    var accounts: [PlainCookieBackupAccount]
}

struct PlainCookieBackupAccount: Codable {
    var name: String
    var email: String?
    var cookies: [StoredCookie]
}

/// What the sidebar has selected.
enum SidebarSelection: Hashable {
    case dashboard
    case account(UUID)
}

// MARK: - Per-account proxy

/// Proxy protocol for one account, matching the desktop app's
/// `proxyUrl` schemes (macOS ExternalTransport.normalizeAccountProxy
/// accepts http/https/socks5; https there means a TLS-wrapped CONNECT
/// endpoint, which residential providers almost never issue — the
/// paste parser below rejects it with an explanation instead of
/// silently speaking plaintext to a TLS port).
enum ProxyType: String, Codable, CaseIterable {
    case http
    case socks5

    var label: String {
        switch self {
        case .http: return "HTTP"
        case .socks5: return "SOCKS5"
        }
    }
}

/// One account's dedicated proxy, without its password.
///
/// On iOS this is truly per account: WebViewManager sets it as
/// `proxyConfigurations` on that account's own WKWebsiteDataStore
/// (iOS 17+), the same mechanism the Mac app uses, so accounts —
/// including group-chat members running at the same time — each keep
/// their own exit IP. The password is stored separately in the
/// Keychain, keyed by the account UUID.
struct AccountProxySettings: Codable, Equatable {
    var enabled: Bool
    var type: ProxyType
    var host: String
    var port: Int
    var username: String?

    /// True when traffic should actually go through this proxy:
    /// switched on AND well-formed. A malformed saved setting (only
    /// possible from a hand-edited accounts.json — the UI validates)
    /// falls back to a direct connection rather than a broken one.
    var isActive: Bool { enabled && validationError == nil }

    var validationError: String? {
        Self.validate(host: host, port: port, username: username)
    }

    /// Identity of the effective route, for change detection. The
    /// password is not part of it; a password-only change is reported
    /// separately by ProxyPasswordChange and also forces a reload.
    var effectiveKey: String {
        guard isActive else { return "direct" }
        return "\(type.rawValue)://\(host.lowercased()):\(port)|\(username ?? "")"
    }

    /// Short card indicator, desktop badge wording ("Dedicated
    /// proxy") plus the endpoint so two accounts can be told apart.
    /// Never includes the username or password.
    var badgeText: String {
        if enabled {
            return "Dedicated proxy · \(type.label) \(host):\(port)"
        }
        return "Proxy off · \(type.label) \(host):\(port)"
    }

    /// Field validation shared by the settings form and the paste
    /// parser. Returns a plain-language problem, or nil when usable.
    /// The password itself is validated by the form, which knows
    /// whether one is already saved in the Keychain.
    static func validate(host: String, port: Int, username: String?) -> String? {
        let trimmedHost = host.trimmingCharacters(in: .whitespaces)
        if trimmedHost.isEmpty {
            return "Enter the proxy host — the address your provider gave you, like gate.example.com or 203.0.113.10."
        }
        if !isValidHost(trimmedHost) {
            return "\"\(trimmedHost)\" does not look like a host. Use only the address, without http://, a port, or a path — for example gate.example.com."
        }
        if !(1...65535).contains(port) {
            return "The port must be a number between 1 and 65535, like 8080 or 1080."
        }
        if let username, username.contains(where: { $0.isWhitespace }) {
            return "The username cannot contain spaces. Copy it exactly as your provider gave it."
        }
        return nil
    }

    /// Hostname labels, an IPv4 literal, or an IPv6 literal (without
    /// brackets). Deliberately stricter than "anything without a
    /// space": a pasted URL or host:port in this field is the common
    /// beginner mistake and must be caught here, not at connect time.
    static func isValidHost(_ host: String) -> Bool {
        if host.contains(":") {
            // IPv6 literal: hex groups and colons only, at least one
            // "::" or the full eight groups is left to the resolver —
            // this only rejects obvious non-addresses.
            return host.count <= 45
                && host.allSatisfy { $0.isHexDigit || $0 == ":" || $0 == "." }
        }
        if host.count > 253 { return false }
        let labels = host.split(separator: ".", omittingEmptySubsequences: false)
        if labels.isEmpty { return false }
        for label in labels {
            if label.isEmpty || label.count > 63 { return false }
            if label.hasPrefix("-") || label.hasSuffix("-") { return false }
            if !label.allSatisfy({ $0.isLetter || $0.isNumber || $0 == "-" || $0 == "_" }) {
                return false
            }
        }
        // An all-numeric dotted quad must be a real IPv4 address, so
        // 999.1.1.1 is rejected instead of failing mysteriously later.
        if labels.count == 4, labels.allSatisfy({ $0.allSatisfy(\.isNumber) }) {
            return labels.allSatisfy { (Int($0) ?? 256) <= 255 }
        }
        return true
    }

    /// Parses what providers actually hand out:
    ///   protocol://user:pass@host:port   (protocol = http or socks5)
    ///   protocol://host:port
    ///   host:port:user:pass              (common provider list format)
    ///   user:pass@host:port              (assumed HTTP; the form shows
    ///                                     the type so it can be fixed)
    /// Returns the settings (enabled) and the password separately, so
    /// the caller can put the password in the Keychain and never in
    /// accounts.json. Nil when the text is none of those shapes.
    static func parse(_ raw: String) -> (settings: AccountProxySettings, password: String?)? {
        let text = raw.trimmingCharacters(in: .whitespacesAndNewlines)
        if text.isEmpty { return nil }

        if text.contains("://") {
            guard let components = URLComponents(string: text),
                  let scheme = components.scheme?.lowercased(),
                  let host = components.host, !host.isEmpty,
                  let port = components.port else { return nil }
            let type: ProxyType
            switch scheme {
            case "http": type = .http
            case "socks5", "socks5h", "socks": type = .socks5
            default: return nil
            }
            // URLComponents already percent-decodes user/password; a
            // second decoding pass would corrupt a literal %.
            let username = components.user.flatMap { $0.isEmpty ? nil : $0 }
            let password = components.password.flatMap { $0.isEmpty ? nil : $0 }
            if (username == nil) != (password == nil) { return nil }
            let settings = AccountProxySettings(
                enabled: true, type: type, host: host, port: port, username: username)
            guard settings.validationError == nil else { return nil }
            return (settings, password)
        }

        if text.contains("@") {
            // No scheme: retry as HTTP so URLComponents does the
            // userinfo/host/port split (and percent-decoding).
            return parse("http://" + text)
        }

        // host:port:user:pass — password may itself contain colons,
        // so only the first three fields are split off.
        let parts = text.split(separator: ":", maxSplits: 3, omittingEmptySubsequences: false)
        if parts.count == 4, let port = Int(parts[1]) {
            let host = String(parts[0])
            let username = String(parts[2])
            let password = String(parts[3])
            if username.isEmpty || password.isEmpty { return nil }
            let settings = AccountProxySettings(
                enabled: true, type: .http, host: host, port: port, username: username)
            guard settings.validationError == nil else { return nil }
            return (settings, password)
        }
        return nil
    }
}

/// What a proxy save should do with the Keychain password. `keep`
/// means the form's password field was left blank over a saved one.
enum ProxyPasswordChange: Equatable {
    case keep
    case set(String)
    case remove
}
