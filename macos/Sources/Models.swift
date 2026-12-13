import Foundation

struct MemberKey: Codable, Equatable, Hashable {
  var kind: String // "muse" | "api" | "cli"
  var id: String

  var keyId: String { "\(kind):\(id)" }
}

struct QuotaDetail: Codable, Equatable {
  var planLabel: String
  var planValue: String
  var planSubtext: String?
  var planUsedPercent: Int?
  var extraLabel: String?
  var extraValue: String?
  var extraSubtext: String?
  var extraUsedPercent: Int?
}

struct MuseAccountRecord: Codable, Equatable {
  var id: String
  var alias: String
  var email: String?
  var displayName: String?
  var note: String
  var createdAtMs: Int64
  var autoAlias: Bool
  var proxyUrl: String?
  var timezone: String?
  var avatarUrl: String?
  var quotaText: String?
  var quotaPercent: Int?
  var quotaDetail: QuotaDetail?
  var authState: String // "unknown" | "authenticated" | "logged_out"
  var cookieExpiresAtMs: Int64?
  var cookieSessionOnly: Bool
  var lastSyncedAtMs: Int64?
  var pinned: Bool = false
  var tags: [String] = []
  var emailLocked: Bool = false
  /// Per-account auto-approve opt-in (v1.7.6). Default OFF: only an
  /// account the user explicitly marked auto-clicks one-time tool
  /// approvals. Local to this device — stripped from every backup/sync
  /// payload and never present in the plain cookie backup.
  /// `autoApprove` is the boolean mirror of `autoApproveMode`
  /// ("off" | "filtered" | "full"); accounts marked ON before modes
  /// existed decode as "filtered".
  var autoApprove: Bool = false
  var autoApproveMode: String = "off"

  var autoApproveOn: Bool { autoApproveMode != "off" }

  mutating func setAutoApproveMode(_ mode: String) {
    autoApproveMode = (mode == "filtered" || mode == "full") ? mode : "off"
    autoApprove = autoApproveMode != "off"
  }

  enum CodingKeys: String, CodingKey {
    case id, alias, email, displayName, note, createdAtMs, autoAlias, proxyUrl, timezone
    case avatarUrl, quotaText, quotaPercent, quotaDetail, authState, cookieExpiresAtMs
    case cookieSessionOnly, lastSyncedAtMs, pinned, tags, emailLocked, autoApprove, autoApproveMode
  }

  init(
    id: String, alias: String, email: String?, displayName: String?, note: String,
    createdAtMs: Int64, autoAlias: Bool, proxyUrl: String?, timezone: String?,
    avatarUrl: String?, quotaText: String?, quotaPercent: Int?, quotaDetail: QuotaDetail?,
    authState: String, cookieExpiresAtMs: Int64?, cookieSessionOnly: Bool, lastSyncedAtMs: Int64?,
    pinned: Bool = false, tags: [String] = [], emailLocked: Bool = false, autoApprove: Bool = false, autoApproveMode: String? = nil
  ) {
    self.id = id; self.alias = alias; self.email = email; self.displayName = displayName
    self.note = note; self.createdAtMs = createdAtMs; self.autoAlias = autoAlias
    self.proxyUrl = proxyUrl; self.timezone = timezone; self.avatarUrl = avatarUrl
    self.quotaText = quotaText; self.quotaPercent = quotaPercent; self.quotaDetail = quotaDetail
    self.authState = authState; self.cookieExpiresAtMs = cookieExpiresAtMs
    self.cookieSessionOnly = cookieSessionOnly; self.lastSyncedAtMs = lastSyncedAtMs
    self.pinned = pinned; self.tags = tags; self.emailLocked = emailLocked
    let mode = autoApproveMode ?? (autoApprove ? "filtered" : "off")
    self.autoApproveMode = (mode == "filtered" || mode == "full") ? mode : "off"
    self.autoApprove = self.autoApproveMode != "off"
  }

  init(from decoder: Decoder) throws {
    let c = try decoder.container(keyedBy: CodingKeys.self)
    id = try c.decode(String.self, forKey: .id)
    alias = try c.decode(String.self, forKey: .alias)
    email = try c.decodeIfPresent(String.self, forKey: .email)
    displayName = try c.decodeIfPresent(String.self, forKey: .displayName)
    note = try c.decodeIfPresent(String.self, forKey: .note) ?? ""
    createdAtMs = try c.decodeIfPresent(Int64.self, forKey: .createdAtMs) ?? nowMs()
    autoAlias = try c.decodeIfPresent(Bool.self, forKey: .autoAlias) ?? false
    proxyUrl = try c.decodeIfPresent(String.self, forKey: .proxyUrl)
    timezone = try c.decodeIfPresent(String.self, forKey: .timezone)
    avatarUrl = try c.decodeIfPresent(String.self, forKey: .avatarUrl)
    quotaText = try c.decodeIfPresent(String.self, forKey: .quotaText)
    quotaPercent = try c.decodeIfPresent(Int.self, forKey: .quotaPercent)
    quotaDetail = try c.decodeIfPresent(QuotaDetail.self, forKey: .quotaDetail)
    authState = try c.decodeIfPresent(String.self, forKey: .authState) ?? "unknown"
    cookieExpiresAtMs = try c.decodeIfPresent(Int64.self, forKey: .cookieExpiresAtMs)
    cookieSessionOnly = try c.decodeIfPresent(Bool.self, forKey: .cookieSessionOnly) ?? false
    lastSyncedAtMs = try c.decodeIfPresent(Int64.self, forKey: .lastSyncedAtMs)
    pinned = try c.decodeIfPresent(Bool.self, forKey: .pinned) ?? false
    tags = try c.decodeIfPresent([String].self, forKey: .tags) ?? []
    emailLocked = try c.decodeIfPresent(Bool.self, forKey: .emailLocked) ?? false
    let legacyOn = try c.decodeIfPresent(Bool.self, forKey: .autoApprove) ?? false
    let storedMode = try c.decodeIfPresent(String.self, forKey: .autoApproveMode)
    autoApproveMode = (storedMode == "filtered" || storedMode == "full") ? storedMode!
      : (storedMode == "off" ? "off" : (legacyOn ? "filtered" : "off"))
    autoApprove = autoApproveMode != "off"
  }
}

