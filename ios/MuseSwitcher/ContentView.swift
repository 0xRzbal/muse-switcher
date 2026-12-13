import SwiftUI
import UIKit
import WebKit

/// Root navigation, redesigned for the iPhone this app actually runs on.
///
/// The old NavigationSplitView is an iPad pattern: on a phone it collapses
/// into a sidebar list you have to go back to for every switch, and the
/// dashboard hid inside it as just another row. Now the dashboard IS the
/// root of a NavigationStack, an account pushes on top of it (so the native
/// back button and edge-swipe return to the dashboard), and switching
/// accounts from inside an account is one tap on the name pill in the
/// navigation bar, which opens the switcher sheet with mini quota bars.
///
/// `store.selection` stays the single source of truth — it is already
/// persisted, and the add-account flow drives it — and the navigation path
/// simply mirrors it. Both directions are guarded by equality checks, so
/// syncing settles instead of looping.
struct ContentView: View {
    @EnvironmentObject private var store: AccountStore
    @ObservedObject private var webViewManager = WebViewManager.shared
    @State private var showAddAccount = false
    @State private var path: [UUID] = []
    @State private var currentWebView: WKWebView?
    @State private var currentAccountID: UUID?
    @State private var showDownloadShare = false
    @AppStorage("keepAwakeForAutoApprove") private var keepAwake = false
    @Environment(\.scenePhase) private var scenePhase

    var body: some View {
        NavigationStack(path: $path) {
            DashboardView(onAddAccount: { showAddAccount = true })
                .navigationDestination(for: UUID.self) { id in
                    accountDestination(id: id)
                }
        }
        .onAppear {
            applySelection(store.selection)
            applyKeepAwake()
        }
        .onChange(of: keepAwake) { _, _ in applyKeepAwake() }
        .onChange(of: scenePhase) { _, _ in applyKeepAwake() }
        .onDisappear {
            UIApplication.shared.isIdleTimerDisabled = false
        }
        .onChange(of: store.selection) { _, newSelection in
            applySelection(newSelection)
        }
        .onChange(of: path) { _, newPath in
            // The system changed the path (back button / edge swipe):
            // bring the store along. Selection-driven changes already
            // match, so these guards make them no-ops.
            if newPath.isEmpty {
                if store.selection != nil, store.selection != .dashboard {
                    store.selectDashboard()
                }
            } else if let id = newPath.last, store.selection != .account(id) {
                store.selectAccount(id: id)
            }
        }
        .sheet(isPresented: $showAddAccount) {
            AddAccountView()
        }
        // Login popup, at the root so it shows above whichever screen
        // opened it (account, dashboard, group chat). It is driven by
        // WebViewManager.popupWebView and nothing else: it appears when
        // a login popup is created and disappears when the manager
        // clears it, so it can never be a hidden window.
        .fullScreenCover(isPresented: popupBinding) {
            if let popup = webViewManager.popupWebView {
                PopupWebView(popup: popup)
            }
        }
        .overlay(alignment: .top) {
            if keepAwake && scenePhase == .active {
                Text("☀️ Keep-awake on — screen stays on for auto-approve")
                    .font(.caption.weight(.semibold))
                    .padding(.horizontal, 12)
                    .padding(.vertical, 6)
                    .background(.orange.opacity(0.9), in: Capsule())
                    .foregroundStyle(.white)
                    .padding(.top, 4)
            }
        }
        // Download banner: progress, then "Saved …" with a Share button
        // (move the file to iCloud/Files), or the failure — a download
        // is never silent. The file itself is in the app's Documents,
        // visible in Files › On My iPhone › Muse Switcher.
        .overlay(alignment: .bottom) {
            if let message = webViewManager.downloadMessage {
                HStack(spacing: 12) {
                    Text(message)
                        .font(.footnote)
                        .lineLimit(2)
                    Spacer(minLength: 0)
                    if webViewManager.downloadedFileURL != nil {
                        Button("Share") { showDownloadShare = true }
                            .font(.footnote.bold())
                    }
                    Button {
                        webViewManager.dismissDownloadMessage()
                    } label: {
                        Image(systemName: "xmark.circle.fill")
                    }
                    .accessibilityLabel("Dismiss")
                }
                .padding(.horizontal, 14)
                .padding(.vertical, 10)
                .background(.regularMaterial, in: RoundedRectangle(cornerRadius: 14))
                .shadow(radius: 8, y: 2)
                .padding(.horizontal, 16)
                .padding(.bottom, 12)
            }
        }
        .sheet(isPresented: $showDownloadShare) {
            if let fileURL = webViewManager.downloadedFileURL {
                ShareSheet(items: [fileURL])
            }
        }
    }

