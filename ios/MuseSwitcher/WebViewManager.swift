import Foundation
import Network
import Photos
import UIKit
import WebKit
import os

/// Owns one WKWebView per account. Each account has its own PERSISTENT
/// WKWebsiteDataStore keyed by the account UUID (iOS 17+), plus a desktop
/// user agent, so muse.ai serves the real desktop UI — Spaces, Library,
/// everything — just like the Mac app.
///
/// The persistent store is the source of truth for the login: WebKit writes
/// cookie rotations to disk itself, the moment the server sends them. The
/// cookies in accounts.json are only a guarded mirror for backup export.
///
/// Why this replaced the old design: every web view used to get
/// WKWebsiteDataStore.nonPersistent(), so the login existed only in memory
/// and in accounts.json, and accounts.json was rewritten from whatever
/// getAllCookies happened to return on switch/background — empty, partial,
/// or stale if the async read did not finish before suspension. One bad
/// read, or one server cookie rotation that never got saved, and the next
/// restore presented a dead session: "asked to log in again after a few
/// hours", while the same token imported fresh worked fine.
@MainActor
final class WebViewManager: ObservableObject {
    static let shared = WebViewManager()

    static let museURL = URL(string: "https://muse.ai")!
    static let desktopUserAgent = "Mozilla/5.0 (Macintosh; Intel Mac OS X 10_15_7) AppleWebKit/605.1.15 (KHTML, like Gecko) Version/18.2 Safari/605.1.15"

    private var webViews: [UUID: WKWebView] = [:]
    /// Accounts whose store check / seeding has finished. Cookies are never
    /// read back into the mirror before this, so a half-seeded store can
    /// never be saved over a good mirror.
    private var readyAccountIDs: Set<UUID> = []
    private var saveTasks: [UUID: Task<Void, Never>] = [:]
    /// The login popup currently on screen, if any, and the account web
    /// view that opened it (always the account's own web view, never
    /// another popup — presentPopup resolves the chain). Published so
    /// ContentView can overlay it full screen. A popup exists only while
    /// it is visible: closing it clears this same state, so a login can
    /// never disappear into a hidden window.
    @Published private(set) var popupWebView: WKWebView?
    @Published private(set) var popupHost: String?
    /// Download state for the banner in ContentView. WKWebView has no
    /// built-in download handling: without the WKDownloadDelegate in
    /// WebViewNavigationHandler, tapping a ZIP attachment in a chat did
    /// nothing at all — no file, no error. Finished files land in the
    /// app's Documents folder, which Info.plist exposes to the Files app
    /// (UIFileSharingEnabled), and the banner offers the share sheet so
    /// the file can be moved to iCloud/Files in one tap.
    @Published private(set) var downloadMessage: String?
    @Published private(set) var downloadedFileURL: URL?

    func downloadDidStart(name: String) {
        downloadedFileURL = nil
        downloadMessage = "Downloading \(name)…"
    }
    func downloadDidProgress(name: String, fraction: Double) {
        downloadMessage = "Downloading \(name)… \(Int(fraction * 100))%"
    }
    /// A finished download is already in Documents (Files) — that copy
    /// is the fallback and is never removed here. Images/videos are
    /// ALSO added to Photos, which is where the user looks for them;
    /// a denied Photos permission or a format Photos refuses leaves
    /// the Files copy plus the banner's Share button (Share → Save
    /// Image/Video) and says so, instead of failing silently. The
    /// add-only authorization needs NSPhotoLibraryAddUsageDescription
    /// in Info.plist: without it iOS kills the app the moment Photos
    /// is touched, which is exactly what WebKit's own long-press
    /// "Save to Photos" did before that key existed.
    func downloadDidFinish(fileURL: URL) {
        downloadedFileURL = fileURL
        let name = fileURL.lastPathComponent
        guard let kind = WebViewNavigationHandler.mediaKind(
            forExtension: fileURL.pathExtension) else {
            downloadMessage = "Saved \(name) — in Files › On My iPhone › Muse Switcher"
            return
        }
        downloadMessage = "Saved \(name) — adding to Photos…"
        PHPhotoLibrary.requestAuthorization(for: .addOnly) { status in
            Task { @MainActor in
                // A newer download (or a dismiss) owns the banner now.
                guard self.downloadedFileURL == fileURL else { return }
                switch status {
                case .authorized, .limited:
                    self.addToPhotos(fileURL: fileURL, kind: kind)
                case .denied, .restricted:
                    self.downloadMessage = "Saved \(name) in Files › On My iPhone › Muse Switcher — Photos access is off, so it was not added to Photos. Use Share, or turn on Photos access in Settings."
                default:
                    self.downloadMessage = "Saved \(name) in Files › On My iPhone › Muse Switcher — could not add it to Photos. Use Share to save it manually."
                }
            }
        }
    }

    private func addToPhotos(fileURL: URL, kind: WebViewNavigationHandler.MediaKind) {
        let name = fileURL.lastPathComponent
        PHPhotoLibrary.shared().performChanges({
            let request = PHAssetCreationRequest.forAsset()
            request.addResource(
                with: kind == .video ? .video : .photo,
                fileURL: fileURL,
                options: nil)
        }) { success, error in
            Task { @MainActor in
                guard self.downloadedFileURL == fileURL else { return }
                if success {
                    self.downloadMessage = "Saved \(name) to Photos — also in Files › On My iPhone › Muse Switcher"
                } else {
                    let reason = error?.localizedDescription ?? "Photos refused this file"
                    self.downloadMessage = "Saved \(name) in Files › On My iPhone › Muse Switcher — not added to Photos (\(reason)). Use Share to save it manually."
                }
            }
        }
    }
    func downloadDidFail(name: String, error: Error) {
        downloadedFileURL = nil
        downloadMessage = "Download failed (\(name)): \(error.localizedDescription)"
    }
    func dismissDownloadMessage() {
        downloadMessage = nil
        downloadedFileURL = nil
    }
    private var popupOpener: WKWebView?
    private let navigationHandler = WebViewNavigationHandler()
    private weak var accountStore: AccountStore?

    private init() {}

    /// Called once by AccountStore.init, so page-load saves know where the
    /// mirror lives. Weak: the store owns the app's lifetime, not us.
    func attach(store: AccountStore) {
        accountStore = store
    }

    // MARK: - Per-account proxy

    /// The account's proxy as WebKit wants it: empty (direct, system
    /// settings) unless the account has an active, well-formed proxy.
    /// The password comes from the Keychain at apply time and is
    /// handed to ProxyConfiguration via applyCredential — it is never
    /// embedded in a URL or written to disk by this app.
    static func proxyConfigurations(for account: MuseAccount) -> [ProxyConfiguration] {
        guard let settings = account.proxy, settings.isActive else { return [] }
        let password = settings.username == nil
            ? nil : ProxyKeychain.load(accountID: account.id)
        guard let configuration = makeProxyConfiguration(settings: settings, password: password)
        else { return [] }
        return [configuration]
    }

    /// Builds one ProxyConfiguration from settings + password, or nil
    /// when the port cannot be represented (validation already keeps
    /// it in 1...65535, so nil here means hand-edited data).
    static func makeProxyConfiguration(
        settings: AccountProxySettings,
        password: String?
    ) -> ProxyConfiguration? {
        guard (1...65535).contains(settings.port),
              let port = NWEndpoint.Port(rawValue: UInt16(settings.port)) else {
            return nil
        }
        let endpoint = NWEndpoint.hostPort(
            host: NWEndpoint.Host(settings.host), port: port)
        var configuration: ProxyConfiguration
        switch settings.type {
        case .socks5:
            configuration = ProxyConfiguration(socksv5Proxy: endpoint)
        case .http:
            // tlsOptions nil = plain HTTP CONNECT to the proxy; the
            // TLS to muse.ai is built inside that tunnel.
            configuration = ProxyConfiguration(httpCONNECTProxy: endpoint, tlsOptions: nil)
        }
        if let username = settings.username, let password {
            configuration.applyCredential(username: username, password: password)
        }
        return configuration
    }

    /// Desktop-parity "Test connection": one HEAD request to muse.ai
    /// through the entered proxy (not the saved one), so the form can
    /// prove the endpoint + credentials before saving. URLSession
    /// with the same ProxyConfiguration the web view will use.
    static func testProxy(settings: AccountProxySettings, password: String?) async -> String {
        guard let configuration = makeProxyConfiguration(settings: settings, password: password)
        else {
            return "Proxy unavailable (the host or port is not usable)"
        }
        let sessionConfiguration = URLSessionConfiguration.ephemeral
        sessionConfiguration.proxyConfigurations = [configuration]
        sessionConfiguration.timeoutIntervalForRequest = 8
        sessionConfiguration.timeoutIntervalForResource = 10
        let session = URLSession(configuration: sessionConfiguration)
        defer { session.invalidateAndCancel() }
        var request = URLRequest(url: museURL)
        request.httpMethod = "HEAD"
        let start = Date()
        do {
            let (_, response) = try await session.data(for: request)
            let ms = Int(Date().timeIntervalSince(start) * 1000)
            let code = (response as? HTTPURLResponse)?.statusCode ?? 200
            return "Proxy reachable · \(ms) ms (HTTP \(code))"
        } catch {
            let ms = Int(Date().timeIntervalSince(start) * 1000)
            return "Proxy unavailable (\(error.localizedDescription), took \(ms) ms)"
        }
    }

    // MARK: - Web views