struct QuickPromptRecord: Codable, Equatable {
  var id: String
  var label: String
  var content: String
}

struct AccountPageError: Codable, Equatable {
  var accountId: String
  var message: String
}

struct AccountBotState: Codable, Equatable {
  var accountId: String
  var status: String // "idle" | "working" | "needs_auth"
}

/// One auto-approved click, for the audit log. Time + account + the
/// button label only — never the approval card's text.
struct AutoApproveLogEntry: Codable, Equatable {
  var id: String
  var accountId: String
  var alias: String
  var atMs: Int64
  var label: String
  /// "filtered" | "full" — which mode clicked. Optional so log entries
  /// written before modes existed still decode.
  var mode: String?
}

struct DownloadItemRecord: Codable, Equatable {
  var id: String
  var filename: String
  var path: String
  var receivedBytes: Int64
  var totalBytes: Int64
  var status: String // "downloading" | "done" | "error" | "canceled"
  var error: String?
  var updatedAtMs: Int64
}

struct ExternalAgentRecord: Codable, Equatable {
  var id: String
  var kind: String // "openai_api" | "local_cli"
  var name: String
  var baseUrl: String
  var apiKey: String
  var model: String
  var command: String
  var args: [String]
  var workdir: String?
  var createdAtMs: Int64

  var memberKey: MemberKey {
    MemberKey(kind: kind == "openai_api" ? "api" : "cli", id: id)
  }
}

struct SkillRecord: Codable, Equatable {
  var id: String
  var name: String
  var slug: String
  var description: String
  var category: String
  var content: String
  var enabled: Bool
  var scope: String // "global" | "muse_chat" | "group_chat"
  var sourcePath: String?
  var pluginId: String?
  var updatedAtMs: Int64
}

struct PluginSlashCommand: Codable, Equatable {
  var command: String
  var title: String
  var description: String
  var template: String
}

struct PluginWebhookAction: Codable, Equatable {
  var id: String
  var name: String
  var description: String
  var url: String
  var method: String // "POST" | "GET"
  var headers: [String: String]
  var bodyTemplate: String
  var insertMode: String // "append_composer" | "copy" | "notify"
}

struct BundledSkillDef: Codable, Equatable {
  var name: String
  var slug: String?
  var description: String
  var category: String?
  var content: String
}

enum AnyCodableValue: Codable, Equatable {
  case string(String)
  case int(Int)
  case double(Double)
  case bool(Bool)
  case null

  init(from decoder: Decoder) throws {
    let c = try decoder.singleValueContainer()
    if c.decodeNil() { self = .null; return }
    if let b = try? c.decode(Bool.self) { self = .bool(b); return }
    if let i = try? c.decode(Int.self) { self = .int(i); return }
    if let d = try? c.decode(Double.self) { self = .double(d); return }
    if let s = try? c.decode(String.self) { self = .string(s); return }
    self = .null
  }

  func encode(to encoder: Encoder) throws {
    var c = encoder.singleValueContainer()
    switch self {
    case .string(let s): try c.encode(s)
    case .int(let i): try c.encode(i)
    case .double(let d): try c.encode(d)
    case .bool(let b): try c.encode(b)
    case .null: try c.encodeNil()
    }
  }

  var stringValue: String? {
    if case .string(let s) = self { return s }
    return nil
  }

  var intValue: Int? {
    switch self {
    case .int(let i): return i
    case .double(let d): return Int(d)
    default: return nil
    }
  }

  var boolValue: Bool? {
    if case .bool(let b) = self { return b }
    return nil
  }
}

struct PluginRecord: Codable, Equatable {
  var id: String
  var name: String
  var version: String
  var description: String
  var author: String
  var builtin: Bool
  var enabled: Bool
  var category: String
  var config: [String: AnyCodableValue]
  var customCss: String?
  var slashCommands: [PluginSlashCommand]?
  var webhooks: [PluginWebhookAction]?
  var bundledSkills: [BundledSkillDef]?
  var updatedAtMs: Int64
}

struct GroupSharedSkill: Codable, Equatable {
  var id: String
  var name: String
  var description: String
  var content: String
  var enabled: Bool
  var globalSkillId: String?
}

struct GroupMemberRole: Codable, Equatable {
  var member: MemberKey
  var role: String
}

struct GroupThreadBinding: Codable, Equatable {
  var member: MemberKey
  var threadUrl: String
  var updatedAtMs: Int64
}

struct GroupChatMessage: Codable, Equatable {
  var id: String
  var role: String // "user" | "assistant"
  var sender: MemberKey?
  var senderName: String
  var content: String
  var createdAtMs: Int64
  var status: String // "queued" | "sending" | "streaming" | "done" | "needs_auth" | "error"
  var targets: [MemberKey]
  var error: String?
  var stageLabel: String?
  var hopDepth: Int?
  var autoRoutedChannel: String?
}