    /// Binding for the login popup cover. Clearing it from the UI side
    /// (there is no swipe-to-dismiss on a full-screen cover, so this is
    /// only the programmatic path) closes the popup in the manager.
    private var popupBinding: Binding<Bool> {
        Binding(
            get: { webViewManager.popupWebView != nil },
            set: { showing in
                if !showing, let popup = webViewManager.popupWebView {
                    webViewManager.dismissPopup(popup)
                }
            }
        )
    }

    // MARK: - Destination

    /// Keep-awake for auto-approve: iOS suspends background apps, so
    /// the honest mobile mode is "app in front, screen stays on".
    /// The idle timer is restored the moment the toggle goes off or
    /// the app leaves the foreground.
    private func applyKeepAwake() {
        UIApplication.shared.isIdleTimerDisabled = keepAwake && scenePhase == .active
    }

    @ViewBuilder
    private func accountDestination(id: UUID) -> some View {
        if let account = store.account(id: id),
           currentAccountID == id,
           let webView = currentWebView {
            // The id pins the screen to this account: switching accounts
            // rebuilds the SwiftUI wrapper so it shows the other account's
            // web view, while WebViewManager keeps owning the WKWebView
            // itself — the page is never recreated or reloaded.
            AccountScreenView(account: account, webView: webView)
                .id(id)
        } else if store.account(id: id) != nil {
            // Path arrived before the web view was prepared; prepare it now.
            ProgressView("Opening account…")
                .onAppear { applySelection(.account(id)) }
        } else {
            // The account was deleted while its screen was on the stack.
            VStack(spacing: 16) {
                Image(systemName: "person.crop.circle.badge.xmark")
                    .font(.largeTitle)
                    .foregroundStyle(.secondary)
                Text("This account no longer exists.")
                    .foregroundStyle(.secondary)
                Button("Back to dashboard") {
                    store.selectDashboard()
                }
                .buttonStyle(.borderedProminent)
            }
            .padding()
        }
    }

    // MARK: - Switching

    private func applySelection(_ selection: SidebarSelection?) {
        guard case let .account(id) = selection,
              let account = store.account(id: id) else {
            // Dashboard: save the leaving account's cookies. The web view
            // reference is kept (the manager retains it anyway) so the pop
            // animation still shows the page instead of a spinner, and
            // reopening the same account is instant.
            if let previous = currentAccountID {
                WebViewManager.shared.saveCookies(for: previous, into: store)
            }
            if !path.isEmpty {
                path = []
            }
            return
        }
        if let previous = currentAccountID, previous != id {
            WebViewManager.shared.saveCookies(for: previous, into: store)
        }
        // Also recreate when the manager discarded this account's
        // view under us (proxy change, group-chat memory cleanup):
        // currentWebView would otherwise point at a torn-down
        // about:blank page and reopening would show it forever.
        if currentAccountID != id || currentWebView == nil
            || WebViewManager.shared.existingWebView(for: id) !== currentWebView {
            currentAccountID = id
            currentWebView = WebViewManager.shared.webView(for: account)
        }
        store.recordOpened(id: id)
        if path != [id] {
            path = [id]
        }
    }
}

// MARK: - Account screen

/// The real desktop muse.ai, full screen. The only chrome is the thin
/// navigation bar: native back to the dashboard on the left, a tappable
/// account pill (avatar, name, quota left) in the middle that opens the
/// switcher, reload and a small menu on the right. Nothing is drawn over
/// the page itself.
struct AccountScreenView: View {
    let account: MuseAccount
    let webView: WKWebView

    @EnvironmentObject private var store: AccountStore
    @ObservedObject private var quota = QuotaService.shared
    @State private var showSwitcher = false
    @State private var showAutoApproveConfirmation = false

    private var autoApproveOn: Bool {
        store.account(id: account.id)?.autoApprove ?? false
    }