    /// Returns the account's web view, creating it on first use.
    ///
    /// First creation checks the account's persistent cookie store before
    /// loading anything:
    /// - store empty (account from before this update, or freshly imported
    ///   with a new UUID): seed it from the accounts.json cookies, wait for
    ///   every setCookie to finish, then load;
    /// - store already has cookies: they are live and possibly newer than
    ///   the mirror (server rotation), so none of them is overwritten. Only
    ///   cookies that are MISSING from the store are filled in from the
    ///   mirror — session-only cookies are not guaranteed to survive an
    ///   app relaunch even in a persistent store, and without this a session-cookie login
    ///   would be lost on the next launch while analytics cookies made the
    ///   store look "non-empty". Expired mirror cookies are never seeded.
    /// Either way the first load happens only after seeding completes.
    func webView(for account: MuseAccount) -> WKWebView {
        if let existing = webViews[account.id] {
            return existing
        }
        let config = WKWebViewConfiguration()
        let dataStore = WKWebsiteDataStore(forIdentifier: account.id)
        // Per-account proxy (desktop parity): set on THIS account's
        // data store before the web view exists or loads anything, so
        // the first request — sign-in included — already leaves via
        // the account's own exit IP. Login popups reuse the opener's
        // data store object (makePopup), so they inherit the proxy;
        // group-chat members each have their own store, so concurrent
        // turns keep separate routes. allowFailover stays at its
        // default false: a dead proxy fails the load instead of
        // silently falling back to the phone's real IP.
        dataStore.proxyConfigurations = Self.proxyConfigurations(for: account)
        config.websiteDataStore = dataStore
        // Ask for the desktop site, not the mobile one.
        config.defaultWebpagePreferences.preferredContentMode = .desktop
        config.allowsInlineMediaPlayback = true
        config.userContentController.addUserScript(WKUserScript(
            source: QuotaService.userScriptSource,
            injectionTime: .atDocumentStart,
            forMainFrameOnly: false
        ))
        // Auto-approve watcher with THIS account's opt-in baked in. The
        // script itself refuses non-muse.ai pages; toggling the setting
        // later flips the flag live (applyAutoApprove) and every
        // navigation finish re-applies the stored value, so a stale
        // baked-in value can never outlive a toggle.
        config.userContentController.addUserScript(WKUserScript(
            source: AutoApproveScript.source(enabled: account.autoApprove, full: account.autoApproveFull),
            injectionTime: .atDocumentStart,
            forMainFrameOnly: true
        ))

        let webView = WKWebView(frame: .zero, configuration: config)
        webView.customUserAgent = Self.desktopUserAgent
        webView.navigationDelegate = navigationHandler
        webView.uiDelegate = navigationHandler
        webViews[account.id] = webView
        if !account.isLoggedIn {
            // Fresh / logged-out account: the next thing this view does
            // is sign in, so arm auth-flow containment for its first hop
            // off muse.ai, whatever IdP host that is.
            navigationHandler.armAuthFlow(webView)
        }

        prepareCookies(for: account, in: webView)
        return webView
    }

    /// Flips the auto-approve mode flags in the account's live page.
    /// No-op if the page is not alive; the next load picks up the
    /// stored value.
    func applyAutoApprove(accountID: UUID, enabled: Bool, full: Bool = false) {
        guard let webView = webViews[accountID] else { return }
        webView.evaluateJavaScript(
            "window.__museAutoApprove = \(enabled ? "true" : "false");"
                + "window.__museAutoApproveFull = \(enabled && full ? "true" : "false");",
            completionHandler: nil)
    }

    /// One native watcher tick for an account: re-assert the stored
    /// mode, tell the page whether the user is looking at it (only a
    /// hidden watcher page may open the Approvals panel itself), and
    /// scan now — JS timers in a hidden WKWebView can be throttled, so
    /// the native tick is what guarantees the scan runs. Never
    /// navigates or reloads the page.
    func scanAutoApprove(accountID: UUID, hidden: Bool) {
        guard let webView = webViews[accountID],
              let account = accountStore?.accounts.first(where: { $0.id == accountID }),
              account.autoApprove else { return }
        let js = "window.__museAutoApprove = true;"
            + "window.__museAutoApproveFull = \(account.autoApproveFull ? "true" : "false");"
            + "window.__museAutoApproveHidden = \(hidden ? "true" : "false");"
            + "if (typeof window.__museScanAutoApprove === 'function')"
            + " window.__museScanAutoApprove();"
        webView.evaluateJavaScript(js, completionHandler: nil)
    }

    /// Drains the page-side auto-approve click queue into the audit log.
    /// Entries carry time + button label only; the account is added here.
    func drainAutoApproveLog(accountID: UUID) {
        guard let webView = webViews[accountID],
              let store = accountStore,
              let account = store.accounts.first(where: { $0.id == accountID }),
              account.autoApprove else { return }
        let js = "JSON.stringify((typeof window.__museAutoApproveDrainLog === 'function') ? window.__museAutoApproveDrainLog() : [])"
        webView.evaluateJavaScript(js) { result, _ in
            Task { @MainActor in
                guard let raw = result as? String,
                      let data = raw.data(using: .utf8),
                      let items = (try? JSONSerialization.jsonObject(with: data)) as? [[String: Any]],
                      !items.isEmpty else { return }
                let entries = items.map { item -> AutoApproveLogEntry in
                    let atMs = (item["at"] as? NSNumber)?.doubleValue ?? Date().timeIntervalSince1970 * 1000
                    let label = String(((item["label"] as? String) ?? "Allow").prefix(32))
                    return AutoApproveLogEntry(
                        accountID: accountID,
                        accountName: account.name,
                        at: Date(timeIntervalSince1970: atMs / 1000),
                        label: label)
                }
                store.appendAutoApproveLog(entries)
            }
        }
    }

    /// The account's web view if one is already alive; never creates one.
    func existingWebView(for accountID: UUID) -> WKWebView? {
        webViews[accountID]
    }

    /// Accounts that currently have a live web view.
    var liveAccountIDs: [UUID] {
        Array(webViews.keys)
    }

    /// Drops the account's web view from memory. The persistent data store
    /// (the login) is deliberately left alone, so this is safe for memory
    /// pressure as well as for deletion; purgeAccountData(for:) is the one
    /// that wipes the login, and AccountStore.removeAccount calls it.
    func discardWebView(for accountID: UUID) {
        saveTasks[accountID]?.cancel()
        saveTasks.removeValue(forKey: accountID)
        // Leave the registry first: every async callback (cookie seeding,
        // navigation finished, the delayed quota retry, a cookie save
        // already in flight) checks identity against it and turns into a
        // no-op from here on.
        let webView = webViews.removeValue(forKey: accountID)
        readyAccountIDs.remove(accountID)
        // A login popup opened by this account dies with it: its store
        // is the account's store, and a popup without an account behind
        // it would be a window onto a login that no longer belongs to
        // anyone.
        if let webView, popupOpener === webView, let popup = popupWebView {
            dismissPopup(popup)
        }
        guard let webView = webView else { return }
        webView.stopLoading()
        // Unload the page, not just stop it. Something else may still
        // retain this web view for a while (ContentView keeps the last
        // opened one so reopening is instant, a quota read in flight
        // captures it), and a merely-stopped muse.ai page keeps its JS,
        // timers and session alive in memory — able to write cookies or
        // local storage back into a data store that purgeAccountData is
        // about to wipe, and to answer quota reads for a deleted account.
        // about:blank tears the page down; its navigation-finished
        // callback finds no registry entry and does nothing.
        if let blank = URL(string: "about:blank") {
            webView.load(URLRequest(url: blank))
        }
    }

    /// Deletes everything the account left on disk: cookies, local storage,
    /// caches. Called by AccountStore.removeAccount.
    ///
    /// Uses removeData(ofTypes:modifiedSince:) rather than the iOS 17
    /// WKWebsiteDataStore.remove(forIdentifier:) — removeData's signature is
    /// long-standing and certain, and this code is written where it cannot
    /// be compiled. The empty store directory for that UUID stays behind;
    /// account UUIDs are never reused, so nothing can inherit it.
    func purgeAccountData(for accountID: UUID) {
        discardWebView(for: accountID)
        let store = WKWebsiteDataStore(forIdentifier: accountID)
        store.proxyConfigurations = []
        store.removeData(
            ofTypes: WKWebsiteDataStore.allWebsiteDataTypes(),
            modifiedSince: .distantPast
        ) {}
    }

    // MARK: - Seeding

    private func prepareCookies(for account: MuseAccount, in webView: WKWebView) {
        let cookieStore = webView.configuration.websiteDataStore.httpCookieStore
        cookieStore.getAllCookies { liveCookies in
            Task { @MainActor in
                // Deleted or discarded while we were looking: do nothing,
                // and in particular do not resurrect a purged store.
                guard self.webViews[account.id] === webView else { return }

                let liveKeys = Set(liveCookies.map {
                    Self.cookieKey(domain: $0.domain, path: $0.path, name: $0.name)
                })
                let now = Date().timeIntervalSince1970
                let missing = account.cookies.filter { stored in
                    if let expires = stored.expiresDate, stored.session != true, expires <= now {
                        return false
                    }
                    let key = Self.cookieKey(domain: stored.domain, path: stored.path, name: stored.name)
                    return !liveKeys.contains(key)
                }

                let group = DispatchGroup()
                for stored in missing {
                    guard let cookie = CookieSync.httpCookie(from: stored) else { continue }
                    group.enter()
                    cookieStore.setCookie(cookie) {
                        group.leave()
                    }
                }
                group.notify(queue: .main) {
                    Task { @MainActor in
                        guard self.webViews[account.id] === webView else { return }
                        self.readyAccountIDs.insert(account.id)
                        webView.load(URLRequest(url: Self.museURL))
                    }
                }
            }
        }
    }

