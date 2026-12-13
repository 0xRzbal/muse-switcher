import SwiftUI
import UIKit
import UniformTypeIdentifiers
import WebKit

/// Home screen: a summary card, one card per account with its quota at a
/// glance, and plain-cookie backup export/import. The backup format is the
/// same as the Mac app's, so accounts move between the Mac and iPhone apps.
///
/// Quota is filled in automatically when an account is opened. This screen
/// never opens web views on its own: the refresh button (and pull to
/// refresh) only re-check accounts whose web view is already live, and an
/// account that was never checked simply says so.
struct DashboardView: View {
    let onAddAccount: () -> Void

    @EnvironmentObject private var store: AccountStore
    @ObservedObject private var quota = QuotaService.shared
    @ObservedObject private var updateChecker = UpdateChecker.shared
    @State private var showImporter = false
    @State private var activeSheet: DashboardSheet?
    @State private var alertMessage: String?
    @State private var showAlert = false
    @State private var pendingDeletion: MuseAccount?
    @State private var showDeleteConfirmation = false
    @State private var showGroupChats = false
    @State private var pendingAutoApprove: MuseAccount?
    @State private var showAutoApproveConfirmation = false
    @AppStorage("keepAwakeForAutoApprove") private var keepAwake = false
    @State private var accountSearch = ""

    /// Accounts matching the dashboard search field (name or email,
    /// case-insensitive). Display only: order and data are untouched,
    /// and an empty query shows every account again.
    private var filteredAccounts: [MuseAccount] {
        let query = accountSearch.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !query.isEmpty else { return store.accounts }
        return store.accounts.filter { account in
            account.name.localizedCaseInsensitiveContains(query)
                || (account.email?.localizedCaseInsensitiveContains(query) ?? false)
        }
    }

    var body: some View {
        ScrollView {
            VStack(alignment: .leading, spacing: 24) {
                if let update = updateChecker.availableUpdate {
                    updateBanner(update)
                        .padding(.horizontal, 16)
                }
                if store.accounts.isEmpty {
                    emptyState
                        .padding(.horizontal, 16)
                } else {
                    summaryCard
                        .padding(.horizontal, 16)
                }
                // Updates is NOT swipeable: its own full-width row,
                // always fully visible. Only the three cards below
                // it swipe sideways.
                updatesSection
                    .padding(.horizontal, 16)
                cardsCarousel
                if !store.accounts.isEmpty {
                    accountsSection
                }
            }
            .padding(.top, 8)
            .padding(.bottom, 32)
            .frame(maxWidth: .infinity, alignment: .leading)
        }
        .scrollDismissesKeyboard(.interactively)
        .background(Color(uiColor: .systemGroupedBackground))
        .navigationTitle("Muse Switcher")
        .toolbar {
            ToolbarItem(placement: .navigationBarTrailing) {
                Button {
                    onAddAccount()
                } label: {
                    Label("Add account", systemImage: "plus")
                }
            }
        }
        .refreshable {
            refreshLiveAccounts()
        }
        .onAppear {
            // At most one GitHub check per day; the checker itself
            // enforces that, so appearing again is a no-op.
            updateChecker.checkIfDue()
        }
        .fileImporter(isPresented: $showImporter, allowedContentTypes: [.json], allowsMultipleSelection: false) { result in
            importBackup(result: result)
        }
        .sheet(item: $activeSheet) { sheet in
            switch sheet {
            case .manage:
                ManageAccountsView()
            case .rename(let account):
                RenameAccountView(account: account)
            case .proxy(let account):
                ProxySettingsView(account: account)
            case .share(let url):
                ShareSheet(items: [url])
            }
        }
        .fullScreenCover(isPresented: $showGroupChats) {
            GroupChatsView()
        }
        .alert("Import backup", isPresented: $showAlert) {
            Button("OK", role: .cancel) {}
        } message: {
            Text(alertMessage ?? "")
        }
        .confirmationDialog("Delete account?", isPresented: $showDeleteConfirmation, titleVisibility: .visible) {
            if let account = pendingDeletion {
                Button("Delete \(account.name)", role: .destructive) {
                    deleteMuseAccount(account, from: store)
                    pendingDeletion = nil
                }
            }
            Button("Cancel", role: .cancel) {
                pendingDeletion = nil
            }
        } message: {
            Text("The account, its saved session cookies and its quota are removed from this iPhone. This cannot be undone.")
        }
        .confirmationDialog("Auto-approve for \(pendingAutoApprove?.name ?? "account")?", isPresented: $showAutoApproveConfirmation, titleVisibility: .visible) {
            if let account = pendingAutoApprove {
                Button("Filtered — danger cards stay manual") {
                    store.setAutoApprove(id: account.id, enabled: true, full: false)
                    pendingAutoApprove = nil
                }
                Button("Full — allow everything", role: .destructive) {
                    store.setAutoApprove(id: account.id, enabled: true, full: true)
                    pendingAutoApprove = nil
                }
            }
            Button("Cancel", role: .cancel) {
                pendingAutoApprove = nil
            }
        } message: {
            Text("Filtered: one-time tool “Allow” buttons for this account are clicked automatically, including publish/post/upload/schedule content. Payment/purchase, sending email or messages to people, cards whose main purpose is deleting, password/credential/security changes, “Always allow”, and anything ambiguous stay manual.\n\nFull: EVERY standard one-time “Allow”/“Approve” card is clicked automatically, whatever the task — including payment, deleting and password cards. Only “Always allow” (permanent permission) is never clicked. Full is dangerous: only choose it for an account where that is really what you want. Detection is text-based and cannot be perfect in either mode.")
        }
    }

    // MARK: - Update banner

    /// Shown only when the latest GitHub release is newer than this
    /// build and that version was not dismissed with Later. iOS cannot
    /// install the update itself, so Update just opens the release page
    /// in Safari and the card says plainly how installing works.
    private func updateBanner(_ update: UpdateChecker.AvailableUpdate) -> some View {
        VStack(alignment: .leading, spacing: 12) {
            HStack(alignment: .top, spacing: 14) {
                Image(systemName: "arrow.down.circle.fill")
                    .font(.title3.weight(.semibold))
                    .foregroundStyle(.white)
                    .frame(width: 52, height: 52)
                    .background(RoundedRectangle(cornerRadius: 15, style: .continuous).fill(AppTheme.heroGradient))
                    .accessibilityHidden(true)
                VStack(alignment: .leading, spacing: 2) {
                    Text("Update v\(update.version) available")
                        .font(.headline)
                        .foregroundStyle(.primary)
                    Text("You have v\(updateChecker.currentVersion ?? "—"). On iOS the new version still installs via Sideloadly, AltStore or Xcode.")
                        .font(.subheadline)
                        .foregroundStyle(.secondary)
                        .multilineTextAlignment(.leading)
                }
                Spacer(minLength: 8)
            }
            HStack(spacing: 12) {
                Spacer(minLength: 8)
                Button("Later") {
                    updateChecker.dismissAvailableUpdate()
                }
                .buttonStyle(.bordered)
                .accessibilityHint("Hides this update until a newer version is released")
                Button("Update") {
                    UIApplication.shared.open(update.releaseURL)
                }
                .buttonStyle(.borderedProminent)
                .accessibilityHint("Opens the v\(update.version) release page in Safari")
            }
        }
        .padding(16)
        .frame(maxWidth: .infinity, alignment: .leading)
        .appCard()
    }

    // MARK: - Summary

    private var summaryCard: some View {
        VStack(alignment: .leading, spacing: 14) {
            HStack(alignment: .top, spacing: 12) {
                VStack(alignment: .leading, spacing: 2) {
                    Text(accountCountText)
                        .font(.title2.weight(.bold))
                    Text(summarySubtitle)
                        .font(.subheadline)
                        .foregroundStyle(Color.white.opacity(0.85))
                }
                Spacer(minLength: 8)
                if !WebViewManager.shared.liveAccountIDs.isEmpty {
                    refreshButton
                }
            }

            Divider()
                .overlay(Color.white.opacity(0.25))

            if let best = bestQuota {
                HStack(spacing: 12) {
                    Image(systemName: "bolt.fill")
                        .font(.subheadline.weight(.bold))
                        .frame(width: 36, height: 36)
                        .background(Circle().fill(Color.white.opacity(0.2)))
                    VStack(alignment: .leading, spacing: 1) {
                        Text("Most quota left")
                            .font(.caption.weight(.semibold))
                            .foregroundStyle(Color.white.opacity(0.85))
                        Text("\(best.account.name) — \(best.remaining)% left")
                            .font(.headline)
                            .lineLimit(1)
                    }
                    Spacer(minLength: 8)
                    Button("Open") {
                        store.selectAccount(id: best.account.id)
                    }
                    .font(.subheadline.weight(.bold))
                    .foregroundStyle(Color.indigo)
                    .padding(.horizontal, 14)
                    .padding(.vertical, 7)
                    .background(Capsule().fill(Color.white))
                    .buttonStyle(.plain)
                }
            } else {
                Label("Open an account and its quota will show up here.", systemImage: "gauge")
                    .font(.subheadline)
                    .foregroundStyle(Color.white.opacity(0.9))
            }
        }
        .foregroundStyle(.white)
        .padding(20)
        .frame(maxWidth: .infinity, alignment: .leading)
        .background(AppTheme.heroGradient)
        .overlay(alignment: .topTrailing) {
            Circle()
                .fill(Color.white.opacity(0.12))
                .frame(width: 170, height: 170)
                .offset(x: 55, y: -75)
                .accessibilityHidden(true)
        }
        .overlay(alignment: .bottomTrailing) {
            Circle()
                .fill(Color.white.opacity(0.08))
                .frame(width: 110, height: 110)
                .offset(x: 30, y: 55)
                .accessibilityHidden(true)
        }
        .clipShape(RoundedRectangle(cornerRadius: AppTheme.cardCornerRadius, style: .continuous))
        .shadow(color: Color.indigo.opacity(0.3), radius: 12, x: 0, y: 6)
    }