    var body: some View {
        MuseWebView(webView: webView)
            .navigationTitle(account.name)
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .principal) {
                    switcherPill
                }
                ToolbarItemGroup(placement: .navigationBarTrailing) {
                    Button {
                        webView.reload()
                    } label: {
                        Label("Reload", systemImage: "arrow.clockwise")
                    }
                    Menu {
                        Button {
                            showSwitcher = true
                        } label: {
                            Label("Switch account", systemImage: "person.2")
                        }
                        Button {
                            QuotaService.shared.refresh(accountID: account.id, webView: webView, force: true)
                        } label: {
                            Label("Refresh quota", systemImage: "gauge")
                        }
                        Button {
                            webView.reload()
                        } label: {
                            Label("Reload page", systemImage: "arrow.clockwise")
                        }
                        if autoApproveOn {
                            Button {
                                store.setAutoApprove(id: account.id, enabled: false)
                            } label: {
                                Label("Auto-approve ON — turn off", systemImage: "checkmark.shield.fill")
                            }
                        } else {
                            Button {
                                showAutoApproveConfirmation = true
                            } label: {
                                Label("Turn on auto-approve…", systemImage: "checkmark.shield")
                            }
                        }
                        Divider()
                        Button {
                            store.selectDashboard()
                        } label: {
                            Label("Dashboard", systemImage: "square.grid.2x2")
                        }
                    } label: {
                        Label("More actions", systemImage: "ellipsis.circle")
                    }
                }
            }
            .sheet(isPresented: $showSwitcher) {
                AccountSwitcherView(currentAccountID: account.id)
            }
            .confirmationDialog("Turn on auto-approve?", isPresented: $showAutoApproveConfirmation, titleVisibility: .visible) {
                Button("Turn on for \(account.name)") {
                    store.setAutoApprove(id: account.id, enabled: true)
                }
                Button("Cancel", role: .cancel) {}
            } message: {
                Text("One-time tool “Allow” buttons for this account only will be clicked automatically, without waiting for you. Payment/purchase, sending email or messages to people, deleting data, password/credential/security changes, “Always allow”, and anything ambiguous still stay manual — but detection is text-based and cannot be perfect.")
            }
            .task {
                // Collect auto-approve clicks into the audit log while this
                // account is on screen.
                while !Task.isCancelled {
                    WebViewManager.shared.drainAutoApproveLog(accountID: account.id)
                    try? await Task.sleep(nanoseconds: 5_000_000_000)
                }
            }
    }

    private var switcherPill: some View {
        Button {
            showSwitcher = true
        } label: {
            HStack(spacing: 8) {
                AccountAvatar(account: account, size: 28, showsStatus: false)
                VStack(alignment: .leading, spacing: 0) {
                    Text(account.name)
                        .font(.subheadline.weight(.semibold))
                        .foregroundStyle(.primary)
                        .lineLimit(1)
                    if let quotaText = quotaPillText {
                        Text(quotaText)
                            .font(.caption2.weight(.semibold))
                            .foregroundStyle(quotaPillColor)
                            .lineLimit(1)
                    }
                }
                Image(systemName: "chevron.up.chevron.down")
                    .font(.caption2.weight(.semibold))
                    .foregroundStyle(.secondary)
            }
            .padding(.leading, 4)
            .padding(.trailing, 10)
            .padding(.vertical, 4)
            .background(Capsule().fill(Color(uiColor: .secondarySystemFill)))
            .contentShape(Capsule())
        }
        .buttonStyle(.plain)
        .accessibilityLabel("Switch account, currently \(account.name)")
        .accessibilityHint(quotaPillText ?? "Quota not checked yet")
    }

    private var quotaPillText: String? {
        guard let snapshot = quota.snapshots[account.id] else { return nil }
        if let remaining = snapshot.displayPlanRemainingPercent {
            return "\(remaining)% left"
        }
        return snapshot.planValue.isEmpty ? nil : snapshot.planValue
    }

    private var quotaPillColor: Color {
        if let snapshot = quota.snapshots[account.id],
           let remaining = snapshot.displayPlanRemainingPercent {
            return AppTheme.quotaColor(remainingPercent: remaining)
        }
        return .secondary
    }
}

// MARK: - Login popup