    /// Identity of a cookie for the "is it already live?" check, normalised
    /// so a mirror entry cannot slip past and overwrite a live cookie: a
    /// __Host- cookie imported as ".muse.ai" lives in WebKit as
    /// "muse.ai" with Path=/, and the two must count as the same cookie.
    private static func cookieKey(domain: String, path: String, name: String) -> String {
        let host = String(domain.lowercased().drop(while: { $0 == "." }))
        let effectivePath = name.hasPrefix("__Host-") ? "/" : (path.isEmpty ? "/" : path)
        return "\(host)|\(effectivePath)|\(name)"
    }

    // MARK: - Cookie mirror

    /// Reads the live cookies out of an account's web view into the mirror.
    /// No-op until that account's seeding has finished; the value guards
    /// (never empty-over-good, never lose every auth cookie) live in
    /// AccountStore.updateCookies.
    func saveCookies(for accountID: UUID, into store: AccountStore) {
        saveCookies(for: accountID, into: store, completion: {})
    }

    private func saveCookies(for accountID: UUID, into store: AccountStore, completion: @escaping () -> Void) {
        guard readyAccountIDs.contains(accountID), let webView = webViews[accountID] else {
            completion()
            return
        }
        webView.configuration.websiteDataStore.httpCookieStore.getAllCookies { cookies in
            Task { @MainActor in
                // Deleted or discarded while the read was in flight: drop
                // the result instead of mirroring it. AccountStore
                // .updateCookies already refuses unknown accounts, so
                // this is the second lock on the same door — a save that
                // started before a delete can never write the account
                // back into accounts.json.
                guard self.webViews[accountID] === webView else {
                    completion()
                    return
                }
                // Sorted, because getAllCookies order is not stable and an
                // unsorted mirror would look "changed" on every page load.
                let stored = cookies.map(CookieSync.storedCookie(from:)).sorted {
                    ($0.domain, $0.path, $0.name) < ($1.domain, $1.path, $1.name)
                }
                store.updateCookies(id: accountID, cookies: stored)
                completion()
            }
        }
    }

    /// Saves cookies for every account that has a live web view, under a
    /// background task so the async cookie reads actually finish when this
    /// is called from scenePhase .background instead of being cut off by
    /// suspension.
    func saveAllCookies(into store: AccountStore) {
        let accountIDs = Array(webViews.keys)
        guard !accountIDs.isEmpty else { return }

        var taskID = UIBackgroundTaskIdentifier.invalid
        taskID = UIApplication.shared.beginBackgroundTask(withName: "Save Muse cookies") {
            if taskID != .invalid {
                UIApplication.shared.endBackgroundTask(taskID)
                taskID = .invalid
            }
        }
        let group = DispatchGroup()
        for accountID in accountIDs {
            group.enter()
            saveCookies(for: accountID, into: store) {
                group.leave()
            }
        }
        group.notify(queue: .main) {
            if taskID != .invalid {
                UIApplication.shared.endBackgroundTask(taskID)
                taskID = .invalid
            }
        }
    }

    /// Debounced mirror save after page loads: a navigation that rotates
    /// the session cookie is mirrored ~2 seconds later, and a burst of
    /// navigations collapses into one read.
    private func scheduleCookieSave(for accountID: UUID) {
        saveTasks[accountID]?.cancel()
        saveTasks[accountID] = Task { [weak self] in
            try? await Task.sleep(nanoseconds: 2_000_000_000)
            guard !Task.isCancelled, let self = self, let store = self.accountStore else { return }
            self.saveTasks[accountID] = nil
            self.saveCookies(for: accountID, into: store)
        }
    }

    // MARK: - Login popup

    /// Shows a login popup (Meta / Google / Apple sign-in) opened by an
    /// account's web view. The popup itself was already built from the
    /// opener's data store by WebViewNavigationHandler; this only puts it
    /// on screen. One popup at a time: a login flow never needs two, and
    /// a stale one is closed rather than stacked invisibly behind the
    /// new one. A popup whose opener is itself a popup (a second
    /// window.open from inside the login page) is re-rooted to the
    /// account's own web view, so closing it reloads the account, not
    /// the other popup.
    func presentPopup(_ popup: WKWebView, opener: WKWebView) {
        let rootOpener = (popupWebView === opener ? popupOpener : nil) ?? opener
        if let old = popupWebView, old !== popup {
            dismissPopup(old)
        }
        popupOpener = rootOpener
        popupHost = popup.url?.host
        popupWebView = popup
    }

    /// Closes the login popup. With reloadOpener the account's own web
    /// view reloads — used when the popup landed back on muse.ai, which
    /// means the login finished in the shared store, so the account now
    /// comes up logged in. The mirror is saved right away too, so the
    /// fresh session is on disk even if the app is backgrounded before
    /// the reload's debounced save runs.
    func dismissPopup(_ popup: WKWebView, reloadOpener: Bool = false) {
        guard popupWebView === popup else { return }
        navigationHandler.forgetPopup(popup)
        popup.stopLoading()
        popupWebView = nil
        popupHost = nil
        let opener = popupOpener
        popupOpener = nil
        if reloadOpener, let opener, webViews.values.contains(where: { $0 === opener }) {
            opener.reload()
            if let accountID = webViews.first(where: { $0.value === opener })?.key,
               let store = accountStore {
                saveCookies(for: accountID, into: store)
            }
        }
    }

    /// Called by WebViewNavigationHandler as the popup navigates, so the
    /// popup title shows the CURRENT host (anti-phishing under
    /// containment), not only the host at didFinish.
    func popupDidNavigate(_ popup: WKWebView, host: String?) {
        guard popupWebView === popup else { return }
        popupHost = host
    }

    // MARK: - Navigation

    /// Called by WebViewNavigationHandler on every finished navigation.
    /// The account is found by web view identity, so there is no second
    /// registry to keep in sync and no reference cycle.
    func navigationDidFinish(_ webView: WKWebView) {
        if webView === popupWebView {
            // Login popup only: show its host in the popup title so the
            // user can see they are on accounts.google.com / Meta, not a
            // spoofed page. No quota read, no cookie save — the popup is
            // not an account web view, and its store is the opener's.
            popupHost = webView.url?.host
            return
        }
        guard let accountID = webViews.first(where: { $0.value === webView })?.key else { return }
        if let account = accountStore?.accounts.first(where: { $0.id == accountID }),
           account.isLoggedIn {
            // A live session exists: sign-in is over, ordinary external
            // links go back to Safari.
            navigationHandler.disarmAuthFlow(webView)
        }
        scheduleCookieSave(for: accountID)
        // Re-apply the stored auto-approve opt-in (the document-start
        // script may carry a value baked in before a toggle).
        if let account = accountStore?.accounts.first(where: { $0.id == accountID }) {
            applyAutoApprove(accountID: accountID, enabled: account.autoApprove,
                             full: account.autoApproveFull)
        }
        drainAutoApproveLog(accountID: accountID)
        QuotaService.shared.refresh(accountID: accountID, webView: webView)
        // The page runtime can still be warming up at didFinish, so the first
        // quota read may find nothing. A failed read does not arm the
        // throttle, so one delayed retry is cheap; if the first read
        // succeeded, the throttle turns this into a no-op.
        Task { [weak self] in
            try? await Task.sleep(nanoseconds: 6_000_000_000)
            guard let self = self, self.webViews[accountID] === webView else { return }
            QuotaService.shared.refresh(accountID: accountID, webView: webView)
        }
    }
}

/// Navigation policy for an account's web view (and its login popup):
/// auth-flow containment, the same rule as Android.
///
/// Desktop never ejects a main-frame navigation at all (decidePolicyFor
/// always allows; only window.open to a non-auth host is sent outside),
/// which is why desktop sign-in survives whatever IdP host chain muse.ai
/// uses. Ejecting every non-listed hop to Safari -- the old iOS/Android
/// rule -- threw direct sign-in out of the app the moment the login
/// crossed a host nobody had listed, and the login then completed in
/// Safari's jar while the app stayed logged out.
///
/// Containment keeps the ordinary-link-to-Safari behaviour only for a
/// plain external link on a logged-in muse.ai page:
/// - subframes never eject (an IdP/captcha iframe is not the user
///   leaving);
/// - inside the login popup every http(s) host stays in-app until it
///   lands back on muse.ai or the user closes it (the popup title shows
///   the current host, ContentView.PopupWebView);
/// - in the main view, a hop to a known auth host, a hop while a
///   sign-in is armed (fresh / logged-out account, popup opened, auth
///   host already visited), and any hop while already off muse.ai
///   (mid-flow) all stay in-app;
/// - non-http(s) schemes are blocked, never handed to another app
///   mid-login. about:/blob:/data: load as before.
/// Logging is host + decision only, never path/query/token.
final class WebViewNavigationHandler: NSObject, WKNavigationDelegate, WKUIDelegate, WKDownloadDelegate {
    /// Popups currently alive, tracked by identity. WKUIDelegate calls
    /// land on the main thread, so no actor hop is needed to consult
    /// this; WebViewManager owns the matching presentation state.
    private var popups = NSHashTable<WKWebView>.weakObjects()
    /// Account web views with an armed sign-in flow (see class doc).
    private var authArmedViews = NSHashTable<WKWebView>.weakObjects()

