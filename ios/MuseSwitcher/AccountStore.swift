import Foundation
import Security

/// The source of truth for accounts. Persists to accounts.json in
/// Application Support on every change.
@MainActor
final class AccountStore: ObservableObject {
    @Published var accounts: [MuseAccount] = []
    @Published var selection: SidebarSelection? = .dashboard
    /// Audit log of auto-approved clicks (newest last, capped at 100).
    @Published private(set) var autoApproveLog: [AutoApproveLogEntry] = []

    private let fileURL: URL
    private let autoApproveLogURL: URL
    private let selectionKey = "muse-switcher-selected-account"

    init() {
        let support = FileManager.default.urls(for: .applicationSupportDirectory, in: .userDomainMask).first!
        try? FileManager.default.createDirectory(at: support, withIntermediateDirectories: true)
        self.fileURL = support.appendingPathComponent("accounts.json")
        self.autoApproveLogURL = support.appendingPathComponent("auto-approve-log.json")
        load()
        if let data = try? Data(contentsOf: autoApproveLogURL),
           let decoded = try? JSONDecoder().decode([AutoApproveLogEntry].self, from: data) {
            autoApproveLog = decoded
        }
        if let raw = UserDefaults.standard.string(forKey: selectionKey),
           let uuid = UUID(uuidString: raw),
           accounts.contains(where: { $0.id == uuid }) {
            selection = .account(uuid)
        }
        // Lets WebViewManager mirror cookies after each page load without
        // every view having to hand it the store.
        WebViewManager.shared.attach(store: self)
    }

    // MARK: - Persistence

    private func load() {
        guard let data = try? Data(contentsOf: fileURL) else { return }
        guard let decoded = try? JSONDecoder().decode([MuseAccount].self, from: data) else { return }
        accounts = decoded
    }

    private func save() {
        guard let data = try? JSONEncoder().encode(accounts) else { return }
        try? data.write(to: fileURL, options: .atomic)
    }

    // MARK: - CRUD

    @discardableResult
    func addAccount(
        name: String,
        email: String? = nil,
        cookies: [StoredCookie] = [],
        proxy: AccountProxySettings? = nil,
        proxyPassword: String? = nil
    ) -> MuseAccount {
        let color = accountPalette[accounts.count % accountPalette.count]
        let account = MuseAccount(
            name: name, email: email, colorHex: color, cookies: cookies, proxy: proxy)
        accounts.append(account)
        save()
        // The password goes to the Keychain under the new account's
        // UUID, never into accounts.json (see MuseAccount.proxy).
        if let proxyPassword, !proxyPassword.isEmpty {
            ProxyKeychain.save(password: proxyPassword, accountID: account.id)
        }
        return account
    }

    /// Saves (or clears, with nil) one account's proxy. The password
    /// change is applied to the Keychain first; if that fails nothing
    /// is saved and false is returned so the form can say so instead
    /// of leaving a proxy that can never authenticate.
    ///
    /// When the effective route changed, the account's live web view
    /// is discarded (its persistent data store — the login — is kept):
    /// a WKWebView's existing web-content process may keep using the
    /// old proxy route, so the next open rebuilds the view and the
    /// proxy is applied to the data store before anything loads,
    /// exactly like the desktop app recreating the view on a proxy
    /// change. ContentView detects the discarded view and recreates.
    @discardableResult
    func updateProxy(
        id: UUID,
        settings: AccountProxySettings?,
        passwordChange: ProxyPasswordChange
    ) -> Bool {
        guard let index = accounts.firstIndex(where: { $0.id == id }) else { return false }
        switch passwordChange {
        case .keep:
            break
        case .set(let password):
            guard ProxyKeychain.save(password: password, accountID: id) else { return false }
        case .remove:
            ProxyKeychain.delete(accountID: id)
        }
        let oldKey = accounts[index].proxy?.effectiveKey ?? "direct"
        accounts[index].proxy = settings
        save()
        let newKey = settings?.effectiveKey ?? "direct"
        if oldKey != newKey || passwordChange != .keep {
            WebViewManager.shared.discardWebView(for: id)
        }
        return true
    }