    private var refreshButton: some View {
        Button {
            refreshLiveAccounts()
        } label: {
            HStack(spacing: 6) {
                if quota.refreshing.isEmpty {
                    Image(systemName: "arrow.clockwise")
                        .font(.caption.weight(.bold))
                } else {
                    ProgressView()
                        .controlSize(.small)
                        .tint(.white)
                }
                Text("Quota")
                    .font(.caption.weight(.bold))
            }
            .padding(.horizontal, 12)
            .padding(.vertical, 7)
            .background(Capsule().fill(Color.white.opacity(0.2)))
            .contentShape(Capsule())
        }
        .buttonStyle(.plain)
        .disabled(!quota.refreshing.isEmpty)
        .accessibilityLabel("Refresh quota for open accounts")
    }

    private var accountCountText: String {
        store.accounts.count == 1 ? "1 account" : "\(store.accounts.count) accounts"
    }

    private var summarySubtitle: String {
        let loggedIn = store.accounts.filter { $0.isLoggedIn }.count
        let checked = store.accounts.filter { quota.snapshots[$0.id] != nil }.count
        return "\(loggedIn) logged in · \(checked) quota checked"
    }

    /// The account with the most plan quota left, among checked accounts
    /// whose page reported a percentage.
    private var bestQuota: (account: MuseAccount, remaining: Int)? {
        var best: (account: MuseAccount, remaining: Int)? = nil
        for account in store.accounts {
            guard let snapshot = quota.snapshots[account.id],
                  let remaining = snapshot.displayPlanRemainingPercent else { continue }
            if let current = best, remaining <= current.remaining { continue }
            best = (account: account, remaining: remaining)
        }
        return best
    }

    /// Re-checks quota only where a web view is already alive. Accounts
    /// that were never opened stay untouched — no surprise page loads,
    /// no memory spike from opening every account at once.
    private func refreshLiveAccounts() {
        for id in WebViewManager.shared.liveAccountIDs {
            WebViewManager.shared.drainAutoApproveLog(accountID: id)
            if let webView = WebViewManager.shared.existingWebView(for: id) {
                QuotaService.shared.refresh(accountID: id, webView: webView, force: true)
            }
        }
    }

    // MARK: - Cards carousel

    /// Auto-approve, Group Chats and Backup in one horizontally
    /// swipeable row. Each card is 86% of the scroll width, so the
    /// next card peeks in at the screen edge as a hint that the row
    /// swipes sideways; the scroll view itself is full-bleed (the
    /// 16pt page inset is a scroll content margin, not padding
    /// around the scroll view), so a peeking card is cut by the
    /// screen edge, never mid-screen.
    ///
    /// Deliberately a plain HStack, NOT LazyHStack: a lazy stack
    /// only measures the children it has realized, so the row height
    /// was locked to the first (short) cards and the much taller
    /// Auto-approve card was clipped vertically -- its keep-awake
    /// toggle cut in half -- when swiped into view. With three
    /// cards there is nothing to gain from laziness; HStack measures
    /// every card up front, so the row is exactly as tall as the
    /// tallest card and nothing is clipped. fixedSize(vertical:)
    /// stops the outer vertical ScrollView from proposing a
    /// compressed height to the row. Section titles live inside
    /// their cards, so no title floats above the swipe row getting
    /// cut at the edge.
    private var cardsCarousel: some View {
        ScrollView(.horizontal, showsIndicators: false) {
            HStack(alignment: .top, spacing: 12) {
                autoApproveSection
                    .containerRelativeFrame(.horizontal, alignment: .leading) { length, _ in
                        length * 0.86
                    }
                groupChatsCard
                    .containerRelativeFrame(.horizontal, alignment: .leading) { length, _ in
                        length * 0.86
                    }
                backupSection
                    .containerRelativeFrame(.horizontal, alignment: .leading) { length, _ in
                        length * 0.86
                    }
            }
            .scrollTargetLayout()
            // Room for the card shadow inside the scroll bounds.
            .padding(.vertical, 8)
            .fixedSize(horizontal: false, vertical: true)
        }
        .scrollTargetBehavior(.viewAligned)
        .contentMargins(.horizontal, 16, for: .scrollContent)
    }

    // MARK: - Group chats

    private var groupChatsCard: some View {
        Button {
            showGroupChats = true
        } label: {
            HStack(spacing: 14) {
                Image(systemName: "person.3.sequence.fill")
                    .font(.title3.weight(.semibold))
                    .foregroundStyle(.white)
                    .frame(width: 52, height: 52)
                    .background(RoundedRectangle(cornerRadius: 15, style: .continuous).fill(AppTheme.heroGradient))
                    .accessibilityHidden(true)
                VStack(alignment: .leading, spacing: 2) {
                    Text("Group Chats")
                        .font(.headline)
                        .foregroundStyle(.primary)
                    Text("Your groups, with @mentions, roles, review and A2A relay.")
                        .font(.subheadline)
                        .foregroundStyle(.secondary)
                        .multilineTextAlignment(.leading)
                }
                Spacer(minLength: 8)
                Image(systemName: "chevron.right")
                    .font(.caption.weight(.semibold))
                    .foregroundStyle(.tertiary)
                    .accessibilityHidden(true)
            }
            .padding(16)
            // Stretch to the carousel row height (the tallest card)
            // instead of leaving empty background under a short card;
            // the icon/text stay vertically centred in the card.
            .frame(maxWidth: .infinity, maxHeight: .infinity, alignment: .leading)
            .appCard()
            .contentShape(RoundedRectangle(cornerRadius: AppTheme.cardCornerRadius, style: .continuous))
        }
        .buttonStyle(.plain)
        .accessibilityLabel("Group Chats")
        .accessibilityHint("Open your group chats")
    }

    // MARK: - Accounts

    private var accountsSection: some View {
        VStack(alignment: .leading, spacing: 12) {
            HStack(spacing: 8) {
                Text("Accounts")
                    .font(.title3.weight(.bold))
                Text(filteredAccounts.count == store.accounts.count
                    ? "\(store.accounts.count)"
                    : "\(filteredAccounts.count) of \(store.accounts.count)")
                    .font(.caption.weight(.bold))
                    .foregroundStyle(.secondary)
                    .padding(.horizontal, 8)
                    .padding(.vertical, 3)
                    .background(Capsule().fill(Color(uiColor: .secondarySystemFill)))
                Spacer()
                Button("Manage") {
                    activeSheet = .manage
                }
                .font(.subheadline.weight(.semibold))
                .accessibilityLabel("Manage accounts: reorder, rename or delete")
            }
            .padding(.horizontal, 16)

            HStack(spacing: 8) {
                Image(systemName: "magnifyingglass")
                    .foregroundStyle(.secondary)
                    .accessibilityHidden(true)
                TextField("Search accounts by name or email", text: $accountSearch)
                    .textInputAutocapitalization(.never)
                    .autocorrectionDisabled()
                    .submitLabel(.search)
                if !accountSearch.isEmpty {
                    Button {
                        accountSearch = ""
                    } label: {
                        Image(systemName: "xmark.circle.fill")
                            .foregroundStyle(.secondary)
                    }
                    .accessibilityLabel("Clear search")
                }
            }
            .padding(.horizontal, 12)
            .padding(.vertical, 10)
            .appCard()
            .padding(.horizontal, 16)

            if filteredAccounts.isEmpty {
                VStack(spacing: 6) {
                    Text("No accounts match \"\(accountSearch)\"")
                        .font(.subheadline.weight(.semibold))
                    Text("Try a different name or email, or clear the search to see all \(store.accounts.count) accounts.")
                        .font(.caption)
                        .foregroundStyle(.secondary)
                        .multilineTextAlignment(.center)
                }
                .frame(maxWidth: .infinity)
                .padding(.vertical, 16)
                .padding(.horizontal, 16)
            } else {
                accountsCarousel
            }
        }
    }