    private static let navLog = Logger(subsystem: "com.fallahibagaskara.muse-switcher",
                                       category: "MuseSwitcherNav")
    /// Progress observations for in-flight WKDownloads, by identity.
    private var downloadProgress: [ObjectIdentifier: NSKeyValueObservation] = [:]
    private var downloadNames: [ObjectIdentifier: String] = [:]

    /// File extensions that are downloads, not pages. An ordinary
    /// external link to one of these used to be ejected to Safari,
    /// where the file vanished into Safari's own download list (or
    /// nowhere the user could find); keeping it in-app lets the
    /// navigation-response policy turn it into a WKDownload instead.
    private static let downloadExtensions: Set<String> = [
        "zip", "tar", "gz", "tgz", "bz2", "xz", "7z", "rar",
        "pdf", "doc", "docx", "xls", "xlsx", "ppt", "pptx",
        "csv", "txt", "md", "json", "xml", "ics",
        "png", "jpg", "jpeg", "gif", "webp", "heic", "svg",
        "mp3", "wav", "m4a", "mp4", "mov", "m4v",
        "dmg", "pkg", "ipa", "apk", "exe", "msi"
    ]
    static func isDownloadURL(_ url: URL) -> Bool {
        downloadExtensions.contains(url.pathExtension.lowercased())
    }

    /// Media Photos can actually hold. SVG/WebM deliberately stay
    /// Files-only downloads: Photos refuses them, and a refused add
    /// must never look like a lost file.
    enum MediaKind {
        case image
        case video
    }
    private static let photoImageExtensions: Set<String> = [
        "png", "jpg", "jpeg", "gif", "webp", "heic", "heif", "tif", "tiff", "bmp"
    ]
    private static let photoVideoExtensions: Set<String> = [
        "mp4", "mov", "m4v"
    ]
    static func mediaKind(forExtension ext: String) -> MediaKind? {
        let ext = ext.lowercased()
        if photoImageExtensions.contains(ext) { return .image }
        if photoVideoExtensions.contains(ext) { return .video }
        return nil
    }
    /// MIME types that are a photo/video, for the response policy: a
    /// main-frame image/video response is a download (below), not a
    /// page to display — displayable media was the whole bug, since
    /// WebKit happily shows a PNG / plays an MP4 inline and no file
    /// ever lands anywhere.
    static func mediaKind(forMIMEType mimeType: String?) -> MediaKind? {
        switch mimeType?.lowercased() {
        case "image/png", "image/jpeg", "image/gif", "image/webp",
             "image/heic", "image/heif", "image/tiff", "image/bmp":
            return .image
        case "video/mp4", "video/quicktime", "video/x-m4v":
            return .video
        default:
            return nil
        }
    }
    /// Canonical extension per MIME type, with the extensions that
    /// already mean the same thing and must be kept as-is (a .jpeg
    /// stays .jpeg, a .mov stays .mov).
    private static let extensionForMIMEType: [String: (canonical: String, acceptable: Set<String>)] = [
        "image/png": ("png", ["png"]),
        "image/jpeg": ("jpg", ["jpg", "jpeg"]),
        "image/gif": ("gif", ["gif"]),
        "image/webp": ("webp", ["webp"]),
        "image/heic": ("heic", ["heic"]),
        "image/heif": ("heif", ["heif", "heic"]),
        "video/mp4": ("mp4", ["mp4", "m4v"]),
        "video/quicktime": ("mov", ["mov"]),
        "video/x-m4v": ("m4v", ["m4v", "mp4"]),
        "application/zip": ("zip", ["zip"]),
        "application/pdf": ("pdf", ["pdf"])
    ]
    /// Fixes a suggested filename whose extension is missing, generic
    /// (.bin), or contradicts the bytes (a PNG named .jpg): Photos and
    /// Files both key off the extension, so a blob download suggested
    /// as plain "download" would otherwise be unsavable to Photos.
    /// Names whose extension already matches the MIME type — the
    /// normal ZIP/image/video case — pass through untouched.
    static func correctedFilename(_ name: String, mimeType: String?) -> String {
        guard let mimeType = mimeType?.lowercased(),
              let rule = extensionForMIMEType[mimeType] else { return name }
        let ext = (name as NSString).pathExtension.lowercased()
        if rule.acceptable.contains(ext) { return name }
        let base = ext.isEmpty ? name : (name as NSString).deletingPathExtension
        let stem = base.isEmpty ? "download" : base
        return "\(stem).\(rule.canonical)"
    }

    private func logNav(_ decision: String, host: String?) {
        Self.navLog.debug("decision=\(decision, privacy: .public) host=\(host ?? "", privacy: .public)")
    }

    func armAuthFlow(_ webView: WKWebView) {
        if !authArmedViews.contains(webView) {
            authArmedViews.add(webView)
            logNav("auth-armed", host: nil)
        }
    }

    func disarmAuthFlow(_ webView: WKWebView) {
        if authArmedViews.contains(webView) {
            authArmedViews.remove(webView)
            logNav("auth-disarmed", host: nil)
        }
    }

    static func isMuseHost(_ host: String?) -> Bool {
        guard let host = host?.lowercased() else { return false }
        return host == "muse.ai" || host.hasSuffix(".muse.ai")
    }

    /// Hosts that may START an in-app navigation from the main view.
    /// Base rule is the desktop popup allowlist verbatim
    /// (AppController.createWebViewWith) -- exact-or-subdomain for
    /// muse.ai / meta.com / facebook.com, `contains` for google.com /
    /// apple.com. meta.ai / instagram.com / fb.com are added on
    /// evidence: they are in the desktop app's own Muse session domain
    /// list (MUSE_ALLOWED_COOKIE_DOMAINS, CookieAndCrypto.swift)
    /// alongside meta.com/facebook.com. The CDN/user-content domains
    /// from that list are deliberately not added; containment keeps
    /// them in-app if a login reaches them mid-flow.
    static func isAllowedInAppHost(_ host: String?) -> Bool {
        guard let host = host?.lowercased() else { return false }
        return isMuseHost(host)
            || host == "meta.com" || host.hasSuffix(".meta.com")
            || host == "meta.ai" || host.hasSuffix(".meta.ai")
            || host == "facebook.com" || host.hasSuffix(".facebook.com")
            || host == "fb.com" || host.hasSuffix(".fb.com")
            || host == "instagram.com" || host.hasSuffix(".instagram.com")
            || host.contains("google.com") || host.contains("apple.com")
    }

    /// Whether this web view is a login popup (as opposed to an
    /// account's own web view). Called from decidePolicyFor, which must
    /// answer synchronously, so this is a plain identity check here --
    /// the manager holds the same popup behind @MainActor.
    func isPopup(_ webView: WKWebView) -> Bool {
        popups.contains(webView)
    }

    /// Forgets a popup that the manager has closed, so a web view created
    /// later at the same address is never mistaken for one.
    func forgetPopup(_ webView: WKWebView) {
        popups.remove(webView)
    }

    func webView(_ webView: WKWebView, didFinish navigation: WKNavigation!) {
        Task { @MainActor in
            WebViewManager.shared.navigationDidFinish(webView)
        }
    }

    func webView(_ webView: WKWebView, decidePolicyFor navigationAction: WKNavigationAction, decisionHandler: @escaping (WKNavigationActionPolicy) -> Void) {
        guard let url = navigationAction.request.url else {
            decisionHandler(.allow)
            return
        }
        // Subframes never eject: an iframe navigating (IdP widget,
        // captcha) is not the user leaving the app.
        if navigationAction.targetFrame?.isMainFrame == false {
            logNav("in-app-subframe", host: url.host)
            decisionHandler(.allow)
            return
        }
        let scheme = url.scheme?.lowercased() ?? ""
        if navigationAction.shouldPerformDownload {
            // The page/link explicitly asked for a download (download
            // attribute): hand it to WKDownload, in whichever web view
            // (account or popup) it was tapped. This MUST come before
            // the blob:/data: allow below: chat attachments download
            // through blob: URLs, and allowing those first turned a
            // PNG download into an image page and an MP4 download
            // into inline playback (a ZIP only worked because the
            // response policy cannot display it and downloaded it
            // there instead). Login navigations never carry the
            // download attribute, so containment is unaffected.
            logNav("download-action", host: url.host)
            decisionHandler(.download)
            return
        }
        if scheme == "about" || scheme == "blob" || scheme == "data" {
            decisionHandler(.allow)
            return
        }
        guard scheme == "http" || scheme == "https" else {
            // App-bounce schemes and friends: blocked, never handed to
            // another app mid-login.
            logNav("blocked-scheme-\(scheme)", host: url.host)
            decisionHandler(.cancel)
            return
        }
        if isPopup(webView) {
            if Self.isMuseHost(url.host) {
                // The popup landed back on muse.ai: the login finished
                // in the shared store. Close the popup and reload the
                // account's own web view so it comes up logged in.
                logNav("popup-returned-muse", host: url.host)
                Task { @MainActor in
                    WebViewManager.shared.dismissPopup(webView, reloadOpener: true)
                }
                decisionHandler(.cancel)
                return
            }
            // Containment: any http(s) host stays in the popup until
            // muse.ai or Close; the title tracks the current host.
            logNav("in-app-popup", host: url.host)
            Task { @MainActor in
                WebViewManager.shared.popupDidNavigate(webView, host: url.host)
            }
            decisionHandler(.allow)
            return
        }
        if Self.isAllowedInAppHost(url.host) {
            if !Self.isMuseHost(url.host) { armAuthFlow(webView) }
            logNav("in-app-auth", host: url.host)
            decisionHandler(.allow)
            return
        }
        let currentHost = webView.url?.host
        if let currentHost, !Self.isMuseHost(currentHost) {
            // Already off muse.ai: mid auth-flow. Contain until the
            // flow lands back on muse.ai.
            logNav("in-app-containment", host: url.host)
            decisionHandler(.allow)
            return
        }
        if authArmedViews.contains(webView) {
            // First hop of an armed sign-in: this IS the login leaving
            // for its IdP, whatever host that is this month.
            logNav("in-app-armed", host: url.host)
            decisionHandler(.allow)
            return
        }
        if Self.isDownloadURL(url) {
            // A file, not a page: keep it in-app so the response policy
            // below can turn it into a download saved to Files, instead
            // of ejecting it to Safari where the user cannot find it.
            logNav("in-app-download-link", host: url.host)
            decisionHandler(.allow)
            return
        }
        // Ordinary external link on a logged-in muse.ai page.
        logNav("external", host: url.host)
        UIApplication.shared.open(url)
        decisionHandler(.cancel)
    }