    /// Whether a proxy password is saved for this account, so the
    /// form can show "saved — leave blank to keep" without ever
    /// displaying the password itself.
    func hasProxyPassword(id: UUID) -> Bool {
        ProxyKeychain.load(accountID: id) != nil
    }

    func removeAccount(id: UUID) {
        removeAccounts(ids: [id])
    }

    /// Deletes several accounts in one pass — the only delete path, so a
    /// single delete and Manage accounts' Select mode can never drift.
    /// IDs that no longer exist are ignored.
    ///
    /// The order matters, even though everything here is synchronous on
    /// the main actor (so no async completion can interleave with it):
    ///
    /// 1. If the open account is going away, selection returns to the
    ///    dashboard first — through selectDashboard(), so the persisted
    ///    selection key is cleared too, not left pointing at a dead UUID.
    /// 2. The rows leave `accounts` and accounts.json is written once.
    ///    From here on a cookie save that was already in flight cannot
    ///    write anything back: updateCookies (and recordOpened) guard on
    ///    the account still existing.
    /// 3. Each account's live web view is discarded and its persistent
    ///    website data store purged — otherwise the login outlives the
    ///    account. Discarding also cancels any debounced cookie save.
    /// 4. Quota snapshots / refreshing state are forgotten and the disk
    ///    cache rewritten once; QuotaService tombstones the IDs, so a
    ///    quota read still in flight in a discarded web view cannot
    ///    publish (and re-cache) a snapshot for a deleted account.
    ///
    /// Account UUIDs are never reused, so nothing can inherit what a
    /// deleted account left behind.
    func removeAccounts(ids: Set<UUID>) {
        let existing = Set(accounts.map { $0.id })
        let doomed = ids.intersection(existing)
        guard !doomed.isEmpty else { return }

        if case let .account(selectedID) = selection, doomed.contains(selectedID) {
            selectDashboard()
        }
        accounts.removeAll { doomed.contains($0.id) }
        save()
        for id in doomed {
            // The proxy password must not outlive the account either.
            ProxyKeychain.delete(accountID: id)
            WebViewManager.shared.purgeAccountData(for: id)
        }
        QuotaService.shared.forget(accountIDs: doomed)
    }

    /// Per-account auto-approve opt-in. Persists, then flips the flag in
    /// the account's live page (if any) so it takes effect immediately;
    /// a page loaded later gets the stored value at document start and
    /// again on navigation finish.
    func setAutoApprove(id: UUID, enabled: Bool, full: Bool = false) {
        guard let index = accounts.firstIndex(where: { $0.id == id }) else { return }
        accounts[index].autoApprove = enabled
        // Full only ever rides on an explicit ON; turning off clears it
        // so a later Filtered turn-on can never resurrect Full.
        accounts[index].autoApproveFull = enabled && full
        save()
        WebViewManager.shared.applyAutoApprove(
            accountID: id, enabled: enabled, full: enabled && full)
    }

    /// Appends drained page-side clicks to the audit log.
    func appendAutoApproveLog(_ entries: [AutoApproveLogEntry]) {
        guard !entries.isEmpty else { return }
        autoApproveLog.append(contentsOf: entries)
        if autoApproveLog.count > 100 {
            autoApproveLog.removeFirst(autoApproveLog.count - 100)
        }
        if let data = try? JSONEncoder().encode(autoApproveLog) {
            try? data.write(to: autoApproveLogURL, options: .atomic)
        }
    }

    func renameAccount(id: UUID, newName: String) {
        guard let index = accounts.firstIndex(where: { $0.id == id }) else { return }
        accounts[index].name = newName
        save()
    }

    func moveAccounts(fromOffsets: IndexSet, toOffset: Int) {
        accounts.move(fromOffsets: fromOffsets, toOffset: toOffset)
        save()
    }