    /// The account cards swipe sideways, one full card plus the next
    /// peeking in at the edge. Same construction as cardsCarousel and
    /// for the same reason: a plain HStack measures every (filtered)
    /// card up front, so the row height is the tallest account card
    /// and no card is clipped vertically; a LazyHStack would lock
    /// the height to the first cards realized and cut taller cards
    /// (quota meters, proxy/auto-approve badges) off. Account cards
    /// are light views with no web views, so rendering them all is
    /// cheap at any realistic account count. Search stays above the
    /// row and simply changes which cards are in it; tap-to-open and
    /// the long-press context menu are unchanged, and reordering
    /// still lives in Manage.
    private var accountsCarousel: some View {
        ScrollView(.horizontal, showsIndicators: false) {
            HStack(alignment: .top, spacing: 12) {
                ForEach(filteredAccounts) { account in
                    accountCard(account)
                        .containerRelativeFrame(.horizontal, alignment: .leading) { length, _ in
                            length * 0.86
                        }
                }
            }
            .scrollTargetLayout()
            // Room for the card shadow inside the scroll bounds.
            .padding(.vertical, 8)
            .fixedSize(horizontal: false, vertical: true)
        }
        .scrollTargetBehavior(.viewAligned)
        .contentMargins(.horizontal, 16, for: .scrollContent)
    }

    private func accountCard(_ account: MuseAccount) -> some View {
        Button {
            store.selectAccount(id: account.id)
        } label: {
            VStack(alignment: .leading, spacing: 14) {
                HStack(spacing: 12) {
                    AccountAvatar(account: account)
                    VStack(alignment: .leading, spacing: 2) {
                        Text(account.name)
                            .font(.headline)
                            .foregroundStyle(.primary)
                            .lineLimit(1)
                        Text(account.email ?? (account.isLoggedIn ? "Logged in" : "Not logged in"))
                            .font(.subheadline)
                            .foregroundStyle(.secondary)
                            .lineLimit(1)
                        if let proxy = account.proxy {
                            Label(proxy.badgeText, systemImage: "network")
                                .font(.caption.weight(.semibold))
                                .foregroundStyle(proxy.enabled ? Color.indigo : Color.secondary)
                                .lineLimit(1)
                                .padding(.horizontal, 8)
                                .padding(.vertical, 3)
                                .background(Capsule().fill(
                                    proxy.enabled
                                        ? Color.indigo.opacity(0.12)
                                        : Color(uiColor: .secondarySystemFill)))
                                .accessibilityLabel(proxy.enabled
                                    ? "Dedicated proxy on, \(proxy.type.label), \(proxy.host) port \(proxy.port)"
                                    : "Proxy configured but off")
                        }
                    }
                    Spacer(minLength: 8)
                    if quota.refreshing.contains(account.id) {
                        ProgressView()
                            .controlSize(.small)
                    } else {
                        Image(systemName: "chevron.right")
                            .font(.caption.weight(.semibold))
                            .foregroundStyle(.tertiary)
                    }
                }

                if account.autoApprove {
                    Label("Auto-approve \(account.autoApproveModeLabel) — tool Allow buttons are clicked automatically", systemImage: "checkmark.shield.fill")
                        .font(.caption.weight(.semibold))
                        .foregroundStyle(.orange)
                }

                quotaSection(for: account)
            }
            .padding(16)
            // Equal height with the tallest card in the row; content
            // stays pinned to the top of the card.
            .frame(maxWidth: .infinity, maxHeight: .infinity, alignment: .topLeading)
            .appCard()
            .contentShape(RoundedRectangle(cornerRadius: AppTheme.cardCornerRadius, style: .continuous))
        }
        .buttonStyle(.plain)
        .accessibilityHint("Opens this account")
        .contextMenu {
            Button {
                store.selectAccount(id: account.id)
            } label: {
                Label("Open account", systemImage: "arrow.up.forward.app")
            }
            Button {
                activeSheet = .rename(account)
            } label: {
                Label("Rename", systemImage: "pencil")
            }
            Button {
                activeSheet = .proxy(account)
            } label: {
                Label("Dedicated proxy…", systemImage: "network")
            }
            Button {
                activeSheet = .manage
            } label: {
                Label("Reorder accounts", systemImage: "arrow.up.arrow.down")
            }
            if account.autoApprove {
                Button {
                    store.setAutoApprove(id: account.id, enabled: false)
                } label: {
                    Label("Turn off auto-approve (\(account.autoApproveModeLabel))", systemImage: "checkmark.shield")
                }
                Button {
                    pendingAutoApprove = account
                    showAutoApproveConfirmation = true
                } label: {
                    Label("Change auto-approve mode…", systemImage: "checkmark.shield")
                }
            } else {
                Button {
                    pendingAutoApprove = account
                    showAutoApproveConfirmation = true
                } label: {
                    Label("Turn on auto-approve…", systemImage: "checkmark.shield")
                }
            }
            Divider()
            Button(role: .destructive) {
                pendingDeletion = account
                showDeleteConfirmation = true
            } label: {
                Label("Delete account", systemImage: "trash")
            }
        }
    }

    @ViewBuilder
    private func quotaSection(for account: MuseAccount) -> some View {
        if let snapshot = quota.snapshots[account.id] {
            VStack(alignment: .leading, spacing: 12) {
                QuotaMeter(
                    label: snapshot.planLabel,
                    value: snapshot.planValue,
                    subtext: snapshot.planSubtext,
                    remainingPercent: snapshot.displayPlanRemainingPercent
                )
                if snapshot.extraLabel != nil || snapshot.extraValue != nil {
                    QuotaMeter(
                        label: snapshot.extraLabel ?? "Additional tokens",
                        value: snapshot.extraValue ?? "",
                        subtext: snapshot.extraSubtext,
                        remainingPercent: snapshot.displayExtraRemainingPercent
                    )
                }
                Label("Checked \(AppTheme.relativeText(for: snapshot.checkedAt))", systemImage: "clock")
                    .font(.caption)
                    .foregroundStyle(.secondary)
            }
        } else {
            HStack(spacing: 8) {
                Image(systemName: "gauge")
                    .foregroundStyle(.secondary)
                Text("Open to check quota" + lastOpenedText(account))
                    .font(.subheadline)
                    .foregroundStyle(.secondary)
                Spacer(minLength: 0)
            }
            .padding(.horizontal, 12)
            .padding(.vertical, 10)
            .background(
                RoundedRectangle(cornerRadius: 12, style: .continuous)
                    .fill(Color(uiColor: .tertiarySystemFill))
            )
        }
    }

    private func lastOpenedText(_ account: MuseAccount) -> String {
        guard let date = account.lastOpenedAt else { return "" }
        return " · last opened " + AppTheme.relativeText(for: date)
    }

    // MARK: - Empty state

    private var emptyState: some View {
        VStack(spacing: 16) {
            Image(systemName: "person.2.fill")
                .font(.system(size: 34, weight: .semibold))
                .foregroundStyle(.white)
                .frame(width: 84, height: 84)
                .background(Circle().fill(AppTheme.heroGradient))
                .shadow(color: Color.indigo.opacity(0.35), radius: 12, x: 0, y: 6)
                .accessibilityHidden(true)
            VStack(spacing: 6) {
                Text("No accounts yet")
                    .font(.title2.weight(.bold))
                Text("Add your first Muse account and switch between accounts without logging in again. Each one keeps its own isolated session, with the real desktop muse.ai.")
                    .font(.subheadline)
                    .foregroundStyle(.secondary)
                    .multilineTextAlignment(.center)
            }
            Button {
                onAddAccount()
            } label: {
                Label("Add account", systemImage: "plus")
                    .font(.headline)
                    .frame(maxWidth: .infinity)
            }
            .buttonStyle(.borderedProminent)
            .controlSize(.large)
            Button {
                showImporter = true
            } label: {
                Label("Import a backup instead", systemImage: "square.and.arrow.down")
                    .font(.subheadline.weight(.semibold))
            }
        }
        .padding(24)
        .frame(maxWidth: .infinity)
        .appCard()
        .padding(.top, 24)
    }

    // MARK: - Auto-approve audit