    func webView(_ webView: WKWebView, createWebViewWith configuration: WKWebViewConfiguration, for navigationAction: WKNavigationAction, windowFeatures: WKWindowFeatures) -> WKWebView? {
        // A popup is contained whatever host it starts on (same as
        // Android, where onCreateWindow gets no URL at all): pre-gating
        // by host is what ejected sign-in when the IdP chain crossed an
        // unlisted host. The popup title shows the current host and
        // Close is always visible, so a contained page is never
        // anonymous. Only a muse.ai target loads in the account's own
        // web view instead, as before, and non-http(s) is refused.
        armAuthFlow(webView)
        guard let url = navigationAction.request.url,
              url.absoluteString != "about:blank" else {
            // window.open() with no URL yet: the real destination
            // arrives next -- the login flow opens a blank window and
            // then navigates it to the auth host.
            logNav("popup-open-blank", host: nil)
            return makePopup(from: webView, configuration: configuration)
        }
        let scheme = url.scheme?.lowercased() ?? ""
        guard scheme == "http" || scheme == "https" else {
            logNav("popup-refused-scheme-\(scheme)", host: url.host)
            return nil
        }
        if Self.isMuseHost(url.host) {
            logNav("popup-muse-in-main", host: url.host)
            webView.load(URLRequest(url: url))
            return nil
        }
        logNav("popup-open", host: url.host)
        return makePopup(from: webView, configuration: configuration)
    }

    /// Builds the contained in-app popup.
    ///
    /// The data store is the whole point, and it is pinned explicitly:
    /// WebKit hands us a configuration cloned from the opener, but that
    /// is an implementation detail this code does not rely on — the
    /// opener's store is assigned outright, so the popup can never fall
    /// back to the shared default store and log the user into the wrong
    /// jar. The opener is always an account web view built by
    /// WebViewManager.webView(for:) with
    /// WKWebsiteDataStore(forIdentifier: account.id), or a popup built
    /// the same way, so the chain is rooted in the account's own
    /// persistent store; no WKWebViewConfiguration() of ours is ever
    /// created on this path (the file's only other one is webView(for:)).
    /// The popup inherits the opener's desktop user agent and delegates,
    /// and WebViewManager presents it full screen from ContentView — it
    /// exists only while it is visible.
    private func makePopup(from opener: WKWebView, configuration: WKWebViewConfiguration) -> WKWebView {
        configuration.websiteDataStore = opener.configuration.websiteDataStore
        configuration.defaultWebpagePreferences.preferredContentMode = .desktop
        let popup = WKWebView(frame: .zero, configuration: configuration)
        popup.customUserAgent = opener.customUserAgent
        popup.navigationDelegate = self
        popup.uiDelegate = self
        popups.add(popup)
        Task { @MainActor in
            WebViewManager.shared.presentPopup(popup, opener: opener)
        }
        return popup
    }

    func webViewDidClose(_ webView: WKWebView) {
        // window.close() from inside the popup (the auth page closing
        // itself, or the opener closing it): drop it. No reload — a
        // finished login already closed it via the muse.ai redirect, and
        // a login the user abandoned needs no reload.
        guard popups.contains(webView) else { return }
        popups.remove(webView)
        Task { @MainActor in
            WebViewManager.shared.dismissPopup(webView)
        }
    }

    // MARK: - Downloads

    /// A response WebKit cannot display (ZIP, most attachments), or one
    /// the server marks Content-Disposition: attachment, becomes a
    /// WKDownload instead of a dead navigation. This is the path a
    /// chat attachment tap takes once the action policy lets it load.
    ///
    /// A main-frame photo/video response in the account view downloads
    /// too, even though WebKit CAN display it: tapping a PNG/MP4 link
    /// (or a blob: attachment whose download attribute WebKit did not
    /// flag) used to just show/play it inline, leaving no file in
    /// Files or Photos. In-page images/video, the lightbox, quota and
    /// group-chat fetches are subresource loads and never reach this
    /// policy. The login popup is exempt — nothing there is a file the
    /// user asked to save, and its flow must not be diverted.
    func webView(_ webView: WKWebView, decidePolicyFor navigationResponse: WKNavigationResponse, decisionHandler: @escaping (WKNavigationResponsePolicy) -> Void) {
        let disposition = (navigationResponse.response as? HTTPURLResponse)?
            .value(forHTTPHeaderField: "Content-Disposition")?.lowercased() ?? ""
        if !navigationResponse.canShowMIMEType || disposition.contains("attachment") {
            logNav("download-response", host: navigationResponse.response.url?.host)
            decisionHandler(.download)
            return
        }
        if navigationResponse.isForMainFrame,
           !isPopup(webView),
           Self.mediaKind(forMIMEType: navigationResponse.response.mimeType) != nil {
            logNav("download-media-response", host: navigationResponse.response.url?.host)
            decisionHandler(.download)
            return
        }
        decisionHandler(.allow)
    }

    func webView(_ webView: WKWebView, navigationAction: WKNavigationAction, didBecome download: WKDownload) {
        download.delegate = self
    }

    func webView(_ webView: WKWebView, navigationResponse: WKNavigationResponse, didBecome download: WKDownload) {
        download.delegate = self
    }

    /// Destination: the app's Documents folder (visible in Files via
    /// UIFileSharingEnabled), suggested filename sanitised, collisions
    /// suffixed "name (2).ext" instead of overwriting.
    func download(_ download: WKDownload, decideDestinationUsing response: URLResponse, suggestedFilename: String, completionHandler: @escaping (URL?) -> Void) {
        let documents = FileManager.default.urls(for: .documentDirectory, in: .userDomainMask).first
        guard let documents else {
            completionHandler(nil)
            return
        }
        var name = suggestedFilename
            .replacingOccurrences(of: "/", with: "-")
            .replacingOccurrences(of: ":", with: "-")
            .trimmingCharacters(in: .whitespacesAndNewlines)
        if name.isEmpty || name == "." || name == ".." { name = "download" }
        // Blob downloads are often suggested extensionless; without
        // the real extension Photos refuses the file at add time.
        name = Self.correctedFilename(name, mimeType: response.mimeType)
        var destination = documents.appendingPathComponent(name)
        if FileManager.default.fileExists(atPath: destination.path) {
            let ext = destination.pathExtension
            let base = destination.deletingPathExtension().lastPathComponent
            var counter = 2
            repeat {
                let candidate = ext.isEmpty ? "\(base) (\(counter))" : "\(base) (\(counter)).\(ext)"
                destination = documents.appendingPathComponent(candidate)
                counter += 1
            } while FileManager.default.fileExists(atPath: destination.path)
        }
        let key = ObjectIdentifier(download)
        downloadNames[key] = destination.lastPathComponent
        let fileName = destination.lastPathComponent
        downloadProgress[key] = download.progress.observe(\.fractionCompleted) { progress, _ in
            let fraction = progress.fractionCompleted
            Task { @MainActor in
                WebViewManager.shared.downloadDidProgress(name: fileName, fraction: fraction)
            }
        }
        Task { @MainActor in
            WebViewManager.shared.downloadDidStart(name: fileName)
        }
        completionHandler(destination)
    }

    func downloadDidFinish(_ download: WKDownload) {
        let key = ObjectIdentifier(download)
        downloadProgress.removeValue(forKey: key)?.invalidate()
        let name = downloadNames.removeValue(forKey: key) ?? "download"
        // The destination URL is not handed back here; rebuild it from
        // the name we chose in decideDestinationUsing.
        let documents = FileManager.default.urls(for: .documentDirectory, in: .userDomainMask).first
        Task { @MainActor in
            if let documents {
                WebViewManager.shared.downloadDidFinish(
                    fileURL: documents.appendingPathComponent(name))
            }
        }
    }

    func download(_ download: WKDownload, didFailWithError error: Error, resumeData: Data?) {
        let key = ObjectIdentifier(download)
        downloadProgress.removeValue(forKey: key)?.invalidate()
        let name = downloadNames.removeValue(forKey: key) ?? "download"
        Task { @MainActor in
            WebViewManager.shared.downloadDidFail(name: name, error: error)
        }
    }
}