/// The in-app login popup (Meta / Google / Apple sign-in): the auth page
/// in the account's own cookie store, full screen. The title shows the
/// page's host so the user can see they are on the real
/// accounts.google.com / Meta page, and Close is always visible — the
/// popup is only ever on screen while WebViewManager.popupWebView is
/// non-nil, and every close path (Close button, window.close from the
/// page, the muse.ai redirect after a finished login) clears that same
/// state.
struct PopupWebView: View {
    let popup: WKWebView

    @ObservedObject private var webViewManager = WebViewManager.shared

    var body: some View {
        NavigationStack {
            MuseWebView(webView: popup)
                .navigationTitle(webViewManager.popupHost ?? "Sign in")
                .navigationBarTitleDisplayMode(.inline)
                .toolbar {
                    ToolbarItem(placement: .cancellationAction) {
                        Button("Close") {
                            WebViewManager.shared.dismissPopup(popup)
                        }
                    }
                }
        }
    }
}

// MARK: - Account switcher sheet

/// Fast switching without leaving the account screen: every account with
/// its mini quota bar, the current one checked, and the dashboard one row
/// away. Quota shown here is whatever was last checked — opening this sheet
/// never spins up web views for accounts that are not already live.
struct AccountSwitcherView: View {
    let currentAccountID: UUID

    @EnvironmentObject private var store: AccountStore
    @ObservedObject private var quota = QuotaService.shared
    @Environment(\.dismiss) private var dismiss

    var body: some View {
        NavigationStack {
            List {
                Section {
                    Button {
                        dismiss()
                        store.selectDashboard()
                    } label: {
                        HStack(spacing: 12) {
                            Image(systemName: "square.grid.2x2.fill")
                                .font(.title3)
                                .foregroundStyle(Color.indigo)
                                .frame(width: 40, height: 40)
                                .background(Circle().fill(Color.indigo.opacity(0.12)))
                            VStack(alignment: .leading, spacing: 2) {
                                Text("Dashboard")
                                    .font(.body.weight(.semibold))
                                    .foregroundStyle(.primary)
                                Text("All accounts and quota")
                                    .font(.caption)
                                    .foregroundStyle(.secondary)
                            }
                            Spacer()
                            Image(systemName: "chevron.right")
                                .font(.caption.weight(.semibold))
                                .foregroundStyle(.tertiary)
                        }
                        .contentShape(Rectangle())
                    }
                    .buttonStyle(.plain)
                }

                Section("Accounts") {
                    ForEach(store.accounts) { account in
                        accountRow(account)
                    }
                }
            }
            .listStyle(.insetGrouped)
            .navigationTitle("Switch account")
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .cancellationAction) {
                    Button("Cancel") { dismiss() }
                }
            }
        }
        .presentationDetents([.medium, .large])
        .presentationDragIndicator(.visible)
    }

    private func accountRow(_ account: MuseAccount) -> some View {
        let isCurrent = account.id == currentAccountID
        return Button {
            dismiss()
            if !isCurrent {
                store.selectAccount(id: account.id)
            }
        } label: {
            HStack(spacing: 12) {
                AccountAvatar(account: account, size: 40)
                VStack(alignment: .leading, spacing: 2) {
                    Text(account.name)
                        .font(.body.weight(.semibold))
                        .foregroundStyle(.primary)
                        .lineLimit(1)
                    Text(account.email ?? (account.isLoggedIn ? "Logged in" : "Not logged in"))
                        .font(.caption)
                        .foregroundStyle(.secondary)
                        .lineLimit(1)
                    if let proxy = account.proxy {
                        Label(proxy.badgeText, systemImage: "network")
                            .font(.caption2.weight(.semibold))
                            .foregroundStyle(proxy.enabled ? Color.indigo : Color.secondary)
                            .lineLimit(1)
                    }
                }
                Spacer(minLength: 8)
                if quota.refreshing.contains(account.id) {
                    ProgressView()
                        .controlSize(.small)
                } else {
                    QuotaMiniReadout(snapshot: quota.snapshots[account.id])
                }
                if isCurrent {
                    Image(systemName: "checkmark.circle.fill")
                        .foregroundStyle(Color.accentColor)
                        .accessibilityLabel("Current account")
                }
            }
            .contentShape(Rectangle())
        }
        .buttonStyle(.plain)
    }
}