    private var autoApproveSection: some View {
        VStack(alignment: .leading, spacing: 8) {
            Text("Auto-approve")
                .font(.title3.weight(.bold))
            Text("Off by default, per account (long-press an account card): Filtered clicks one-time “Allow” buttons but keeps payment, sending email/messages to people, delete-purpose, password/security and “Always allow” cards manual — publish/post/upload/schedule content is allowed. Full clicks every standard one-time “Allow”/“Approve” card whatever the task, payment/delete/password included; only “Always allow” is never clicked. While the app is in front, up to 4 auto-approve accounts are watched in hidden pages (rotating every 60 seconds when more are on), so you do not need to open each chat. The setting is local to this iPhone and is not included in cookie backups.")
                .font(.caption)
                .foregroundStyle(.secondary)
            Divider()
            Toggle(isOn: $keepAwake) {
                VStack(alignment: .leading, spacing: 2) {
                    Text("Keep screen awake for auto-approve")
                        .font(.subheadline.weight(.semibold))
                    Text("iOS cannot run auto-approve in the background. With this on, the screen will not dim or lock while Muse Switcher is in front, so approvals keep being clicked while you are away. You can leave the app on the dashboard — auto-approve accounts are watched in hidden pages. Uses more battery.")
                        .font(.caption)
                        .foregroundStyle(.secondary)
                }
            }
            if keepAwake && !store.accounts.contains(where: { $0.autoApprove }) {
                Text("No account has auto-approve on yet — long-press an account card to turn it on.")
                    .font(.caption)
                    .foregroundStyle(.orange)
            }
            if store.autoApproveLog.isEmpty {
                Text("No auto-approvals logged yet.")
                    .font(.caption)
                    .foregroundStyle(.secondary)
            } else {
                ForEach(store.autoApproveLog.suffix(10).reversed()) { entry in
                    HStack(spacing: 8) {
                        Image(systemName: "checkmark.shield.fill")
                            .foregroundStyle(.orange)
                        Text("\(entry.accountName) · “\(entry.label)”")
                            .font(.caption.weight(.semibold))
                            .lineLimit(1)
                        Spacer(minLength: 8)
                        Text(entry.at, style: .time)
                            .font(.caption)
                            .foregroundStyle(.secondary)
                        Text(entry.at, style: .date)
                            .font(.caption)
                            .foregroundStyle(.secondary)
                    }
                }
            }
        }
        .padding(16)
        .frame(maxWidth: .infinity, maxHeight: .infinity, alignment: .topLeading)
        .appCard()
    }

    // MARK: - Updates

    /// Manual counterpart of the once-a-day automatic check: tapping
    /// checks GitHub right away (no daily throttle) and always reports
    /// back in place — a newer release also raises the banner at the
    /// top of the dashboard, even if that version was dismissed with
    /// Later before, because the user explicitly asked just now.
    private var updatesSection: some View {
        VStack(alignment: .leading, spacing: 12) {
            Text("Updates")
                .font(.title3.weight(.bold))

            VStack(spacing: 0) {
                Button {
                    updateChecker.checkManually()
                } label: {
                    HStack(spacing: 12) {
                        Image(systemName: "arrow.down.circle")
                            .font(.body.weight(.semibold))
                            .foregroundStyle(.white)
                            .frame(width: 36, height: 36)
                            .background(RoundedRectangle(cornerRadius: 9, style: .continuous).fill(Color.green))
                        VStack(alignment: .leading, spacing: 1) {
                            Text(updateChecker.isChecking ? "Checking for updates…" : "Check for updates")
                                .font(.body.weight(.semibold))
                                .foregroundStyle(.primary)
                            Text("Muse Switcher v\(updateChecker.currentVersion ?? "—")")
                                .font(.caption)
                                .foregroundStyle(.secondary)
                        }
                        Spacer(minLength: 8)
                        if updateChecker.isChecking {
                            ProgressView()
                        } else {
                            Image(systemName: "chevron.right")
                                .font(.caption.weight(.semibold))
                                .foregroundStyle(.tertiary)
                        }
                    }
                    .padding(.horizontal, 16)
                    .padding(.vertical, 12)
                    .contentShape(Rectangle())
                }
                .buttonStyle(.plain)
                // One check at a time: while a check (manual or the
                // daily automatic one) is running the row is disabled,
                // so double taps cannot stack up requests.
                .disabled(updateChecker.isChecking)
                .accessibilityHint("Checks GitHub for a newer Muse Switcher release now")
            }
            .appCard()

            if let message = updateChecker.manualCheckMessage {
                Label(message, systemImage: updateChecker.manualCheckFailed
                    ? "exclamationmark.triangle.fill"
                    : "checkmark.circle.fill")
                    .font(.caption.weight(.semibold))
                    .foregroundStyle(updateChecker.manualCheckFailed ? Color.orange : Color.green)
                    .padding(.horizontal, 4)
            }
        }
    }

    // MARK: - Backup

    private var backupSection: some View {
        VStack(alignment: .leading, spacing: 12) {
            Text("Backup")
                .font(.title3.weight(.bold))

            VStack(spacing: 0) {
                backupRow(
                    title: "Export all cookies",
                    subtitle: "Plain cookies backup (JSON)",
                    systemImage: "square.and.arrow.up",
                    tint: .blue
                ) {
                    exportBackup()
                }
                Divider()
                    .padding(.leading, 48)
                backupRow(
                    title: "Import backup",
                    subtitle: "Same format as the Mac app",
                    systemImage: "square.and.arrow.down",
                    tint: .indigo
                ) {
                    showImporter = true
                }
            }

            Label("The backup file is unprotected — treat it like a password. It uses the same format as the Mac app, so you can move accounts between devices. Proxy settings and passwords are not included.", systemImage: "lock.fill")
                .font(.caption)
                .foregroundStyle(.secondary)

            Spacer(minLength: 0)
        }
        .padding(16)
        .frame(maxWidth: .infinity, maxHeight: .infinity, alignment: .topLeading)
        .appCard()
    }

    private func backupRow(title: String, subtitle: String, systemImage: String, tint: Color, action: @escaping () -> Void) -> some View {
        Button(action: action) {
            HStack(spacing: 12) {
                Image(systemName: systemImage)
                    .font(.body.weight(.semibold))
                    .foregroundStyle(.white)
                    .frame(width: 36, height: 36)
                    .background(RoundedRectangle(cornerRadius: 9, style: .continuous).fill(tint))
                VStack(alignment: .leading, spacing: 1) {
                    Text(title)
                        .font(.body.weight(.semibold))
                        .foregroundStyle(.primary)
                    Text(subtitle)
                        .font(.caption)
                        .foregroundStyle(.secondary)
                }
                Spacer(minLength: 8)
                Image(systemName: "chevron.right")
                    .font(.caption.weight(.semibold))
                    .foregroundStyle(.tertiary)
            }
            .padding(.vertical, 12)
            .contentShape(Rectangle())
        }
        .buttonStyle(.plain)
    }

    private func exportBackup() {
        guard let data = CookieSync.exportData(accounts: store.accounts) else { return }
        let formatter = DateFormatter()
        formatter.dateFormat = "yyyy-MM-dd"
        let fileName = "muse-switcher-cookies-\(formatter.string(from: Date())).json"
        let url = FileManager.default.temporaryDirectory.appendingPathComponent(fileName)
        do {
            try data.write(to: url)
            activeSheet = .share(url)
        } catch {
            alertMessage = "Could not write the backup file."
            showAlert = true
        }
    }

    private func importBackup(result: Result<[URL], Error>) {
        switch result {
        case .success(let urls):
            guard let url = urls.first else { return }
            guard url.startAccessingSecurityScopedResource() else {
                alertMessage = "Could not access the selected file."
                showAlert = true
                return
            }
            defer { url.stopAccessingSecurityScopedResource() }
            guard let data = try? Data(contentsOf: url) else {
                alertMessage = "Could not read the selected file."
                showAlert = true
                return
            }
            let imported = CookieSync.importData(data, existing: store.accounts)
            guard !imported.added.isEmpty || imported.skipped > 0 else {
                alertMessage = "This file does not look like a Muse Switcher backup."
                showAlert = true
                return
            }
            for account in imported.added {
                store.addAccount(name: account.name, email: account.email, cookies: account.cookies)
            }
            let totalCookies = imported.added.reduce(0) { $0 + $1.cookieCount }
            alertMessage = "Imported \(imported.added.count) account(s) with \(totalCookies) cookies, skipped \(imported.skipped) duplicate(s)."
            showAlert = true
        case .failure:
            alertMessage = "Could not read the selected file."
            showAlert = true
        }
    }
}

/// The one sheet the dashboard can show at a time. A single item-driven
/// sheet instead of three stacked `sheet` modifiers, which SwiftUI has
/// historically been flaky about.
private enum DashboardSheet: Identifiable {
    case manage
    case rename(MuseAccount)
    case proxy(MuseAccount)
    case share(URL)

    var id: String {
        switch self {
        case .manage:
            return "manage"
        case .rename(let account):
            return "rename-\(account.id.uuidString)"
        case .proxy(let account):
            return "proxy-\(account.id.uuidString)"
        case .share(let url):
            return "share-\(url.path)"
        }
    }
}