/// The auto-approve watcher, identical to Android's
/// assets/auto-approve.js (keep the two copies in sync): per-account
/// OFF / Filtered / Full, exact one-time Allow/Approve labels — or
/// exact publish-action labels ("Post photo", "Publish now", "Share",
/// "Upload", 发布/上传/分享...) inside a vetted publish-approval card
/// (paired "Don't post"-style negative, approval wording, publish
/// context) — on standard approval cards; an ordinary composer
/// Post/Publish/Share button is never clicked, and "Always allow" is
/// never clicked in any mode.
/// Filtered refuses danger cards (payment, sending mail/messages to a
/// person, delete-purpose cards, passwords/security, ambiguous cards)
/// but publishing/posting/uploading/scheduling content is not danger,
/// and a delete/remove word in a publish task description does not
/// block the card. Full skips the danger check entirely.
/// `__MUSE_AUTO_APPROVE_INITIAL__` / `__MUSE_AUTO_APPROVE_FULL__` are
/// replaced with this account's stored mode.
enum AutoApproveScript {
    static func source(enabled: Bool, full: Bool) -> String {
        template
            .replacingOccurrences(
                of: "__MUSE_AUTO_APPROVE_INITIAL__",
                with: enabled ? "true" : "false")
            .replacingOccurrences(
                of: "__MUSE_AUTO_APPROVE_FULL__",
                with: enabled && full ? "true" : "false")
    }

