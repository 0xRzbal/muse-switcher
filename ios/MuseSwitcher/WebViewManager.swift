import Foundation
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
    func downloadDidFinish(fileURL: URL) {
        downloadedFileURL = fileURL
        downloadMessage = "Saved \(fileURL.lastPathComponent) — in Files › On My iPhone › Muse Switcher"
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
        config.websiteDataStore = WKWebsiteDataStore(forIdentifier: account.id)
        // Ask for the desktop site, not the mobile one.
        config.defaultWebpagePreferences.preferredContentMode = .desktop
        config.allowsInlineMediaPlayback = true
        config.userContentController.addUserScript(WKUserScript(
            source: QuotaService.userScriptSource,
            injectionTime: .atDocumentStart,
            forMainFrameOnly: false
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
        if navigationAction.shouldPerformDownload {
            // The page/link explicitly asked for a download (download
            // attribute): hand it to WKDownload, in whichever web view
            // (account or popup) it was tapped.
            logNav("download-action", host: url.host)
            decisionHandler(.download)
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
    func webView(_ webView: WKWebView, decidePolicyFor navigationResponse: WKNavigationResponse, decisionHandler: @escaping (WKNavigationResponsePolicy) -> Void) {
        let disposition = (navigationResponse.response as? HTTPURLResponse)?
            .value(forHTTPHeaderField: "Content-Disposition")?.lowercased() ?? ""
        if !navigationResponse.canShowMIMEType || disposition.contains("attachment") {
            logNav("download-response", host: navigationResponse.response.url?.host)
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