struct GroupChatRecord: Codable, Equatable {
  var id: String
  var name: String
  var members: [MemberKey]
  var createdAtMs: Int64
  var messages: [GroupChatMessage]
  var sharedContext: String
  var sharedSkills: [GroupSharedSkill]
  var memberRoles: [GroupMemberRole]
  var workflowMode: String // "parallel" | "review" | "a2a_relay"
  var maxRelayHops: Int
  var threadBindings: [GroupThreadBinding]
}

struct SiteAdapterConfig: Codable, Equatable {
  var id: String
  var name: String
  var hostPatterns: [String]
  var composerSelectors: [String]
  var sendButtonSelectors: [String]
  var stopButtonSelectors: [String]
  var messageListSelectors: [String]
  var assistantMessageSelectors: [String]
  var newChatSelectors: [String]
  var newChatUrl: String?
  var threadUrlPatterns: [String]
  var transientStatusWords: [String]
  var chatApiPatterns: [String]
  var preferEnterSubmit: Bool
  var asyncAgent: Bool
}

struct SiteAdaptersSnapshot: Codable {
  var adapters: [SiteAdapterConfig]
  var hasOverrides: Bool
  var overrideJson: String
}

struct WebDavConfig: Codable, Equatable {
  var url: String
  var username: String
  var password: String
  var filename: String
}

func generateRandomBytes(_ count: Int) -> Data {
  var bytes = [UInt8](repeating: 0, count: count)
  _ = SecRandomCopyBytes(kSecRandomDefault, count, &bytes)
  return Data(bytes)
}

func generateRandomHex(_ byteCount: Int) -> String {
  generateRandomBytes(byteCount).map { String(format: "%02x", $0) }.joined()
}

func generateRelayE2EEKey() -> String {
  generateRandomBytes(32)
    .base64EncodedString()
    .replacingOccurrences(of: "+", with: "-")
    .replacingOccurrences(of: "/", with: "_")
    .replacingOccurrences(of: "=", with: "")
}

struct RelayConfig: Codable, Equatable {
  var enabled: Bool
  var port: Int
  var token: String
  var relayUrl: String
  var roomId: String
  var e2eeKey: String
  var mobileBaseUrl: String

  enum CodingKeys: String, CodingKey {
    case enabled, port, token, relayUrl, roomId, e2eeKey, mobileBaseUrl
  }

  init(
    enabled: Bool = false,
    port: Int = 17420,
    token: String = generateRandomHex(16),
    relayUrl: String = "",
    roomId: String = generateRandomHex(12),
    e2eeKey: String = generateRelayE2EEKey(),
    mobileBaseUrl: String = "https://fallahibagaskara.github.io/muse-switcher/mobile/"
  ) {
    self.enabled = enabled
    self.port = port
    self.token = token
    self.relayUrl = relayUrl
    self.roomId = roomId
    self.e2eeKey = e2eeKey
    self.mobileBaseUrl = mobileBaseUrl
  }

  init(from decoder: Decoder) throws {
    let c = try decoder.container(keyedBy: CodingKeys.self)
    enabled = try c.decodeIfPresent(Bool.self, forKey: .enabled) ?? false
    let p = try c.decodeIfPresent(Int.self, forKey: .port) ?? 17420
    port = (p >= 1024 && p <= 65535) ? p : 17420
    let tok = (try c.decodeIfPresent(String.self, forKey: .token) ?? "").trimmingCharacters(in: .whitespacesAndNewlines)
    token = tok.count >= 12 ? tok : generateRandomHex(16)
    relayUrl = (try c.decodeIfPresent(String.self, forKey: .relayUrl) ?? "").trimmingCharacters(in: .whitespacesAndNewlines)
    let rid = (try c.decodeIfPresent(String.self, forKey: .roomId) ?? "").trimmingCharacters(in: .whitespacesAndNewlines)
    roomId = rid.count >= 12 ? rid : generateRandomHex(12)
    let key = (try c.decodeIfPresent(String.self, forKey: .e2eeKey) ?? "").trimmingCharacters(in: .whitespacesAndNewlines)
    e2eeKey = key.count >= 32 ? key : generateRelayE2EEKey()
    let base = (try c.decodeIfPresent(String.self, forKey: .mobileBaseUrl) ?? "").trimmingCharacters(in: .whitespacesAndNewlines)
    mobileBaseUrl = base.isEmpty ? "https://fallahibagaskara.github.io/muse-switcher/mobile/" : base
  }
}

struct RelayState: Codable, Equatable {
  var running: Bool
  var port: Int
  var lanUrls: [String]
  var pairUrl: String?
  var remoteConnected: Bool
  var remotePairUrl: String?
  var lastClientAtMs: Int64?
  var connectedPeers: Int
  var error: String?

  static func idle(port: Int = 17420) -> RelayState {
    RelayState(
      running: false,
      port: port,
      lanUrls: [],
      pairUrl: nil,
      remoteConnected: false,
      remotePairUrl: nil,
      lastClientAtMs: nil,
      connectedPeers: 0,
      error: nil
    )
  }
}

struct AppSettings: Codable, Equatable {
  var theme: String // "system" | "light" | "dark"
  var minimizeToTray: Bool
  var globalShortcut: String
  var autoApprove: Bool
  var isolateSameProxyKeepAlive: Bool
  var sameProxyWarmLimit: Int = 2
  var pauseBackgroundConnections: Bool = true
  var desktopNotifications: Bool = true
  var silentSyncIntervalMins: Int
  var skillsWatchDir: String
  var webdav: WebDavConfig
  var autoCheckUpdates: Bool = true
  var relay: RelayConfig = RelayConfig()

