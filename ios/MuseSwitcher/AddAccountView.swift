import SwiftUI
import UniformTypeIdentifiers

/// Adds an account two ways: log in inside the app, or paste/import cookies.
/// Same behavior as before the redesign — same validation, same cookie
/// parsing, same backup-file handling — just in the app's design language:
/// a gradient header, explained choices, and one clear primary button.
struct AddAccountView: View {
    @EnvironmentObject private var store: AccountStore
    @Environment(\.dismiss) private var dismiss

    @State private var mode = 0 // 0 = login in app, 1 = import cookies
    @State private var name = ""
    @State private var email = ""
    @State private var importText = ""
    @State private var showImporter = false
    @State private var activeTutorial: AddAccountTutorial?
    @State private var proxyURL = ""
    @State private var errorMessage: String?
    @State private var showError = false

    var body: some View {
        NavigationStack {
            Form {
                Section {
                    header
                }
                .listRowBackground(Color.clear)
                .listRowInsets(EdgeInsets(top: 8, leading: 0, bottom: 8, trailing: 0))

                Section {
                    Picker("Method", selection: $mode) {
                        Text("Login in app").tag(0)
                        Text("Import cookies").tag(1)
                    }
                    .pickerStyle(.segmented)
                    .accessibilityLabel("How to add this account")
                }
                .listRowBackground(Color.clear)
                .listRowInsets(EdgeInsets(top: 0, leading: 0, bottom: 0, trailing: 0))

                Section {
                    TextField("Name", text: $name)
                        .textContentType(.nickname)
                    TextField("Email (optional)", text: $email)
                        .keyboardType(.emailAddress)
                        .textContentType(.emailAddress)
                        .textInputAutocapitalization(.never)
                        .autocorrectionDisabled()
                } header: {
                    Text("Account")
                } footer: {
                    Text("The name is only a label in this app, so make it easy to tell apart — for example the account's purpose.")
                }

                proxySection

                if mode == 0 {
                    loginSections
                } else {
                    importSections
                }
            }
            .navigationTitle("Add account")
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .cancellationAction) {
                    Button("Cancel") { dismiss() }
                }
            }
            .fileImporter(isPresented: $showImporter, allowedContentTypes: [.json], allowsMultipleSelection: false) { result in
                importFile(result: result)
            }
            .sheet(item: $activeTutorial) { tutorial in
                switch tutorial {
                case .cookies:
                    CookieTutorialView()
                case .proxy:
                    ProxyTutorialView()
                }
            }
            .alert("Could not add account", isPresented: $showError) {
                Button("OK", role: .cancel) {}
            } message: {
                Text(errorMessage ?? "")
            }
        }
    }

    // MARK: - Pieces

    private var header: some View {
        HStack(spacing: 14) {
            Image(systemName: "person.crop.circle.badge.plus")
                .font(.system(size: 26, weight: .semibold))
                .foregroundStyle(.white)
                .frame(width: 60, height: 60)
                .background(RoundedRectangle(cornerRadius: 17, style: .continuous).fill(AppTheme.heroGradient))
                .accessibilityHidden(true)
            VStack(alignment: .leading, spacing: 3) {
                Text("Add a Muse account")
                    .font(.title3.weight(.bold))
                Text("Its own isolated session, switchable any time without logging in again.")
                    .font(.subheadline)
                    .foregroundStyle(.secondary)
            }
            Spacer(minLength: 0)
        }
        .padding(.vertical, 4)
    }

    @ViewBuilder
    private var loginSections: some View {
        Section {
            Label {
                Text("After creating the account, muse.ai opens in its own isolated view. Sign in once — your session is saved automatically.")
                    .font(.callout)
                    .foregroundStyle(.secondary)
            } icon: {
                Image(systemName: "lock.shield")
                    .foregroundStyle(Color.indigo)
            }
        }
        Section {
            Button {
                createLoginAccount()
            } label: {
                Label("Create account", systemImage: "arrow.right.circle.fill")
                    .font(.headline)
                    .frame(maxWidth: .infinity)
            }
            .buttonStyle(.borderedProminent)
            .controlSize(.large)
            .disabled(name.trimmingCharacters(in: .whitespaces).isEmpty)
            .listRowBackground(Color.clear)
            .listRowInsets(EdgeInsets(top: 0, leading: 0, bottom: 0, trailing: 0))
        }
    }

    @ViewBuilder
    private var importSections: some View {
        Section {
            Button {
                activeTutorial = .cookies
            } label: {
                HStack(spacing: 12) {
                    Image(systemName: "questionmark.circle.fill")
                        .font(.title2)
                        .foregroundStyle(Color.indigo)
                        .accessibilityHidden(true)
                    VStack(alignment: .leading, spacing: 2) {
                        Text("How do I get my cookies?")
                            .font(.headline)
                            .foregroundStyle(.primary)
                        Text("Step by step, in plain words — from Muse Switcher on your Mac or from your browser. Ada ringkasan Bahasa Indonesia juga.")
                            .font(.subheadline)
                            .foregroundStyle(.secondary)
                            .multilineTextAlignment(.leading)
                    }
                    Spacer(minLength: 0)
                    Image(systemName: "chevron.right")
                        .font(.caption.weight(.semibold))
                        .foregroundStyle(.tertiary)
                        .accessibilityHidden(true)
                }
                .padding(.vertical, 4)
                .contentShape(Rectangle())
            }
            .buttonStyle(.plain)
            .accessibilityHint("Opens a step-by-step cookie tutorial")
        }
        Section {
            TextEditor(text: $importText)
                .frame(minHeight: 140)
                .font(.system(.body, design: .monospaced))
                .textInputAutocapitalization(.never)
                .autocorrectionDisabled()
                .accessibilityLabel("Pasted cookies")
        } header: {
            Text("Paste cookies")
        } footer: {
            Text("Accepts a JSON array, Netscape cookies.txt, or a raw name=value; header. Get them from the Cookie Editor browser extension on your Mac.")
        }
        Section {
            Button {
                importPastedCookies()
            } label: {
                Label("Import cookies", systemImage: "square.and.arrow.down")
                    .font(.headline)
                    .frame(maxWidth: .infinity)
            }
            .buttonStyle(.borderedProminent)
            .controlSize(.large)
            .disabled(importText.trimmingCharacters(in: .whitespaces).isEmpty)
            .listRowBackground(Color.clear)
            .listRowInsets(EdgeInsets(top: 0, leading: 0, bottom: 0, trailing: 0))
            Button {
                showImporter = true
            } label: {
                Label("Choose a file…", systemImage: "folder")
                    .font(.subheadline.weight(.semibold))
                    .frame(maxWidth: .infinity)
            }
            .listRowBackground(Color.clear)
            .listRowInsets(EdgeInsets(top: 0, leading: 0, bottom: 0, trailing: 0))
        } footer: {
            Text("A full Muse Switcher backup file works here too — every account in it is added, duplicates skipped.")
        }
    }

    /// Optional dedicated proxy, desktop create-account parity: set
    /// it here and even the first sign-in leaves via the proxy,
    /// instead of signing in from the phone's IP and switching after.
    @ViewBuilder
    private var proxySection: some View {
        Section {
            TextField("protocol://user:pass@host:port", text: $proxyURL)
                .textInputAutocapitalization(.never)
                .autocorrectionDisabled()
                .keyboardType(.URL)
                .accessibilityLabel("Dedicated proxy address, optional")
            Button {
                activeTutorial = .proxy
            } label: {
                Label("How do I get a proxy?", systemImage: "questionmark.circle.fill")
            }
        } header: {
            Text("Dedicated proxy (optional)")
        } footer: {
            Text("Leave empty for your normal connection. Accepts http:// or socks5:// with user:pass@host:port, or host:port:user:pass. It applies to the account created here; a multi-account backup file keeps each account proxy-free, set them afterwards from the account card. Never use a free proxy for a logged-in account.")
        }
    }

    /// Parses the optional proxy field. Returns nil settings for an
    /// empty field, and shows the error + returns the sentinel
    /// `.invalid` when text was typed but does not parse, so no
    /// account is created half-configured.
    private enum ProxyFieldResult {
        case none
        case invalid
        case parsed(AccountProxySettings, String?)
    }

    private func parsedProxyField() -> ProxyFieldResult {
        let text = proxyURL.trimmingCharacters(in: .whitespacesAndNewlines)
        if text.isEmpty { return .none }
        guard let parsed = AccountProxySettings.parse(text) else {
            errorMessage = "That proxy address does not look right. Use protocol://user:pass@host:port (protocol is http or socks5) or host:port:user:pass — or clear the field to use your normal connection."
            showError = true
            return .invalid
        }
        return .parsed(parsed.settings, parsed.password)
    }

    // MARK: - Actions

    private func accountName() -> String {
        let trimmed = name.trimmingCharacters(in: .whitespaces)
        return trimmed.isEmpty ? "Account \(store.accounts.count + 1)" : trimmed
    }

    private func createLoginAccount() {
        var proxy: AccountProxySettings? = nil
        var proxyPassword: String? = nil
        switch parsedProxyField() {
        case .invalid:
            return
        case .none:
            break
        case .parsed(let settings, let password):
            proxy = settings
            proxyPassword = password
        }
        let account = store.addAccount(
            name: accountName(), email: email.isEmpty ? nil : email,
            proxy: proxy, proxyPassword: proxyPassword)
        store.selectAccount(id: account.id)
        dismiss()
    }

    private func importPastedCookies() {
        let cookies = CookieSync.parseCookieInput(importText)
        guard !cookies.isEmpty else {
            errorMessage = "No cookies found. Paste a JSON array, Netscape cookies.txt, or a raw Cookie header."
            showError = true
            return
        }
        var proxy: AccountProxySettings? = nil
        var proxyPassword: String? = nil
        switch parsedProxyField() {
        case .invalid:
            return
        case .none:
            break
        case .parsed(let settings, let password):
            proxy = settings
            proxyPassword = password
        }
        let account = store.addAccount(
            name: accountName(), email: email.isEmpty ? nil : email, cookies: cookies,
            proxy: proxy, proxyPassword: proxyPassword)
        store.selectAccount(id: account.id)
        dismiss()
    }

    private func importFile(result: Result<[URL], Error>) {
        switch result {
        case .success(let urls):
            guard let url = urls.first else { return }
            guard url.startAccessingSecurityScopedResource() else {
                errorMessage = "Could not access the selected file."
                showError = true
                return
            }
            defer { url.stopAccessingSecurityScopedResource() }
            guard let data = try? Data(contentsOf: url) else {
                errorMessage = "Could not read the selected file."
                showError = true
                return
            }
            // A full backup first, otherwise treat the file as cookie text.
            let backup = CookieSync.importData(data, existing: store.accounts)
            if !backup.added.isEmpty || backup.skipped > 0 {
                for account in backup.added {
                    let added = store.addAccount(name: account.name, email: account.email, cookies: account.cookies)
                    store.selectAccount(id: added.id)
                }
                dismiss()
                return
            }
            if let text = String(data: data, encoding: .utf8) {
                let cookies = CookieSync.parseCookieInput(text)
                if !cookies.isEmpty {
                    var proxy: AccountProxySettings? = nil
                    var proxyPassword: String? = nil
                    switch parsedProxyField() {
                    case .invalid:
                        return
                    case .none:
                        break
                    case .parsed(let settings, let password):
                        proxy = settings
                        proxyPassword = password
                    }
                    let account = store.addAccount(
                        name: accountName(), email: email.isEmpty ? nil : email, cookies: cookies,
                        proxy: proxy, proxyPassword: proxyPassword)
                    store.selectAccount(id: account.id)
                    dismiss()
                    return
                }
            }
            errorMessage = "No cookies found in this file."
            showError = true
        case .failure:
            errorMessage = "Could not read the selected file."
            showError = true
        }
    }
}

/// One tutorial sheet at a time from the add-account form.
private enum AddAccountTutorial: Identifiable {
    case cookies
    case proxy

    var id: String {
        switch self {
        case .cookies: return "cookies"
        case .proxy: return "proxy"
        }
    }
}