/// Deletes an account. The store purges the account's web view, on-disk
/// session data and quota as part of removal, so this is the single delete
/// path shared by the dashboard card menu and the manage page (whose
/// Select mode calls the same store pass with the whole set) — they can
/// never drift.
@MainActor
func deleteMuseAccount(_ account: MuseAccount, from store: AccountStore) {
    store.removeAccount(id: account.id)
}

// MARK: - Manage accounts

/// Where reorder lives now that the dashboard is cards instead of a List,
/// plus rename, delete with confirmation per account, and a Select mode
/// for deleting several accounts at once.
///
/// The three modes are deliberately kept apart so their gestures can never
/// be confused:
///
/// - Normal: each row's menu renames or deletes that one account. Delete
///   is deliberately NOT the List's swipe-to-delete, so it always asks
///   first.
/// - Edit: the native drag handles reorder accounts. Select and Done step
///   aside while editing, so there is only ever one "Done" on screen.
/// - Select: no drag handles, no row menus, and the list carries no
///   onMove at all (so a long press cannot lift a row either) — tapping a
///   row only checks or unchecks it. Select All / Deselect All follows
///   the list as it is right now, a bottom bar counts the selection and
///   holds Delete (n), and Cancel leaves the mode with the selection
///   cleared. Cancelling the confirmation itself keeps the selection, so
///   it can still be adjusted — same as Mail or Photos.
struct ManageAccountsView: View {
    @EnvironmentObject private var store: AccountStore
    @Environment(\.dismiss) private var dismiss
    @State private var renameTarget: MuseAccount?
    @State private var proxyTarget: MuseAccount?
    @State private var deletionRequest: DeletionRequest?
    @State private var showDeleteConfirmation = false
    /// Owned here instead of read from the environment, so entering Select
    /// mode can always switch editing off first, whatever the navigation
    /// stack does with its own edit mode.
    @State private var editMode: EditMode = .inactive
    @State private var isSelecting = false
    @State private var selectedIDs: Set<UUID> = []

    /// One confirmation dialog for both delete shapes. Two stacked
    /// confirmationDialog modifiers have the same flaky history as stacked
    /// sheets, and the selected accounts are snapshotted when Delete is
    /// tapped, so the dialog always names exactly what it will delete.
    private enum DeletionRequest {
        case single(MuseAccount)
        case selected([MuseAccount])
    }

    var body: some View {
        NavigationStack {
            Group {
                if store.accounts.isEmpty {
                    emptyState
                } else {
                    accountList
                }
            }
            .navigationTitle(isSelecting ? "Select accounts" : "Manage accounts")
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .navigationBarLeading) {
                    if isSelecting {
                        Button(allSelected ? "Deselect All" : "Select All") {
                            toggleSelectAll()
                        }
                        .disabled(store.accounts.isEmpty)
                    } else if !store.accounts.isEmpty {
                        Button(isEditing ? "Done" : "Edit") {
                            withAnimation {
                                editMode = isEditing ? .inactive : .active
                            }
                        }
                        .font(.body.weight(isEditing ? .semibold : .regular))
                        .accessibilityHint(isEditing ? "Stops reordering" : "Shows drag handles to reorder accounts")
                    }
                }
                ToolbarItemGroup(placement: .navigationBarTrailing) {
                    if isSelecting {
                        Button("Cancel") { endSelecting() }
                    } else if !isEditing {
                        if !store.accounts.isEmpty {
                            Button("Select") { beginSelecting() }
                                .accessibilityHint("Select several accounts to delete at once")
                        }
                        Button("Done") { dismiss() }
                            .font(.body.weight(.semibold))
                    }
                }
            }
            .safeAreaInset(edge: .bottom) {
                if isSelecting && !store.accounts.isEmpty {
                    deleteBar
                }
            }
            .sheet(item: $renameTarget) { account in
                RenameAccountView(account: account)
            }
            .sheet(item: $proxyTarget) { account in
                ProxySettingsView(account: account)
            }
            .confirmationDialog(Text(deletionDialogTitle), isPresented: $showDeleteConfirmation, titleVisibility: .visible) {
                if let request = deletionRequest {
                    Button(deletionButtonTitle(for: request), role: .destructive) {
                        performDeletion(request)
                    }
                }
                Button("Cancel", role: .cancel) {
                    deletionRequest = nil
                }
            } message: {
                Text(deletionDialogMessage)
            }
            .onChange(of: store.accounts) { _, accounts in
                // An account that leaves the list by any path leaves the
                // selection too, and an emptied list has nothing to select
                // or reorder.
                selectedIDs.formIntersection(Set(accounts.map { $0.id }))
                if accounts.isEmpty {
                    isSelecting = false
                    editMode = .inactive
                }
            }
        }
    }

    // MARK: - List

    private var accountList: some View {
        List {
            Section {
                if isSelecting {
                    // No onMove here on purpose: in Select mode a row can
                    // only be checked or unchecked, never dragged.
                    ForEach(store.accounts) { account in
                        selectableRow(account)
                    }
                } else {
                    ForEach(store.accounts) { account in
                        accountRow(account)
                    }
                    .onMove(perform: store.moveAccounts)
                }
            } header: {
                Text("Accounts")
            } footer: {
                Text(footerText)
            }
        }
        .listStyle(.insetGrouped)
        .environment(\.editMode, $editMode)
    }

    private var footerText: String {
        if isSelecting {
            return "Tap accounts to select them, then Delete. Select All picks every account in this list."
        }
        return "Tap Edit, then drag the handles to change the order accounts appear in on the dashboard and in the switcher. Tap Select to delete several accounts at once."
    }

    private var emptyState: some View {
        VStack(spacing: 12) {
            Image(systemName: "person.crop.circle.badge.xmark")
                .font(.largeTitle)
                .foregroundStyle(.secondary)
                .accessibilityHidden(true)
            Text("No accounts")
                .font(.headline)
            Text("There are no accounts on this iPhone. Tap Done and add one from the dashboard.")
                .font(.subheadline)
                .foregroundStyle(.secondary)
                .multilineTextAlignment(.center)
        }
        .padding(24)
        .frame(maxWidth: .infinity, maxHeight: .infinity)
        .background(Color(uiColor: .systemGroupedBackground))
    }

    private func accountRow(_ account: MuseAccount) -> some View {
        HStack(spacing: 12) {
            AccountAvatar(account: account, size: 40)
            accountText(account)
            Spacer(minLength: 8)
            Menu {
                Button {
                    renameTarget = account
                } label: {
                    Label("Rename", systemImage: "pencil")
                }
                Button {
                    proxyTarget = account
                } label: {
                    Label("Dedicated proxy…", systemImage: "network")
                }
                Divider()
                Button(role: .destructive) {
                    requestDeletion(.single(account))
                } label: {
                    Label("Delete account", systemImage: "trash")
                }
            } label: {
                Image(systemName: "ellipsis.circle")
                    .font(.title3)
                    .foregroundStyle(.secondary)
            }
            .accessibilityLabel("Actions for \(account.name)")
        }
        .padding(.vertical, 2)
    }

    private func selectableRow(_ account: MuseAccount) -> some View {
        let isSelected = selectedIDs.contains(account.id)
        return Button {
            toggleSelection(of: account)
        } label: {
            HStack(spacing: 12) {
                Image(systemName: isSelected ? "checkmark.circle.fill" : "circle")
                    .font(.title2)
                    .foregroundStyle(isSelected ? Color.indigo : Color(uiColor: .tertiaryLabel))
                    .accessibilityHidden(true)
                AccountAvatar(account: account, size: 40)
                accountText(account)
                Spacer(minLength: 8)
            }
            .padding(.vertical, 2)
            .contentShape(Rectangle())
        }
        .buttonStyle(.plain)
        .listRowBackground(
            isSelected
                ? Color.indigo.opacity(0.10)
                : Color(uiColor: .secondarySystemGroupedBackground)
        )
        .accessibilityLabel("\(account.name), \(subtitle(for: account))")
        .accessibilityValue(isSelected ? "Selected" : "Not selected")
        .accessibilityAddTraits(isSelected ? .isSelected : [])
        .accessibilityHint(isSelected ? "Tap to deselect" : "Tap to select for deletion")
    }

    private func accountText(_ account: MuseAccount) -> some View {
        VStack(alignment: .leading, spacing: 2) {
            Text(account.name)
                .font(.body.weight(.semibold))
                .foregroundStyle(.primary)
                .lineLimit(1)
            Text(subtitle(for: account))
                .font(.caption)
                .foregroundStyle(.secondary)
                .lineLimit(1)
            if account.autoApprove {
                Text("Auto-approve \(account.autoApproveModeLabel)")
                    .font(.caption.weight(.semibold))
                    .foregroundStyle(.orange)
            }
            Text("\(account.cookieCount) cookies")
                .font(.caption)
                .foregroundStyle(.secondary)
            if let proxy = account.proxy {
                Label(proxy.badgeText, systemImage: "network")
                    .font(.caption.weight(.semibold))
                    .foregroundStyle(proxy.enabled ? Color.indigo : Color.secondary)
                    .lineLimit(1)
            }
        }
    }

    private func subtitle(for account: MuseAccount) -> String {
        account.email ?? (account.isLoggedIn ? "Logged in" : "Not logged in")
    }

    // MARK: - Select mode

    private var isEditing: Bool { editMode == .active }

    /// The checked accounts in list order — never raw selectedIDs, so a
    /// stale ID could not inflate the count or sneak into a confirmation
    /// even if the onChange pruning somehow missed it.
    private var selectedAccounts: [MuseAccount] {
        store.accounts.filter { selectedIDs.contains($0.id) }
    }

    private var allSelected: Bool {
        !store.accounts.isEmpty && selectedAccounts.count == store.accounts.count
    }

    private var deleteBar: some View {
        VStack(spacing: 0) {
            Divider()
            HStack(spacing: 12) {
                Text(selectedCountText)
                    .font(.subheadline.weight(.semibold))
                    .foregroundStyle(.secondary)
                    .monospacedDigit()
                Spacer(minLength: 8)
                Button(role: .destructive) {
                    let accounts = selectedAccounts
                    if !accounts.isEmpty {
                        requestDeletion(.selected(accounts))
                    }
                } label: {
                    Label("Delete (\(selectedAccounts.count))", systemImage: "trash")
                        .font(.body.weight(.semibold))
                }
                .buttonStyle(.borderedProminent)
                .tint(.red)
                .disabled(selectedAccounts.isEmpty)
                .accessibilityLabel(selectedAccounts.isEmpty
                    ? "Delete, nothing selected"
                    : "Delete \(selectedAccounts.count) selected accounts")
            }
            .padding(.horizontal, 16)
            .padding(.vertical, 12)
        }
        .background(.regularMaterial)
    }

    private var selectedCountText: String {
        let count = selectedAccounts.count
        if count == 0 { return "None selected" }
        return "\(count) of \(store.accounts.count) selected"
    }

    private func beginSelecting() {
        editMode = .inactive
        selectedIDs = []
        isSelecting = true
    }

    private func endSelecting() {
        selectedIDs = []
        isSelecting = false
    }

    private func toggleSelection(of account: MuseAccount) {
        if selectedIDs.contains(account.id) {
            selectedIDs.remove(account.id)
        } else {
            selectedIDs.insert(account.id)
        }
    }

    private func toggleSelectAll() {
        if allSelected {
            selectedIDs = []
        } else {
            selectedIDs = Set(store.accounts.map { $0.id })
        }
    }

    // MARK: - Deletion

    private func requestDeletion(_ request: DeletionRequest) {
        deletionRequest = request
        showDeleteConfirmation = true
    }

    private func performDeletion(_ request: DeletionRequest) {
        deletionRequest = nil
        switch request {
        case .single(let account):
            deleteMuseAccount(account, from: store)
        case .selected(let accounts):
            // One store pass for the whole set: selection back to the
            // dashboard if the open account is among them, accounts.json
            // written once, every web view discarded and data store
            // purged, quota forgotten. Then leave Select mode with an
            // empty selection, whether accounts remain or not.
            store.removeAccounts(ids: Set(accounts.map { $0.id }))
            endSelecting()
        }
    }

    private var deletionDialogTitle: String {
        guard let request = deletionRequest else { return "Delete account?" }
        switch request {
        case .single:
            return "Delete account?"
        case .selected(let accounts):
            return accounts.count == 1
                ? "Delete 1 account?"
                : "Delete \(accounts.count) accounts?"
        }
    }

    private func deletionButtonTitle(for request: DeletionRequest) -> String {
        switch request {
        case .single(let account):
            return "Delete \(account.name)"
        case .selected(let accounts):
            return accounts.count == 1
                ? "Delete 1 account"
                : "Delete \(accounts.count) accounts"
        }
    }

    private var deletionDialogMessage: String {
        guard let request = deletionRequest else { return "" }
        switch request {
        case .single:
            return "The account, its saved session cookies and its quota are removed from this iPhone. This cannot be undone."
        case .selected(let accounts):
            return selectedDeletionMessage(names: accounts.map { $0.name })
        }
    }
}