  enum CodingKeys: String, CodingKey {
    case theme, minimizeToTray, globalShortcut, autoApprove, isolateSameProxyKeepAlive
    case sameProxyWarmLimit, pauseBackgroundConnections, desktopNotifications
    case silentSyncIntervalMins, skillsWatchDir, webdav, autoCheckUpdates, relay
  }

  init(
    theme: String,
    minimizeToTray: Bool,
    globalShortcut: String,
    autoApprove: Bool,
    isolateSameProxyKeepAlive: Bool,
    sameProxyWarmLimit: Int = 2,
    pauseBackgroundConnections: Bool = true,
    desktopNotifications: Bool = true,
    silentSyncIntervalMins: Int,
    skillsWatchDir: String,
    webdav: WebDavConfig,
    autoCheckUpdates: Bool = true,
    relay: RelayConfig = RelayConfig()
  ) {
    self.theme = theme
    self.minimizeToTray = minimizeToTray
    self.globalShortcut = globalShortcut
    self.autoApprove = autoApprove
    self.isolateSameProxyKeepAlive = isolateSameProxyKeepAlive
    self.sameProxyWarmLimit = sameProxyWarmLimit
    self.pauseBackgroundConnections = pauseBackgroundConnections
    self.desktopNotifications = desktopNotifications
    self.silentSyncIntervalMins = silentSyncIntervalMins
    self.skillsWatchDir = skillsWatchDir
    self.webdav = webdav
    self.autoCheckUpdates = autoCheckUpdates
    self.relay = relay
  }

  init(from decoder: Decoder) throws {
    let c = try decoder.container(keyedBy: CodingKeys.self)
    theme = try c.decodeIfPresent(String.self, forKey: .theme) ?? "system"
    minimizeToTray = try c.decodeIfPresent(Bool.self, forKey: .minimizeToTray) ?? true
    globalShortcut = try c.decodeIfPresent(String.self, forKey: .globalShortcut) ?? "CommandOrControl+Shift+M"
    autoApprove = try c.decodeIfPresent(Bool.self, forKey: .autoApprove) ?? false
    let iso = try c.decodeIfPresent(Bool.self, forKey: .isolateSameProxyKeepAlive) ?? false
    isolateSameProxyKeepAlive = iso
    sameProxyWarmLimit = try c.decodeIfPresent(Int.self, forKey: .sameProxyWarmLimit) ?? (iso ? 1 : 2)
    pauseBackgroundConnections = try c.decodeIfPresent(Bool.self, forKey: .pauseBackgroundConnections) ?? true
    desktopNotifications = try c.decodeIfPresent(Bool.self, forKey: .desktopNotifications) ?? true
    silentSyncIntervalMins = try c.decodeIfPresent(Int.self, forKey: .silentSyncIntervalMins) ?? 15
    skillsWatchDir = try c.decodeIfPresent(String.self, forKey: .skillsWatchDir) ?? ""
    webdav = try c.decodeIfPresent(WebDavConfig.self, forKey: .webdav) ?? WebDavConfig(url: "", username: "", password: "", filename: "muse-switcher-sync.musebackup")
    autoCheckUpdates = try c.decodeIfPresent(Bool.self, forKey: .autoCheckUpdates) ?? true
    relay = try c.decodeIfPresent(RelayConfig.self, forKey: .relay) ?? RelayConfig()
  }
}

struct UpdateState: Codable, Equatable {
  var status: String // "idle" | "checking" | "available" | "up_to_date" | "downloading" | "installing" | "error"
  var currentVersion: String
  var latestVersion: String?
  var hasUpdate: Bool
  var releaseTitle: String?
  var releaseNotes: String?
  var releaseUrl: String?
  var downloadUrl: String?
  var assetName: String?
  var assetSize: Int64?
  var publishedAt: String?
  var checkedAtMs: Int64?
  var progress: Double
  var message: String?

  static func initial(currentVersion: String) -> UpdateState {
    UpdateState(
      status: "idle",
      currentVersion: currentVersion,
      latestVersion: nil,
      hasUpdate: false,
      releaseTitle: nil,
      releaseNotes: nil,
      releaseUrl: nil,
      downloadUrl: nil,
      assetName: nil,
      assetSize: nil,
      publishedAt: nil,
      checkedAtMs: nil,
      progress: 0,
      message: nil
    )
  }
}

struct CookieSpec: Codable, Equatable {
  var name: String
  var value: String
  var domain: String
  var path: String
  var secure: Bool
  var httpOnly: Bool
  var sameSite: String?
  var expirationDate: Double?
  var hostOnly: Bool?
  var session: Bool?
}

struct CookieExpirySummary {
  var expiresAtMs: Int64?
  var sessionOnly: Bool
}

struct ProxyTestResult: Codable {
  var ok: Bool
  var latencyMs: Int
  var statusCode: Int?
  var targetHost: String
  var usedProxy: Bool
  var message: String
}

struct SyncImportSummary: Codable {
  var addedAccounts: Int
  var updatedAccounts: Int
  var importedCookieAccounts: Int
  var mergedGroups: Int
  var mergedExternalAgents: Int
  var mergedSkills: Int
  var mergedPlugins: Int
}