    private static let template: String = #"""
// Auto-approve watcher, per-account opt-in (default OFF), three modes:
// OFF / Filtered / Full. Native code replaces the two placeholders with
// this account's setting and can flip window.__museAutoApprove /
// window.__museAutoApproveFull live when the user changes the mode.
// Identical script on iOS (embedded in WebViewManager.swift) and
// Android (assets/auto-approve.js); keep the two copies in sync.
(() => {
  try {
    if (location.protocol !== 'https:') return;
    if (window !== window.top) return;
    const host = (location.hostname || '').toLowerCase();
    if (host !== 'muse.ai' && !host.endsWith('.muse.ai')) return;
    if (window.__museAutoApproveInstalled) {
      window.__museAutoApprove = __MUSE_AUTO_APPROVE_INITIAL__;
      window.__museAutoApproveFull = __MUSE_AUTO_APPROVE_FULL__;
      return;
    }
    window.__museAutoApproveInstalled = true;
    window.__museAutoApprove = __MUSE_AUTO_APPROVE_INITIAL__;
    window.__museAutoApproveFull = __MUSE_AUTO_APPROVE_FULL__;
    // The click rule is deliberately narrow — when in doubt, do nothing
    // and let the human decide. Both modes:
    // - muse.ai top frame only;
    // - the button label is exactly a one-time "Allow" / "Approve", or
    //   exactly a publish action ("Post photo", "Post carousel",
    //   "Publish now", "Share", "Upload", 发布/发帖/上传/分享...) or an
    //   archive action ("Archive", "Archive items", 归档/封存...) on a
    //   card that clearly asks approval for that action (paired
    //   "Don't post"/"Don't archive"-style negative, approval wording,
    //   action context in the card text beyond the buttons themselves
    //   — see vetApprovalScope). Archive is reversible (unarchive),
    //   so it is Filtered-eligible like publishing; any actual delete
    //   wording on the card still blocks Filtered (see isDanger).
    //   An ordinary Post/Publish/Share button in a composer or page UI
    //   has none of that pairing and is never clicked, and neither is
    //   "Send". Never "Always allow" — a permanent grant is never
    //   auto-clicked, not even in Full — and never "Confirm",
    //   "Continue", "Authorize"...;
    // - it sits in a standard approval scope (dialog / permission /
    //   approval card, a "Needs review" sheet, or a small inline
    //   tool-approval card anywhere in the document, portals included)
    //   that also offers a Deny/Reject/Cancel button and reads like an
    //   approval request;
    // - the card contains no form fields (nothing to type into);
    // - rate caps: per-button cooldown plus at most 12 clicks/minute;
    // - every click is queued in __museAutoApproveLog as {at, label}
    //   only — never card text — for the native audit log to drain.
    // Filtered additionally refuses danger cards (see isDanger below):
    // payment/purchase, passwords/credentials/security, sign-out,
    // invites, sharing with people, sending email/messages to a person,
    // destructive shell commands, currency amounts, and cards whose
    // MAIN purpose is deleting. Publishing / posting / uploading /
    // scheduling content is NOT danger, and a delete/remove word in the
    // task description does not block a publish/upload card (the
    // WoopSocial media-upload card that says "then remove the content
    // folder" is exactly that case).
    // Full skips the danger check entirely: every standard one-time
    // Allow/Approve (or vetted publish-action) card is clicked
    // whatever the task — payment,
    // deleting and password cards included. The user picks Full
    // explicitly per account, with a warning; it is never the default
    // and an account that was simply ON before modes existed stays
    // Filtered.
    // Native code sets window.__museAutoApproveHidden = true only for a
    // page the user is NOT looking at (hidden watcher web view /
    // background service). Only then may the watcher open the global
    // Approvals panel / "Needs review" entry itself when no card is on
    // screen yet; a page on screen is never navigated or rearranged.
    const HARD_DANGER_RE = /注销|退出登录|退出账户|确认退出|支付|付款|购买|订阅|充值|转账|密码|更改邮箱|邀请|停用|封禁|格式化|覆盖|\bformat\b|\boverwrite\b|\blog ?out\b|\bsign ?out\b|\bdeactivate\b|\bpassword\b|\bpasscode\b|\bcredential|\bapi[ _-]?key\b|\bsecret\b|\baccess token\b|\btwo-factor\b|\b2fa\b|security settings|change (?:your )?email|\bpayment\b|\bpay now\b|\bpurchase\b|\bbuy\b|\bcheckout\b|\bbilling\b|\bsubscribe\b|\bsubscription\b|\bcharge\b|\bbank\b|credit card|debit card|send money|transfer money|\binvite\b|share with|\brm\s+-|\bsudo\b|\bmkfs\b|\bdd\s+if=|[$€£¥]|\bRp\.?\s?\d|\b\d+(?:\.\d+)?\s?(?:usd|eur|idr)\b/i;
    // Sending to a PERSON stays manual in Filtered, even inside a
    // publish task description.
    const SEND_PERSON_RE = /发送邮件|发送消息|send (?:an? )?(?:email|message|sms|text message|dm|direct message)\b|\bemail to\b|\bmessage to\b|\bdirect message\b/i;
    // Messaging platforms: a card about them is manual unless it is
    // publishing/posting content there (channel post etc.).
    const PLATFORM_SEND_RE = /\bwhatsapp\b|\btelegram\b/i;
    const DELETE_RE = /删除|移除|清空|\bdelete\b|\bremove\b|\berase\b|\bwipe\b|\btrash\b|\bpurge\b|\bdestroy\b/i;
    // Content publishing is the job these accounts run; never danger.
    const PUBLISH_RE = /发布|上传|帖子|发帖|\bpublish(?:ing|ed)?\b|\bpost(?:ing|ed)?\b|\bposts\b|\bupload(?:ing|ed|s)?\b|\bschedul(?:e|ing|ed)\b|media[_ ]uploads?|posts[_ ]create/i;
    // Publish-action approval cards ("Allow Strider to post this photo
    // on Instagram?" [Post photo] [Don't post]) label the affirmative
    // with the action, not "Allow". A publish label is only clickable
    // when the card text AROUND the buttons (button-label lines are
    // stripped before testing, so a button can never supply its own
    // justification) is publish/post/share/upload context — PUBLISH_RE
    // above deliberately stays share-free for the danger check, so
    // this context test has its own regex including share/分享.
    const PUBLISH_CONTEXT_RE = /发布|发帖|上传|分享|帖子|\bpublish(?:ing|ed)?\b|\bpost(?:ing|ed|s)?\b|\bupload(?:ing|ed|s)?\b|\bshar(?:e|ing|ed)\b/i;
    const ALLOW_TO_PUBLISH_RE = /\ballow\s+.{0,40}?\bto\s+(?:post|publish|share|upload)\b/i;
    // Archive-action cards ("Allow X to archive these items?"
    // [Archive Items] [Don't archive]) get the same treatment with
    // archive context. The prompt is stricter than publish: mere
    // archive-question phrasing ("Archive this post?", 确认归档)
    // does NOT qualify, so a regular in-app archive confirmation
    // dialog (Archive/Cancel, no approval wording) stays manual.
    const ARCHIVE_CONTEXT_RE = /归档|封存|\barchiv(?:e|es|ed|ing)\b/i;
    const ARCHIVE_PROMPT_RE = /授权|审批|权限|批准|请求允许|请求执行|允许[^，。！？]{0,24}(?:归档|封存)|需要你的允许|需要您的允许|等待确认|待确认|待批准|是否(?:允许|批准|授权|同意)|要允许|你的助手想要|助手想要|approve|approval|authorize|permission|needs review|pending approval|wants to|would like to|needs approval|waiting for (?:your )?(?:approval|confirmation)|allow\s+.{0,32}\bto\b/i;
    // A card whose main purpose is deleting: the request itself says
    // "allow X to delete/remove ...", or the MCP tool name is a delete
    // tool (files_delete, delete_file, ...). A delete word buried in a
    // publish/upload task description matches neither.
    const DELETE_PRIMARY_RE = /\ballow\s+.{0,40}?\bto\s+(?:delete|remove|erase|wipe|trash|purge|destroy)\b|(?:^|[\s:：])(?:delete|remove|erase|wipe|trash|purge)_[a-z]|[a-z]_(?:delete|remove|erase|wipe|trash|purge)(?:\b|_)/i;
    const PROMPT_RE = /授权|审批|权限|批准|请求允许|请求执行|需要你的允许|需要您的允许|需要确认|等待确认|待确认|待批准|是否(?:允许|批准|授权|同意|继续)|要允许|你的助手想要|助手想要|approve|approval|authorize|permission|needs review|pending approval|wants to|would like to|needs approval|waiting for (?:your )?(?:approval|confirmation)|confirm|allow\s+.{0,32}\bto\b/i;
    // Publish cards use a stricter prompt: bare "confirm" does not
    // qualify, so a regular "Confirm share?" dialog stays manual.
    const PUBLISH_PROMPT_RE = /授权|审批|权限|批准|请求允许|请求执行|允许[^，。！？]{0,24}(?:发布|发帖|上传|分享)|需要你的允许|需要您的允许|需要确认(?:发布|分享|上传|发帖)|等待确认|待确认|待批准|是否(?:允许|批准|授权|同意|继续|发布|分享|上传|发帖)|确认(?:发布|分享|上传|发帖)|要允许|你的助手想要|助手想要|approve|approval|authorize|permission|needs review|pending approval|wants to|would like to|needs approval|waiting for (?:your )?(?:approval|confirmation)|allow\s+.{0,32}\bto\b/i;
    // Clickable labels, exact match only: one-time allow/approve, plus
    // publish actions (clickable ONLY inside a vetted publish-approval
    // card, see vetApprovalScope). "Always allow" is absent on purpose
    // and stays manual in Full too; "Send" is absent too.
    const SINGLE_APPROVE_BTN_RE = /^(?:allow|allow once|allow this time|approve|approve once|允许|允许一次|仅允许一次|本次允许|批准)$/i;
    // Closed verb x noun set, exact match: Post/Publish/Share/Upload
    // + carousel/story/reel/thread/tweet/photo(s)/video(s)/image(s),
    // plus the bare/now forms and Mandarin equivalents. No substring
    // or platform-suffix forms ("Post to Instagram" stays manual).
    const PUBLISH_BTN_RE = /^(?:post|post now|publish|publish now|publish post|share|share now|upload|upload now|(?:post|publish|share|upload) (?:carousel|story|reel|thread|tweet|photo|photos|video|videos|image|images)|发布|立即发布|发帖|上传|分享|(?:发布|上传|分享)(?:轮播图|轮播|快拍|故事|短视频|推文|图片|照片|视频)|发(?:推文|快拍|轮播图))$/i;
    // Archive labels, exact match only, clickable ONLY inside a
    // vetted archive-approval card (see vetApprovalScope); a bare
    // Archive button in the regular UI never qualifies.
    const ARCHIVE_BTN_RE = /^(?:archive(?: (?:item|items|post|posts|photo|photos|video|videos|story|stories|reel|reels|carousel|thread|tweet|image|images|media))?|(?:归档|封存)(?:帖子|图片|照片|视频|项目|内容|快拍|短视频|轮播图)?)$/i;
    // Detection-only labels (pending-approval badge): broader on purpose.
    // Nothing in this list is ever auto-clicked unless it also matches
    // SINGLE_APPROVE_BTN_RE above (publish labels are detected via
    // PUBLISH_BTN_RE + publish context instead, never via this list).
    const APPROVE_BTN_RE = /^(?:(?:允许|本次允许|仅允许一次|始终允许|总是允许|批准|始终批准|确认)[^，。！？]{0,18}|同意(?:并继续)?|确认授权|确认允许|继续执行|(?:allow|always\s+allow|approve|always\s+approve|authorize|grant|confirm)(?:\s+[\w\s'-]{1,28})?)$/i;
    // Paired negatives, including the publish-card forms ("Don't post"
    // and friends). A negative alone never clicks anything; it only
    // completes the approval-card shape vetApprovalScope requires.
    const REJECT_BTN_RE = /^(?:拒绝|不允许|不批准|取消|暂不|以后再说|不发布|不要发布|不发帖|不要发帖|不上传|不要上传|不分享|不要分享|不归档|不要归档|不封存|不要封存|deny|decline|reject|don['’]t allow|do not allow|don['’]t post|do not post|don['’]t publish|do not publish|don['’]t share|do not share|don['’]t upload|do not upload|don['’]t archive|do not archive|keep|keep item|keep items|keep post|keep posts|not now|cancel|never)$/i;
    const clickedAt = new WeakMap();
    const clickTimes = [];
    let lastPanelOpenAt = 0;
    const getLbl = (b) => ((b.innerText || b.textContent || b.getAttribute('aria-label') || '') + '').replace(/\s+/g, ' ').trim();
    // Publish context in the card text with button-label lines removed:
    // "Allow X to post this photo on Instagram?" qualifies from its
    // title, while a bare composer whose only publish words are its
    // own Post/Cancel buttons does not.
    const cardContext = (txt, btns) => {
      const labels = new Set((btns || []).map((b) => getLbl(b).toLowerCase()));
      return txt.split(/\n+/).map((line) => line.trim())
        .filter((line) => line && !labels.has(line.toLowerCase())).join('\n');
    };
    const hasPublishContext = (txt, btns) => {
      const ctx = cardContext(txt, btns);
      return PUBLISH_CONTEXT_RE.test(ctx) || ALLOW_TO_PUBLISH_RE.test(ctx);
    };
    const hasArchiveContext = (txt, btns) => ARCHIVE_CONTEXT_RE.test(cardContext(txt, btns));
    const isDanger = (txt, kind) => {
      // Full mode: no danger check at all (the exact-label, scope,
      // no-form, cooldown and rate-cap rules still apply).
      if (window.__museAutoApproveFull === true) return false;
      const extra = window.__museAutoApproveExtraDanger || '';
      if (extra && extra.split(/[,，\n]+/).map((w) => w.trim()).filter(Boolean)
          .some((w) => txt.toLowerCase().includes(w.toLowerCase()))) return true;
      if (HARD_DANGER_RE.test(txt)) return true;
      if (SEND_PERSON_RE.test(txt)) return true;
      if (kind === 'archive') {
        // Archiving hides content but is reversible (unarchive), so
        // it is Filtered-eligible like publishing, and a remove/移除
        // mention ("removed from your profile") is the hide mechanism
        // itself, not a veto. Any actual delete wording anywhere on
        // the card still blocks Filtered: pure-delete stays manual,
        // and an archive card that also deletes is not auto-clicked.
        if (/删除|清空|\bdelete[ds]?\b|\berase[ds]?\b|\bwipe[ds]?\b|\bpurge[ds]?\b|\bdestroy(?:s|ed)?\b|\btrash(?:es|ed)?\b/i.test(txt)) return true;
        if (PLATFORM_SEND_RE.test(txt)) return true;
        return false;
      }
      const publishing = PUBLISH_RE.test(txt);
      if (PLATFORM_SEND_RE.test(txt) && !publishing) return true;
      if (DELETE_RE.test(txt)) {
        if (DELETE_PRIMARY_RE.test(txt)) return true;
        // Delete word in the headline request (first sentence) with no
        // publish/upload in that same headline: deleting is the job.
        const head = txt.split(/[.!?。！？\n]/)[0].slice(0, 220);
        if (DELETE_RE.test(head) && !PUBLISH_RE.test(head)) return true;
        // Otherwise a delete/remove mention inside a publish/upload
        // task description does not block the card; with no publish
        // context at all it stays manual, as before.
        if (!publishing) return true;
      }
      return false;
    };
    const isNotHidden = (el) => {
      if (!el || !el.isConnected) return false;
      try {
        const st = getComputedStyle(el);
        if (st.display === 'none' || st.visibility === 'hidden' || st.opacity === '0') return false;
      } catch (_) {}
      return true;
    };
    const isClickable = (b) => {
      if (!b || b.disabled || b.getAttribute('aria-disabled') === 'true' || !isNotHidden(b)) return false;
      const r = b.getBoundingClientRect();
      return r.width >= 20 && r.height >= 14;
    };
    // One approval scope -> the single vetted button, or null.
    const vetApprovalScope = (box, maxText) => {
      const txt = (box.innerText || box.textContent || '').trim();
      if (!txt || txt.length > maxText) return null;
      // A card with fields is a form (credentials, amounts, recipients),
      // never a plain tool approval — in Full mode too.
      if (box.querySelector('input, textarea, select, [contenteditable="true"]')) return null;
      const btns = Array.from(box.querySelectorAll('button, [role="button"]')).filter(isClickable);
      if (btns.length < 2 || btns.length > 8) return null;
      if (!btns.some((b) => REJECT_BTN_RE.test(getLbl(b)))) return null;
      const singles = btns.filter((b) => SINGLE_APPROVE_BTN_RE.test(getLbl(b)));
      const publishes = btns.filter((b) => PUBLISH_BTN_RE.test(getLbl(b)));
      const archives = btns.filter((b) => ARCHIVE_BTN_RE.test(getLbl(b)));
      // Exactly one affirmative in total: Allow/Approve XOR one publish
      // action XOR one archive action. Two affirmatives (Allow + Post
      // photo, Post + Share, Archive + Allow...) are ambiguous and
      // stay manual.
      if (singles.length + publishes.length + archives.length !== 1) return null;
      // An Allow/Approve card whose request is archiving gets the same
      // Filtered danger rules as an Archive-labelled card, so the
      // label form is never stricter/looser than the Allow form.
      const kind = publishes.length === 1 ? 'publish' : archives.length === 1 ? 'archive'
        : (ARCHIVE_CONTEXT_RE.test(txt) && /\ballow\s+.{0,40}?\bto\s+archive\b/i.test(txt) ? 'archive' : 'single');
      if (isDanger(txt, kind)) return null;
      // A publish label additionally needs BOTH approval wording and
      // publish context in the card text around the buttons — not in
      // button labels, so an unrelated "Approvals" nav button caught
      // in a wide ancestor scope can never turn a composer Post/Cancel
      // pair into an approval card. (Paired negative + no form fields
      // were already required above for every card.)
      if (publishes.length === 1) {
        const ctx = cardContext(txt, btns);
        if (!PUBLISH_PROMPT_RE.test(ctx)) return null;
        if (!PUBLISH_CONTEXT_RE.test(ctx) && !ALLOW_TO_PUBLISH_RE.test(ctx)) return null;
      } else if (archives.length === 1) {
        // Same guards as publish: approval wording AND archive
        // context in the card text around the buttons (paired
        // negative + no form fields were required above), so a bare
        // Archive/Cancel pair in the regular UI never qualifies.
        const ctx = cardContext(txt, btns);
        if (!ARCHIVE_PROMPT_RE.test(ctx)) return null;
        if (!ARCHIVE_CONTEXT_RE.test(ctx)) return null;
      } else if (!PROMPT_RE.test(txt)) return null;
      return singles[0] || publishes[0] || archives[0];
    };
    const findApprovalTarget = () => {
      const host = (location.hostname || '').toLowerCase();
      if (location.protocol !== 'https:' || window !== window.top) return null;
      if (host !== 'muse.ai' && !host.endsWith('.muse.ai')) return null;
      const scopes = Array.from(document.querySelectorAll('[role="dialog"], [role="alertdialog"], [aria-modal="true"], dialog, [class*="permission" i], [class*="approval" i], [data-testid*="approval" i], [data-testid*="permission" i]'));
      for (const box of scopes) {
        const r = box.getBoundingClientRect();
        if (r.width < 120 || r.height < 40 || !isNotHidden(box)) continue;
        const hit = vetApprovalScope(box, 2500);
        if (hit) return hit;
      }
      // Inline tool-approval card or "Needs review" sheet: start from an
      // exact one-time Allow/Approve (or publish-action) button
      // anywhere in the document
      // (chat stream, global Approvals panel, portal sheet at the end
      // of body — the old scan only looked inside <main>, so a sheet
      // rendered outside it was never even seen) and walk up to the
      // smallest ancestor that also holds a reject button. The ancestor
      // must still pass every vetting rule above, text cap included, so
      // a whole message quoting an approval can never qualify.
      const affirmatives = Array.from(document.querySelectorAll('button, [role="button"]'))
        .filter((b) => isClickable(b)
          && (SINGLE_APPROVE_BTN_RE.test(getLbl(b)) || PUBLISH_BTN_RE.test(getLbl(b)) || ARCHIVE_BTN_RE.test(getLbl(b))));
      for (const btn of affirmatives) {
        let parent = btn.parentElement;
        for (let depth = 0; depth < 8 && parent && parent !== document.body; depth++) {
          const hit = vetApprovalScope(parent, 2500);
          if (hit === btn) return btn;
          if (hit) break;
          parent = parent.parentElement;
        }
      }
      return null;
    };
    // Broader read-only detector for sidebar / macOS alerts: detects BOTH dialogs AND inline chat approval cards,
    // including sensitive/dangerous confirmations and background-hidden WebViews.
    const hasPendingApproval = () => {
      if (findApprovalTarget()) return true;
      const scopes = Array.from(document.querySelectorAll('[role="dialog"], [role="alertdialog"], [aria-modal="true"], dialog, [class*="permission" i], [class*="approval" i], [class*="confirm" i], [data-testid*="approval" i], [data-testid*="permission" i]'));
      for (const box of scopes) {
        if (!isNotHidden(box)) continue;
        const txt = (box.innerText || box.textContent || '').trim();
        if (!txt || txt.length > 3000 || !PROMPT_RE.test(txt)) continue;
        const btns = Array.from(box.querySelectorAll('button, [role="button"]')).filter((b) => !b.disabled && isNotHidden(b));
        // A waiting publish card counts as pending too (same publish-
        // context guard as clicking, so a composer Post/Cancel pair in
        // a dialog-shaped box is not mistaken for an approval).
          const isApprove = (b) => APPROVE_BTN_RE.test(getLbl(b))
            || (PUBLISH_BTN_RE.test(getLbl(b)) && hasPublishContext(txt, btns))
          || (ARCHIVE_BTN_RE.test(getLbl(b)) && hasArchiveContext(txt, btns));
        if (btns.some(isApprove) && btns.some((b) => REJECT_BTN_RE.test(getLbl(b)))) {
          return true;
        }
      }
      // Inline approval card fallback inside main chat stream (e.g. tool call Allow/Deny buttons)
      const mainEl = document.querySelector('main, [role="main"]');
      if (mainEl) {
        const approveBtns = Array.from(mainEl.querySelectorAll('button, [role="button"]'))
          .filter((b) => !b.disabled && isNotHidden(b)
            && (APPROVE_BTN_RE.test(getLbl(b)) || PUBLISH_BTN_RE.test(getLbl(b)) || ARCHIVE_BTN_RE.test(getLbl(b))));
        for (const ab of approveBtns) {
          let parent = ab.parentElement;
          for (let depth = 0; depth < 4 && parent && parent !== mainEl; depth++) {
            const siblingBtns = Array.from(parent.querySelectorAll('button, [role="button"]')).filter((b) => !b.disabled && isNotHidden(b));
            if (siblingBtns.length <= 8 && siblingBtns.some((b) => REJECT_BTN_RE.test(getLbl(b)))) {
              const ctxTxt = (parent.innerText || parent.textContent || '').trim();
              const abLbl = getLbl(ab);
              const promptOk = ARCHIVE_BTN_RE.test(abLbl) ? ARCHIVE_PROMPT_RE.test(ctxTxt) : PROMPT_RE.test(ctxTxt);
              const ctxOk = PUBLISH_BTN_RE.test(abLbl) ? hasPublishContext(ctxTxt, siblingBtns)
                : ARCHIVE_BTN_RE.test(abLbl) ? hasArchiveContext(ctxTxt, siblingBtns) : true;
              if (ctxTxt.length > 0 && ctxTxt.length <= 2200 && promptOk && ctxOk) {
                return true;
              }
            }
            parent = parent.parentElement;
          }
        }
      }
      return false;
    };
    // Hidden watcher page only (native sets __museAutoApproveHidden):
    // when no vetted card is on screen and no (blocked/manual) card is
    // already showing, open the global Approvals panel / "Needs review"
    // entry so the pending card renders. At most once per 15s, and
    // never on a page the user is looking at.
    const maybeOpenApprovalsPanel = () => {
      if (window.__museAutoApproveHidden !== true) return false;
      const now = Date.now();
      if (now - lastPanelOpenAt < 15000) return false;
      if (hasPendingApproval()) return false;
      const cands = Array.from(document.querySelectorAll('button, [role="button"], a'))
        .filter((b) => isClickable(b));
      const target = cands.find((b) => {
        const lbl = getLbl(b);
        const aria = b.getAttribute('aria-label') || '';
        if (SINGLE_APPROVE_BTN_RE.test(lbl) || PUBLISH_BTN_RE.test(lbl) || ARCHIVE_BTN_RE.test(lbl) || REJECT_BTN_RE.test(lbl)) return false;
        return /^(?:approvals?|needs review|pending approvals?|review approvals?)\b/i.test(lbl)
          || /\bapprovals?\b/i.test(aria);
      });
      if (!target) return false;
      lastPanelOpenAt = now;
      target.click();
      return true;
    };
    window.__museFindAuthPrompt = findApprovalTarget;
    window.__museHasPendingApproval = hasPendingApproval;
    if (!Array.isArray(window.__museAutoApproveLog)) window.__museAutoApproveLog = [];
    window.__museAutoApproveDrainLog = () => window.__museAutoApproveLog.splice(0, window.__museAutoApproveLog.length);
    window.__museScanAutoApprove = () => {
      if (window.__museAutoApprove !== true) return false;
      const btn = findApprovalTarget();
      if (!btn) {
        try { maybeOpenApprovalsPanel(); } catch (_) {}
        return false;
      }
      const now = Date.now();
      const cd = Math.max(1500, Number(window.__museAutoApproveCooldownMs) || 4000);
      if (now - (clickedAt.get(btn) || 0) < cd) return false;
      while (clickTimes.length && now - clickTimes[0] > 60000) clickTimes.shift();
      if (clickTimes.length >= 12) return false;
      clickedAt.set(btn, now);
      clickTimes.push(now);
      btn.click();
      window.__museAutoApproveLog.push({
        at: now,
        label: getLbl(btn) + (window.__museAutoApproveFull === true ? ' (Full)' : ' (Filtered)')
      });
      if (window.__museAutoApproveLog.length > 100) window.__museAutoApproveLog.splice(0, window.__museAutoApproveLog.length - 100);
      return true;
    };
    setInterval(() => { try { if (window.__museAutoApprove === true) window.__museScanAutoApprove(); } catch (_) {} }, 1400);
  } catch (_) {}
})();
"""#
}