/// "A", "A and B", "A, B, and C" up to five names; past that the first
/// five plus "and N more", so a confirmation for a long list stays
/// readable instead of becoming a wall of names.
private func accountNamesSummary(_ names: [String]) -> String {
    if names.isEmpty { return "" }
    if names.count > 5 {
        let shown = Array(names.prefix(5))
        return shown.joined(separator: ", ") + " and \(names.count - 5) more"
    }
    if names.count == 1 { return names[0] }
    if names.count == 2 { return names[0] + " and " + names[1] }
    let head = Array(names.dropLast())
    return head.joined(separator: ", ") + ", and " + (names.last ?? "")
}

/// Confirmation body for a Select-mode delete: who is going away, by name,
/// and that there is no undo. Names arrive in list order.
private func selectedDeletionMessage(names: [String]) -> String {
    let summary = accountNamesSummary(names)
    if names.count == 1 {
        return "\(summary) and its saved session cookies and quota are removed from this iPhone. This cannot be undone."
    }
    return "\(summary) — these \(names.count) accounts, their saved session cookies and quota are removed from this iPhone. This cannot be undone."
}

// MARK: - Rename

/// Small focused rename sheet, used from both the dashboard card menu and
/// the manage page. (The store always supported renaming; the old UI never
/// exposed it.)
struct RenameAccountView: View {
    let account: MuseAccount

    @EnvironmentObject private var store: AccountStore
    @Environment(\.dismiss) private var dismiss
    @State private var name: String
    @FocusState private var nameIsFocused: Bool

    init(account: MuseAccount) {
        self.account = account
        _name = State(initialValue: account.name)
    }

    var body: some View {
        NavigationStack {
            Form {
                Section {
                    HStack(spacing: 12) {
                        AccountAvatar(account: account, size: 40)
                        TextField("Account name", text: $name)
                            .focused($nameIsFocused)
                            .submitLabel(.done)
                            .onSubmit { save() }
                    }
                } footer: {
                    Text("Only the name shown in this app changes. The Muse account itself is untouched.")
                }
            }
            .navigationTitle("Rename account")
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .cancellationAction) {
                    Button("Cancel") { dismiss() }
                }
                ToolbarItem(placement: .confirmationAction) {
                    Button("Save") { save() }
                        .disabled(name.trimmingCharacters(in: .whitespaces).isEmpty)
                }
            }
            .onAppear { nameIsFocused = true }
        }
        .presentationDetents([.medium])
        .presentationDragIndicator(.visible)
    }

    private func save() {
        let trimmed = name.trimmingCharacters(in: .whitespaces)
        guard !trimmed.isEmpty else { return }
        store.renameAccount(id: account.id, newName: trimmed)
        dismiss()
    }
}

// MARK: - Dedicated proxy

/// Per-account proxy settings, desktop parity: one dedicated proxy
/// per account with a test-connection button and a badge on the
/// account card. Fields are host / port / type / optional username +
/// password, plus a paste box for the protocol://user:pass@host:port
/// string providers hand out (it only fills the fields — nothing is
/// saved until Save, so what will be stored is always visible first).
///
/// The password is never shown back: a saved one reads as "saved —
/// leave blank to keep", and saving stores it in the Keychain only.
struct ProxySettingsView: View {
    let account: MuseAccount

    @EnvironmentObject private var store: AccountStore
    @Environment(\.dismiss) private var dismiss

    @State private var enabled: Bool
    @State private var type: ProxyType
    @State private var host: String
    @State private var portText: String
    @State private var username: String
    @State private var password: String = ""
    @State private var pasteText: String = ""
    @State private var errorMessage: String?
    @State private var testMessage: String?
    @State private var isTesting = false
    @State private var showTutorial = false
    @State private var showRemoveConfirmation = false

    init(account: MuseAccount) {
        self.account = account
        let proxy = account.proxy
        _enabled = State(initialValue: proxy?.enabled ?? false)
        _type = State(initialValue: proxy?.type ?? .http)
        _host = State(initialValue: proxy?.host ?? "")
        _portText = State(initialValue: proxy.map { String($0.port) } ?? "")
        _username = State(initialValue: proxy?.username ?? "")
    }

    private var hasSavedPassword: Bool { store.hasProxyPassword(id: account.id) }