// Plain (unencrypted) all-cookies backup: one JSON file holding every
// account's name and cookies. Unlike the encrypted .musebackup envelope,
// this file is meant for quick device-to-device moves; treat it like a
// password and do not share it.
struct PlainCookieBackupAccount: Codable {
  var name: String
  var email: String?
  var cookies: [CookieSpec]
}

struct PlainCookieBackup: Codable {
  var app: String
  var version: Int
  var exportedAt: String
  var accounts: [PlainCookieBackupAccount]
}

struct WebDavTestResult: Codable {
  var ok: Bool
  var remoteUrl: String
  var fileExists: Bool
  var message: String
}

struct WebDavPushResult: Codable {
  var remoteUrl: String
  var accountCount: Int
  var cookieAccountCount: Int
  var sizeBytes: Int
}

struct MuseStoreFile: Codable {
  var version: Int
  var accounts: [MuseAccountRecord]
  var lastActiveAccountId: String?
  var groupChats: [GroupChatRecord]
  var externalAgents: [ExternalAgentRecord]
  var skills: [SkillRecord]
  var plugins: [PluginRecord]
  var quickPrompts: [QuickPromptRecord]
  var siteAdapterOverrides: [SiteAdapterConfig]
  var settings: AppSettings
  /// Audit log of auto-approved clicks (newest last, capped). Local only:
  /// not part of any backup/sync payload.
  var autoApproveLog: [AutoApproveLogEntry] = []

  enum CodingKeys: String, CodingKey {
    case version, accounts, lastActiveAccountId, groupChats, externalAgents
    case skills, plugins, quickPrompts, siteAdapterOverrides, settings, autoApproveLog
  }

  init(
    version: Int, accounts: [MuseAccountRecord], lastActiveAccountId: String?,
    groupChats: [GroupChatRecord], externalAgents: [ExternalAgentRecord],
    skills: [SkillRecord], plugins: [PluginRecord], quickPrompts: [QuickPromptRecord] = defaultQuickPrompts(),
    siteAdapterOverrides: [SiteAdapterConfig], settings: AppSettings,
    autoApproveLog: [AutoApproveLogEntry] = []
  ) {
    self.version = version; self.accounts = accounts; self.lastActiveAccountId = lastActiveAccountId
    self.groupChats = groupChats; self.externalAgents = externalAgents
    self.skills = skills; self.plugins = plugins; self.quickPrompts = quickPrompts
    self.siteAdapterOverrides = siteAdapterOverrides; self.settings = settings; self.autoApproveLog = autoApproveLog
  }

  init(from decoder: Decoder) throws {
    let c = try decoder.container(keyedBy: CodingKeys.self)
    version = try c.decodeIfPresent(Int.self, forKey: .version) ?? 1
    accounts = try c.decodeIfPresent([MuseAccountRecord].self, forKey: .accounts) ?? []
    lastActiveAccountId = try c.decodeIfPresent(String.self, forKey: .lastActiveAccountId)
    groupChats = try c.decodeIfPresent([GroupChatRecord].self, forKey: .groupChats) ?? []
    externalAgents = try c.decodeIfPresent([ExternalAgentRecord].self, forKey: .externalAgents) ?? []
    skills = try c.decodeIfPresent([SkillRecord].self, forKey: .skills) ?? []
    plugins = try c.decodeIfPresent([PluginRecord].self, forKey: .plugins) ?? []
    quickPrompts = try c.decodeIfPresent([QuickPromptRecord].self, forKey: .quickPrompts) ?? defaultQuickPrompts()
    siteAdapterOverrides = try c.decodeIfPresent([SiteAdapterConfig].self, forKey: .siteAdapterOverrides) ?? []
    settings = try c.decodeIfPresent(AppSettings.self, forKey: .settings) ?? defaultSettings()
    autoApproveLog = try c.decodeIfPresent([AutoApproveLogEntry].self, forKey: .autoApproveLog) ?? []
  }
}

struct ManagerSnapshot: Codable {
  var platform: String
  var appVersion: String
  var activeSection: String
  var accounts: [MuseAccountRecord]
  var activeAccountId: String?
  var warmAccountIds: [String]
  var accountErrors: [AccountPageError]
  var accountBotStates: [AccountBotState]
  var syncingAccountIds: [String]
  var groupChats: [GroupChatRecord]
  var activeGroupId: String?
  var externalAgents: [ExternalAgentRecord]
  var skills: [SkillRecord]
  var plugins: [PluginRecord]
  var quickPrompts: [QuickPromptRecord]
  var siteAdapters: SiteAdaptersSnapshot
  var settings: AppSettings
  var globalShortcutActive: Bool
  var globalShortcutError: String?
  var notice: String?
  var userDataDir: String
  var skillsDir: String
  var updateState: UpdateState
  var downloads: [DownloadItemRecord]
  var relayState: RelayState
  var autoApproveLog: [AutoApproveLogEntry]
}

func defaultQuickPrompts() -> [QuickPromptRecord] {
  [
    QuickPromptRecord(id: "qp-summary", label: "Summarize key points", content: "Summarize the above into 3–5 key takeaways, and list suggested next steps."),
    QuickPromptRecord(id: "qp-verify", label: "Verify sources", content: "Check the key facts, figures, and original sources behind the conclusions above, and flag anything questionable."),
    QuickPromptRecord(id: "qp-table", label: "Convert to table", content: "Organize the above information into a clear, structured Markdown comparison table highlighting the key differences."),
    QuickPromptRecord(id: "qp-deep", label: "Go deeper", content: "Based on the conclusions above, dig deeper into the underlying causes, potential risks, and actionable solutions."),
  ]
}