    /// Updates the cookie mirror used for backup export.
    ///
    /// Guarded: the live persistent data store is the source of truth, and
    /// a read from it can legitimately come back empty or partial (web view
    /// still seeding, WebKit process restarted, page mid-redirect). Writing
    /// that over a good mirror is how a working login used to be lost, so:
    /// 1. a non-empty mirror is never replaced by an empty set;
    /// 2. if the mirror holds an auth cookie (non-empty value, name matched
    ///    by CookieSync.isAuthCookieName) and the new set holds none at all,
    ///    the new set is refused.
    /// A set that still has some auth cookie is accepted, so normal server
    /// cookie rotation keeps flowing into the mirror. Side effect, accepted
    /// on purpose: logging out inside the web page does not clear the mirror
    /// (delete the account for that).
    func updateCookies(id: UUID, cookies: [StoredCookie]) {
        guard let index = accounts.firstIndex(where: { $0.id == id }) else { return }
        let existing = accounts[index].cookies
        if cookies.isEmpty && !existing.isEmpty { return }
        let hasAuth = { (set: [StoredCookie]) in
            set.contains { !$0.value.isEmpty && CookieSync.isAuthCookieName($0.name) }
        }
        if hasAuth(existing) && !hasAuth(cookies) { return }
        // Only write when something actually changed, to avoid disk churn.
        if existing != cookies {
            accounts[index].cookies = cookies
            save()
        }
    }

    func recordOpened(id: UUID) {
        guard let index = accounts.firstIndex(where: { $0.id == id }) else { return }
        accounts[index].lastOpenedAt = Date()
        save()
    }

    func account(id: UUID) -> MuseAccount? {
        accounts.first { $0.id == id }
    }

    func selectAccount(id: UUID) {
        selection = .account(id)
        UserDefaults.standard.set(id.uuidString, forKey: selectionKey)
    }

    func selectDashboard() {
        selection = .dashboard
        UserDefaults.standard.removeObject(forKey: selectionKey)
    }
}

/// Proxy passwords in the iOS Keychain, one generic-password item per
/// account UUID. ThisDeviceOnly + AfterFirstUnlock: the password is
/// usable whenever the app runs after the phone's first unlock, is
/// never synced to iCloud, and does not migrate to a new phone in a
/// backup — re-entering it there is the safe failure mode. It is
/// deliberately not part of accounts.json or the plain cookie backup.
enum ProxyKeychain {
    private static let service = "com.fallahibagaskara.muse-switcher.proxy"

    private static func query(accountID: UUID) -> [String: Any] {
        [
            kSecClass as String: kSecClassGenericPassword,
            kSecAttrService as String: service,
            kSecAttrAccount as String: accountID.uuidString
        ]
    }

    @discardableResult
    static func save(password: String, accountID: UUID) -> Bool {
        let data = Data(password.utf8)
        var attributes = query(accountID: accountID)
        attributes[kSecValueData as String] = data
        attributes[kSecAttrAccessible as String] = kSecAttrAccessibleAfterFirstUnlockThisDeviceOnly
        let addStatus = SecItemAdd(attributes as CFDictionary, nil)
        if addStatus == errSecSuccess { return true }
        guard addStatus == errSecDuplicateItem else { return false }
        let update: [String: Any] = [
            kSecValueData as String: data,
            kSecAttrAccessible as String: kSecAttrAccessibleAfterFirstUnlockThisDeviceOnly
        ]
        return SecItemUpdate(query(accountID: accountID) as CFDictionary,
                             update as CFDictionary) == errSecSuccess
    }

    static func load(accountID: UUID) -> String? {
        var attributes = query(accountID: accountID)
        attributes[kSecReturnData as String] = true
        attributes[kSecMatchLimit as String] = kSecMatchLimitOne
        var item: CFTypeRef?
        guard SecItemCopyMatching(attributes as CFDictionary, &item) == errSecSuccess,
              let data = item as? Data else { return nil }
        return String(data: data, encoding: .utf8)
    }

    static func delete(accountID: UUID) {
        SecItemDelete(query(accountID: accountID) as CFDictionary)
    }
}