    var body: some View {
        NavigationStack {
            Form {
                Section {
                    Toggle("Use a dedicated proxy for this account", isOn: $enabled)
                } footer: {
                    Text("Only this account's traffic uses it — sign-in, chats, quota and group chats included. Other accounts keep their own connection. If the proxy is down, this account will not load instead of silently using your real IP.")
                }

                Section {
                    Picker("Type", selection: $type) {
                        ForEach(ProxyType.allCases, id: \.self) { proxyType in
                            Text(proxyType.label).tag(proxyType)
                        }
                    }
                    .pickerStyle(.segmented)
                    TextField("Host (gate.example.com)", text: $host)
                        .textInputAutocapitalization(.never)
                        .autocorrectionDisabled()
                        .keyboardType(.URL)
                    TextField("Port (8080)", text: $portText)
                        .keyboardType(.numberPad)
                    TextField("Username (optional)", text: $username)
                        .textInputAutocapitalization(.never)
                        .autocorrectionDisabled()
                    SecureField(
                        hasSavedPassword ? "Password (saved — leave blank to keep)" : "Password (optional)",
                        text: $password)
                        .textContentType(.password)
                } header: {
                    Text("Proxy")
                } footer: {
                    Text("Leave username and password empty if your provider whitelists your IP instead. The password is stored in this iPhone's Keychain only — never in the cookie backup.")
                }

                Section {
                    TextField("protocol://user:pass@host:port", text: $pasteText)
                        .textInputAutocapitalization(.never)
                        .autocorrectionDisabled()
                        .keyboardType(.URL)
                    Button("Fill the fields from this") { fillFromPaste() }
                        .disabled(pasteText.trimmingCharacters(in: .whitespaces).isEmpty)
                    Button {
                        showTutorial = true
                    } label: {
                        Label("How do I get a proxy?", systemImage: "questionmark.circle.fill")
                    }
                } header: {
                    Text("Paste what your provider gave you")
                } footer: {
                    Text("Also accepts host:port:user:pass. Filling only puts the values in the fields above — check them, test, then Save.")
                }

                Section {
                    Button {
                        testConnection()
                    } label: {
                        if isTesting {
                            HStack(spacing: 8) {
                                ProgressView().controlSize(.small)
                                Text("Testing…")
                            }
                        } else {
                            Label("Test connection", systemImage: "bolt.horizontal.circle")
                        }
                    }
                    .disabled(isTesting)
                    if let testMessage {
                        Text(testMessage)
                            .font(.subheadline)
                            .foregroundStyle(.secondary)
                    }
                    if let errorMessage {
                        Label(errorMessage, systemImage: "exclamationmark.triangle.fill")
                            .font(.subheadline)
                            .foregroundStyle(.red)
                    }
                } footer: {
                    Text("Saving reloads this account's page next time you open it, so the new route applies to everything. The login itself is kept.")
                }

                if account.proxy != nil {
                    Section {
                        Button("Remove proxy from this account", role: .destructive) {
                            showRemoveConfirmation = true
                        }
                    }
                }
            }
            .navigationTitle("Proxy — \(account.name)")
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .cancellationAction) {
                    Button("Cancel") { dismiss() }
                }
                ToolbarItem(placement: .confirmationAction) {
                    Button("Save") { save() }
                        .font(.body.weight(.semibold))
                }
            }
            .sheet(isPresented: $showTutorial) {
                ProxyTutorialView()
            }
            .confirmationDialog(
                "Remove this account's proxy?",
                isPresented: $showRemoveConfirmation,
                titleVisibility: .visible
            ) {
                Button("Remove proxy", role: .destructive) { removeProxy() }
                Button("Cancel", role: .cancel) {}
            } message: {
                Text("The saved password is deleted too, and the account goes back to your normal connection.")
            }
        }
    }

    // MARK: - Actions

    /// Builds validated settings from the fields, or sets the inline
    /// error and returns nil. `forTest` ignores the on/off switch —
    /// testing a proxy you have not switched on yet is the point.
    private func validatedSettings(forTest: Bool) -> AccountProxySettings? {
        errorMessage = nil
        let trimmedHost = host.trimmingCharacters(in: .whitespaces)
        let trimmedUsername = username.trimmingCharacters(in: .whitespaces)
        // Everything empty and switched off = "no proxy", a valid save.
        if !enabled && !forTest && trimmedHost.isEmpty && portText.isEmpty
            && trimmedUsername.isEmpty && password.isEmpty {
            return nil
        }
        if trimmedHost.isEmpty {
            errorMessage = "Enter the proxy host — the address your provider gave you, like gate.example.com or 203.0.113.10."
            return nil
        }
        guard let port = Int(portText.trimmingCharacters(in: .whitespaces)) else {
            errorMessage = "The port must be a number between 1 and 65535, like 8080 or 1080."
            return nil
        }
        if let problem = AccountProxySettings.validate(
            host: trimmedHost, port: port,
            username: trimmedUsername.isEmpty ? nil : trimmedUsername) {
            errorMessage = problem
            return nil
        }
        if trimmedUsername.isEmpty && !password.isEmpty {
            errorMessage = "You typed a password but no username. Fill in both, or clear both if your provider whitelists your IP."
            return nil
        }
        if !trimmedUsername.isEmpty && password.isEmpty && !hasSavedPassword {
            errorMessage = "You typed a username but no password. Fill in both, or clear both if your provider whitelists your IP."
            return nil
        }
        return AccountProxySettings(
            enabled: forTest ? true : enabled,
            type: type,
            host: trimmedHost,
            port: port,
            username: trimmedUsername.isEmpty ? nil : trimmedUsername)
    }

    private func passwordChange(for settings: AccountProxySettings?) -> ProxyPasswordChange {
        guard let settings, settings.username != nil else { return .remove }
        if !password.isEmpty { return .set(password) }
        return .keep
    }

    private func effectivePassword(for settings: AccountProxySettings) -> String? {
        if !password.isEmpty { return password }
        if settings.username != nil { return ProxyKeychain.load(accountID: account.id) }
        return nil
    }

    private func save() {
        let settings = validatedSettings(forTest: false)
        if errorMessage != nil { return }
        let saved = store.updateProxy(
            id: account.id, settings: settings,
            passwordChange: passwordChange(for: settings))
        if saved {
            dismiss()
        } else {
            errorMessage = "The password could not be saved to the Keychain, so nothing was changed. Unlock the iPhone and try again."
        }
    }

    private func removeProxy() {
        if store.updateProxy(id: account.id, settings: nil, passwordChange: .remove) {
            dismiss()
        } else {
            errorMessage = "The proxy could not be removed. Try again."
        }
    }

    private func fillFromPaste() {
        errorMessage = nil
        guard let parsed = AccountProxySettings.parse(pasteText) else {
            errorMessage = "That does not look like a proxy address. Use protocol://user:pass@host:port (protocol is http or socks5) or host:port:user:pass — the tutorial shows examples."
            return
        }
        enabled = true
        type = parsed.settings.type
        host = parsed.settings.host
        portText = String(parsed.settings.port)
        username = parsed.settings.username ?? ""
        password = parsed.password ?? ""
        pasteText = ""
        testMessage = "Filled in. Test the connection, then Save."
    }

    private func testConnection() {
        guard let settings = validatedSettings(forTest: true) else { return }
        let password = effectivePassword(for: settings)
        isTesting = true
        testMessage = nil
        Task { @MainActor in
            let message = await WebViewManager.testProxy(settings: settings, password: password)
            testMessage = message
            isTesting = false
        }
    }
}

// MARK: - Update check

/// Checks GitHub for a newer Muse Switcher release, at most once a day.
///
/// Deliberately lives in this file instead of its own UpdateCheck.swift:
/// the Xcode project lists every Swift file explicitly, so a new file
/// would mean shipping a regenerated project.pbxproj, which resets the
/// signing Team selected in Xcode (and the marketing version). Keeping
/// the checker here means the update arrives as a plain file overlay.
///
/// Privacy: one unauthenticated GET to the public GitHub releases API
/// on an ephemeral URLSession with no cookie or credential storage. It
/// never touches any account's WKWebsiteDataStore, cookies or proxy, so
/// no account session can leak into the request and the check cannot
/// be routed through (or fail because of) an account proxy. The
/// automatic check fails silently — offline, rate-limited or a
/// malformed response just means no banner — while a manual check
/// from the dashboard's Updates section skips the daily throttle and
/// always reports its result (newer release, already latest, or
/// failure) instead of staying quiet.
///
/// The last release found is cached, so the banner survives relaunches
/// between the daily checks. Later dismisses that one version for the
/// automatic banner; the next newer version shows again, and a manual
/// check that finds the dismissed version shows it again too, since
/// the user explicitly asked.
@MainActor
final class UpdateChecker: ObservableObject {
    static let shared = UpdateChecker()

    struct AvailableUpdate: Equatable {
        /// Normalized version without the leading "v", e.g. "1.7.7".
        let version: String
        let releaseURL: URL
    }

    /// Non-nil only when a newer release is known and should be
    /// shown: not dismissed, or re-found by an explicit manual check.
    @Published private(set) var availableUpdate: AvailableUpdate?

    /// True while any check (automatic or manual) is in flight; the
    /// dashboard disables its Check for updates row meanwhile.
    @Published private(set) var isChecking = false