func nowMs() -> Int64 {
  Int64(Date().timeIntervalSince1970 * 1000.0)
}

func slugifySkillName(_ name: String) -> String {
  let lower = name.trimmingCharacters(in: .whitespacesAndNewlines).lowercased()
  let replaced = lower.replacingOccurrences(
    of: "[^a-z0-9\\u{4e00}-\\u{9fa5}_-]+",
    with: "-",
    options: .regularExpression
  ).trimmingCharacters(in: CharacterSet(charactersIn: "-"))
  return replaced.isEmpty ? "skill" : String(replaced.prefix(32))
}

func defaultSettings() -> AppSettings {
  AppSettings(
    theme: "system",
    minimizeToTray: true,
    globalShortcut: "CommandOrControl+Shift+M",
    autoApprove: false,
    isolateSameProxyKeepAlive: false,
    sameProxyWarmLimit: 2,
    pauseBackgroundConnections: true,
    silentSyncIntervalMins: 15,
    skillsWatchDir: "",
    webdav: WebDavConfig(url: "", username: "", password: "", filename: "muse-switcher-sync.musebackup")
  )
}

func defaultSkills(_ ts: Int64 = nowMs()) -> [SkillRecord] {
  [
    SkillRecord(
      id: "preset-concise-zh",
      name: "Ultra-Concise Chinese",
      slug: "concise",
      description: "Keep replies to conclusions and key points only — no pleasantries or preamble.",
      category: "General",
      content: "Always reply in Simplified Chinese; give the conclusion, key evidence, and actionable plan directly — no pleasantries or redundant preamble.",
      enabled: true,
      scope: "global",
      sourcePath: nil,
      pluginId: nil,
      updatedAtMs: ts
    ),
    SkillRecord(
      id: "preset-arch-review",
      name: "Architecture & Risk Review",
      slug: "arch-review",
      description: "Review from four angles: stability, edge cases, security, and performance.",
      category: "Engineering",
      content: "When analysing a technical design, first check edge cases, race conditions, permission security, and resource usage; state the trade-offs, potential risks, and actionable fixes clearly.",
      enabled: false,
      scope: "global",
      sourcePath: nil,
      pluginId: nil,
      updatedAtMs: ts
    ),
    SkillRecord(
      id: "preset-fact-check",
      name: "Cross-check Facts",
      slug: "fact-check",
      description: "First point out flaws in earlier messages or assumptions, then add new conclusions.",
      category: "Review",
      content: "If the shared context or earlier members' messages contain factual errors, logical contradictions, flawed assumptions, or omissions, point them out and correct them one by one before giving your supplementary judgment.",
      enabled: false,
      scope: "group_chat",
      sourcePath: nil,
      pluginId: nil,
      updatedAtMs: ts
    ),
    SkillRecord(
      id: "preset-deep-research",
      name: "In-depth Research Report",
      slug: "research",
      description: "Structured output: background, multi-dimensional comparison tables, key conclusions, and source citations.",
      category: "Research",
      content: "Answer as a structured research report: 1) Key conclusions summary (max 3); 2) Comparison table across key dimensions; 3) Risks and blind spots; 4) Recommended next steps.",
      enabled: false,
      scope: "global",
      sourcePath: nil,
      pluginId: nil,
      updatedAtMs: ts
    ),
    SkillRecord(
      id: "preset-code-refactor",
      name: "Code Refactoring Expert",
      slug: "refactor",
      description: "Focus on readability, modularity, type safety, and minimal changes.",
      category: "Engineering",
      content: "When reviewing or refactoring code, follow the minimal-change principle: first eliminate hidden bugs, edge-case flaws, and duplicated logic; keep interfaces backward compatible, and include notes on key changes and testing suggestions.",
      enabled: false,
      scope: "muse_chat",
      sourcePath: nil,
      pluginId: nil,
      updatedAtMs: ts
    ),
  ]
}

func defaultBuiltinPlugins(_ ts: Int64 = nowMs()) -> [PluginRecord] {
  [
    PluginRecord(
      id: "builtin-auto-approve",
      name: "Auto-approve Tool Permissions",
      version: "1.0.0",
      description: "Per-account opt-in (off by default): choose Filtered or Full in an account's settings and only that account auto-clicks one-time tool “Allow” buttons. Filtered keeps payment, sending mail/messages to people, pure deletes, passwords and anything ambiguous manual; Full allows every standard one-time Allow card. “Always allow” is never clicked in either mode. This plugin toggle does not enable it; it only carries the cooldown / extra danger-word config.",
      author: "Muse Switcher",
      builtin: true,
      enabled: false,
      category: "automation",
      config: [
        "preferSingleAllow": .bool(true),
        "cooldownMs": .int(4000),
        "extraDangerKeywords": .string(""),
      ],
      customCss: nil,
      slashCommands: nil,
      webhooks: nil,
      bundledSkills: nil,
      updatedAtMs: ts
    ),
    PluginRecord(
      id: "builtin-quick-skill-palette",
      name: "In-page Skill Shortcuts (/slash)",
      version: "1.0.0",
      description: "Type / in the Muse composer to trigger autocomplete for global Skills and plugin shortcuts, expand a skill template with one click, and inject shortcuts from the top bar.",
      author: "Muse Switcher",
      builtin: true,
      enabled: true,
      category: "prompt",
      config: ["triggerPrefix": .string("/")],
      customCss: nil,
      slashCommands: [
        PluginSlashCommand(
          command: "summary",
          title: "Summarize key points",
          description: "Distill the current content into 3–5 key conclusions",
          template: "Summarize the following into 3–5 key conclusions, and list the to-dos:\n\n{{input}}"
        ),
        PluginSlashCommand(
          command: "translate",
          title: "Chinese–English Translation",
          description: "Auto-detect the language and give a natural, fluent translation",
          template: "Translate the following naturally and fluently (Chinese to English; other languages to Simplified Chinese), keeping terminology accurate:\n\n{{input}}"
        ),
      ],
      webhooks: nil,
      bundledSkills: nil,
      updatedAtMs: ts
    ),
    PluginRecord(
      id: "builtin-conversation-exporter",
      name: "Export Muse Chat to Markdown",
      version: "1.0.0",
      description: "Extract the full message history of the current Muse conversation and export it as a structured Markdown file.",
      author: "Muse Switcher",
      builtin: true,
      enabled: true,
      category: "automation",
      config: ["includeTimestamp": .bool(true)],
      customCss: nil,
      slashCommands: nil,
      webhooks: nil,
      bundledSkills: nil,
      updatedAtMs: ts
    ),
    PluginRecord(
      id: "builtin-custom-theme-css",
      name: "Muse Page Layout & Style Enhancements",
      version: "1.0.0",
      description: "Safely inject custom CSS into the Muse page (e.g. wide chat, compact layout, hiding redundant banners).",
      author: "Muse Switcher",
      builtin: true,
      enabled: false,
      category: "ui",
      config: ["wideChat": .bool(true)],
      customCss: "/* Muse 宽屏阅读增强 */\nmain [class*='max-w-'] { max-width: 1080px !important; }",
      slashCommands: nil,
      webhooks: nil,
      bundledSkills: nil,
      updatedAtMs: ts
    ),
    PluginRecord(
      id: "builtin-quota-keepalive",
      name: "Background Keep-alive & Quota Auto-check",
      version: "1.0.0",
      description: "Periodically check the session validity and subscription/extra quota of signed-in Muse accounts, with background warm-up for instant switching and optional same-proxy isolation.",
      author: "Muse Switcher",
      builtin: true,
      enabled: true,
      category: "automation",
      config: ["intervalMins": .int(15), "isolateSameProxy": .bool(false)],
      customCss: nil,
      slashCommands: nil,
      webhooks: nil,
      bundledSkills: nil,
      updatedAtMs: ts
    ),
  ]
}

func ensureBuiltinPlugins(_ existing: [PluginRecord]) -> [PluginRecord] {
  let defaults = defaultBuiltinPlugins()
  var byId: [String: PluginRecord] = [:]
  for p in existing { byId[p.id] = p }
  var out: [PluginRecord] = []
  for def in defaults {
    if var prev = byId.removeValue(forKey: def.id) {
      prev.builtin = true
      for (k, v) in def.config where prev.config[k] == nil {
        prev.config[k] = v
      }
      out.append(prev)
    } else {
      out.append(def)
    }
  }
  for custom in existing where !custom.builtin {
    out.append(custom)
  }
  return out
}

func builtinSiteAdapters() -> [SiteAdapterConfig] {
  [
    SiteAdapterConfig(
      id: "muse",
      name: "Muse · Meta",
      hostPatterns: ["muse.ai", "*.muse.ai"],
      composerSelectors: ["textarea[placeholder*=\"消息\"]", "textarea[placeholder*=\"Message\" i]", "textarea"],
      sendButtonSelectors: ["button[aria-label*=\"发送\"]", "button[title*=\"发送\"]", "button[aria-label*=\"Send\" i]", "button[type=\"submit\"]"],
      stopButtonSelectors: ["button[aria-label*=\"停止\"]", "button[aria-label*=\"Stop\" i]", "button[data-testid*=\"stop\" i]"],
      messageListSelectors: ["[data-testid=\"message-list\"]"],
      assistantMessageSelectors: ["[data-message-author-role=\"assistant\"]", "[data-testid*=\"assistant\" i]"],
      newChatSelectors: ["button[aria-label*=\"新对话\"]", "button[aria-label*=\"New chat\" i]", "a[aria-label*=\"New chat\" i]"],
      newChatUrl: "https://muse.ai/",
      threadUrlPatterns: ["/c/", "/chat/", "/thread/", "/s/"],
      transientStatusWords: [
        "正在预热", "预热中", "空闲中", "已连接", "连接中", "正在连接", "仍在发送中", "发送中",
        "努力工作中", "工作中", "努力思考中", "检索中", "正在检索", "正在回复", "回复中",
        "正在分析", "分析中", "正在查询", "查询中", "正在处理", "处理中", "正在生成", "生成中",
        "正在准备", "准备中", "搜索中", "正在搜索", "正在搜索网页", "正在联网搜索",
        "Researching channels", "Researching", "Searching", "加载中", "待命中",
      ],
      chatApiPatterns: ["/api/", "/events", "/chat", "/view"],
      preferEnterSubmit: false,
      asyncAgent: true
    ),
    SiteAdapterConfig(
      id: "generic",
      name: "Generic Adapter Fallback",
      hostPatterns: ["*"],
      composerSelectors: ["textarea", "[contenteditable=\"true\"]", "[role=\"textbox\"]"],
      sendButtonSelectors: ["button[data-testid*=\"send\" i]", "button[aria-label*=\"Send\" i]", "button[aria-label*=\"发送\"]", "button[type=\"submit\"]"],
      stopButtonSelectors: ["button[aria-label*=\"Stop\" i]", "button[aria-label*=\"停止\"]", "button[data-testid*=\"stop\" i]", "[aria-busy=\"true\"]"],
      messageListSelectors: ["[data-testid=\"message-list\"]", "[data-testid*=\"chat-messages\" i]"],
      assistantMessageSelectors: ["[data-message-author-role=\"assistant\"]", "[data-role=\"assistant\"]"],
      newChatSelectors: ["button[aria-label*=\"New chat\" i]", "button[aria-label*=\"新对话\"]"],
      newChatUrl: nil,
      threadUrlPatterns: ["/c/", "/chat/", "/app/", "/s/", "cid="],
      transientStatusWords: [],
      chatApiPatterns: ["/api/", "/chat", "/conversation", "/completion", "/stream"],
      preferEnterSubmit: false,
      asyncAgent: false
    ),
  ]
}