    /// Result of the last manual check, shown under the Updates row.
    /// Nil until the user taps Check for updates (and while that
    /// check is running); the automatic check never sets it.
    @Published private(set) var manualCheckMessage: String?
    @Published private(set) var manualCheckFailed = false
    private let defaults = UserDefaults.standard

    private enum Keys {
        static let lastCheckAt = "updateCheck.lastCheckAt"
        static let cachedVersion = "updateCheck.cachedVersion"
        static let cachedReleaseURL = "updateCheck.cachedReleaseURL"
        static let dismissedVersion = "updateCheck.dismissedVersion"
    }

    private init() {
        // Re-show the release found by a previous check right away;
        // it is re-validated against this build's version and the
        // dismissed version, so updating the app or tapping Later
        // makes a stale cache disappear on its own.
        if let version = defaults.string(forKey: Keys.cachedVersion),
           let urlString = defaults.string(forKey: Keys.cachedReleaseURL),
           let url = URL(string: urlString), Self.isReleasePageURL(url) {
            availableUpdate = Self.visibleUpdate(version: version, releaseURL: url, defaults: defaults)
        }
    }

    /// This build's version, e.g. "1.7.6".
    var currentVersion: String? {
        Bundle.main.object(forInfoDictionaryKey: "CFBundleShortVersionString") as? String
    }

    /// Starts a check if the last attempt was at least a day ago.
    /// Safe to call on every dashboard appearance.
    func checkIfDue() {
        guard !isChecking else { return }
        if let lastCheck = defaults.object(forKey: Keys.lastCheckAt) as? Date {
            let elapsed = Date().timeIntervalSince(lastCheck)
            // A last-check time in the future (clock moved backwards)
            // counts as due instead of blocking checks until it passes.
            if elapsed >= 0 && elapsed < 24 * 60 * 60 { return }
        }
        isChecking = true
        // Unstructured task on purpose: navigating into an account
        // must not cancel the one daily check halfway through.
        Task { await performCheck(manual: false) }
    }

    /// Manual check from the dashboard: runs right away, ignoring the
    /// once-a-day throttle, and always leaves a visible result in
    /// manualCheckMessage. A newer release raises the usual banner —
    /// even one previously dismissed with Later, because the user
    /// explicitly asked — and a successful check refreshes the cache
    /// and the daily throttle just like the automatic one. Taps while
    /// a check is already running are ignored.
    func checkManually() {
        guard !isChecking else { return }
        isChecking = true
        manualCheckMessage = nil
        manualCheckFailed = false
        Task { await performCheck(manual: true) }
    }

    /// Later: hide this version permanently. A newer release still shows.
    func dismissAvailableUpdate() {
        guard let update = availableUpdate else { return }
        defaults.set(update.version, forKey: Keys.dismissedVersion)
        availableUpdate = nil
    }

    private func performCheck(manual: Bool) async {
        defer { isChecking = false }
        if !manual {
            // Stamp the automatic attempt before requesting, so even a
            // failed check counts against the once-a-day budget and a
            // broken network can never turn dashboard appearances into
            // request spam. A manual check stamps only on success
            // (below), so a failed tap does not push the next
            // automatic check a day out.
            defaults.set(Date(), forKey: Keys.lastCheckAt)
        }

        guard let apiURL = URL(string: "https://api.github.com/repos/fallahibagaskara/muse-switcher/releases/latest") else {
            reportManualFailure(manual: manual)
            return
        }
        var request = URLRequest(url: apiURL)
        request.timeoutInterval = 15
        request.setValue("application/vnd.github+json", forHTTPHeaderField: "Accept")
        request.setValue("Muse-Switcher-iOS", forHTTPHeaderField: "User-Agent")

        let configuration = URLSessionConfiguration.ephemeral
        configuration.httpCookieStorage = nil
        configuration.httpShouldSetCookies = false
        configuration.urlCredentialStorage = nil
        configuration.requestCachePolicy = .reloadIgnoringLocalCacheData
        configuration.timeoutIntervalForRequest = 15
        configuration.timeoutIntervalForResource = 20
        let session = URLSession(configuration: configuration)
        defer { session.invalidateAndCancel() }

        struct Release: Decodable {
            let tag_name: String
            let html_url: String
            let draft: Bool?
            let prerelease: Bool?
        }

        do {
            let (data, response) = try await session.data(for: request)
            guard (response as? HTTPURLResponse)?.statusCode == 200 else {
                reportManualFailure(manual: manual)
                return
            }
            let release = try JSONDecoder().decode(Release.self, from: data)
            // /releases/latest already skips drafts and prereleases;
            // guard anyway so a prerelease can never prompt an update.
            guard release.draft != true, release.prerelease != true,
                  let parsed = Self.parseVersion(release.tag_name),
                  let releaseURL = URL(string: release.html_url),
                  Self.isReleasePageURL(releaseURL),
                  let current = currentVersion,
                  Self.parseVersion(current) != nil else {
                reportManualFailure(manual: manual)
                return
            }
            let version = parsed.map { String($0) }.joined(separator: ".")
            // Success refreshes the cache and the daily throttle,
            // whichever kind of check this was.
            defaults.set(Date(), forKey: Keys.lastCheckAt)
            defaults.set(version, forKey: Keys.cachedVersion)
            defaults.set(releaseURL.absoluteString, forKey: Keys.cachedReleaseURL)
            // A manual check ignores the Later dismissal: the user
            // asked just now, so the banner shows even for a version
            // dismissed before. The dismissal itself is kept, so the
            // automatic banner stays hidden on later launches until
            // the next manual check or a newer release.
            availableUpdate = Self.visibleUpdate(version: version, releaseURL: releaseURL, defaults: defaults, ignoringDismissal: manual)
            if manual {
                manualCheckFailed = false
                if let update = availableUpdate {
                    manualCheckMessage = "Update v\(update.version) available — see the banner at the top."
                } else {
                    manualCheckMessage = "You're on the latest version (\(current))."
                }
            }
        } catch {
            // Automatic: silent by design, no banner change, and a
            // previously cached banner (if any) stays as it was.
            // Manual: say so visibly instead of leaving the tap
            // looking like it did nothing.
            reportManualFailure(manual: manual)
            return
        }
    }

    /// Visible failure for a manual check; a no-op for the automatic
    /// one. Never touches the cached banner or the throttle.
    private func reportManualFailure(manual: Bool) {
        guard manual else { return }
        manualCheckFailed = true
        manualCheckMessage = "Couldn't check for updates. Check your connection and try again."
    }

    /// The update to show, or nil when it is not newer than this build
    /// or (unless ignoringDismissal, for a manual check) its version
    /// was dismissed with Later.
    private static func visibleUpdate(version: String, releaseURL: URL, defaults: UserDefaults, ignoringDismissal: Bool = false) -> AvailableUpdate? {
        guard let current = Bundle.main.object(forInfoDictionaryKey: "CFBundleShortVersionString") as? String,
              isNewer(version, than: current),
              ignoringDismissal || defaults.string(forKey: Keys.dismissedVersion) != version else { return nil }
        return AvailableUpdate(version: version, releaseURL: releaseURL)
    }

    /// Only ever open a github.com release page in Safari, whatever
    /// the API (or a tampered cache) claims.
    private static func isReleasePageURL(_ url: URL) -> Bool {
        url.scheme == "https" && url.host == "github.com"
    }

    /// Strict "vX.Y.Z" parsing: optional leading v, then dot-separated
    /// plain numbers only. Anything else ("v1.7.6-beta", "release-9",
    /// "") returns nil and is ignored rather than guessed at.
    static func parseVersion(_ raw: String) -> [Int]? {
        var text = raw.trimmingCharacters(in: .whitespacesAndNewlines)
        if text.hasPrefix("v") || text.hasPrefix("V") {
            text = String(text.dropFirst())
        }
        guard !text.isEmpty else { return nil }
        var parts: [Int] = []
        for component in text.split(separator: ".", omittingEmptySubsequences: false) {
            guard !component.isEmpty,
                  component.allSatisfy({ $0.isASCII && $0.isNumber }),
                  let value = Int(component) else { return nil }
            parts.append(value)
        }
        return parts.isEmpty ? nil : parts
    }

    /// Numeric component-wise comparison, so 1.7.10 > 1.7.9 and
    /// 1.7 == 1.7.0. Unparseable input is never "newer".
    static func isNewer(_ candidate: String, than current: String) -> Bool {
        guard let candidateParts = parseVersion(candidate),
              let currentParts = parseVersion(current) else { return false }
        for index in 0..<max(candidateParts.count, currentParts.count) {
            let candidateValue = index < candidateParts.count ? candidateParts[index] : 0
            let currentValue = index < currentParts.count ? currentParts[index] : 0
            if candidateValue != currentValue {
                return candidateValue > currentValue
            }
        }
        return false
    }
}