func mergeSiteAdapters(_ overrides: [SiteAdapterConfig]) -> [SiteAdapterConfig] {
  var result = builtinSiteAdapters()
  for ov in overrides {
    if let idx = result.firstIndex(where: { $0.id == ov.id }) {
      result[idx] = ov
    } else if let gIdx = result.firstIndex(where: { $0.id == "generic" }) {
      result.insert(ov, at: gIdx)
    } else {
      result.append(ov)
    }
  }
  return result
}

func resolveAdapterForHost(_ overrides: [SiteAdapterConfig], host: String) -> SiteAdapterConfig {
  let h = host.trimmingCharacters(in: .whitespacesAndNewlines).lowercased()
  let adapters = mergeSiteAdapters(overrides)
  for a in adapters where a.id != "generic" {
    for pat in a.hostPatterns {
      let p = pat.trimmingCharacters(in: .whitespacesAndNewlines).lowercased()
      if p == "*" { return a }
      if p.hasPrefix("*.") {
        let suf = String(p.dropFirst(2))
        if h == suf || h.hasSuffix(".\(suf)") { return a }
      } else if h == p {
        return a
      }
    }
  }
  return adapters.first(where: { $0.id == "generic" }) ?? builtinSiteAdapters()[1]
}

enum StorePersistence {
  static func createDefaultStore() -> MuseStoreFile {
    let ts = nowMs()
    return MuseStoreFile(
      version: 3,
      accounts: [],
      lastActiveAccountId: nil,
      groupChats: [],
      externalAgents: [],
      skills: defaultSkills(ts),
      plugins: defaultBuiltinPlugins(ts),
      siteAdapterOverrides: [],
      settings: defaultSettings()
    )
  }

  static func load(from url: URL) -> MuseStoreFile {
    guard let data = try? Data(contentsOf: url),
          var parsed = try? JSONDecoder().decode(MuseStoreFile.self, from: data) else {
      return createDefaultStore()
    }
    parsed.plugins = ensureBuiltinPlugins(parsed.plugins)
    if parsed.skills.isEmpty { parsed.skills = defaultSkills() }
    var migrated = false
    if parsed.version < 2 {
      parsed.version = 2
      parsed.settings.isolateSameProxyKeepAlive = false
      if let kIdx = parsed.plugins.firstIndex(where: { $0.id == "builtin-quota-keepalive" }) {
        parsed.plugins[kIdx].config["isolateSameProxy"] = .bool(false)
      }
      migrated = true
    }
    if parsed.version < 3 {
      parsed.version = 3
      parsed.settings.sameProxyWarmLimit = parsed.settings.isolateSameProxyKeepAlive ? 1 : 2
      parsed.settings.pauseBackgroundConnections = true
      migrated = true
    }
    // v1.7.6: auto-approve is per-account opt-in only. The old global
    // switch (settings.autoApprove / plugin enabled) no longer enables
    // anything; force it off so no account auto-approves until the user
    // marks that account. Plugin config (cooldown, extra danger words)
    // still applies to marked accounts.
    parsed.settings.autoApprove = false
    if let idx = parsed.plugins.firstIndex(where: { $0.id == "builtin-auto-approve" }) {
      parsed.plugins[idx].enabled = false
    }
    for i in parsed.accounts.indices {
      if parsed.accounts[i].authState == "authenticated" && parsed.accounts[i].alias.hasPrefix("Account awaiting sign-in") {
        let fallback = parsed.accounts[i].alias.replacingOccurrences(of: "Account awaiting sign-in", with: "Muse Account")
        parsed.accounts[i].alias = parsed.accounts[i].email ?? parsed.accounts[i].displayName ?? fallback
        parsed.accounts[i].autoAlias = true
      }
    }
    if migrated {
      saveAtomic(parsed, to: url)
    }
    return parsed
  }

  static func saveAtomic(_ store: MuseStoreFile, to url: URL) {
    let dir = url.deletingLastPathComponent()
    try? FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
    let encoder = JSONEncoder()
    encoder.outputFormatting = [.prettyPrinted, .sortedKeys]
    guard let data = try? encoder.encode(store) else { return }
    let tmp = dir.appendingPathComponent(".muse-store.tmp.\(UUID().uuidString)")
    do {
      try data.write(to: tmp, options: .atomic)
      if FileManager.default.fileExists(atPath: url.path) {
        _ = try FileManager.default.replaceItemAt(url, withItemAt: tmp)
      } else {
        try FileManager.default.moveItem(at: tmp, to: url)
      }
    } catch {
      try? FileManager.default.removeItem(at: tmp)
    }
  }
}
