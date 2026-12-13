import SwiftUI
import UIKit

/// Plain-language help for "Import cookies", opened from the add-account
/// sheet. Written for someone who has never heard the word "cookie" outside
/// a bakery: short sentences, numbered steps, and the exact button names
/// from the desktop app (checked against its renderer: the account card's
/// "Copy Cookie (Netscape)" icon, and "Export all cookies" inside the
/// "Plain cookies backup (JSON)" card on the sync page).
///
/// The accepted formats mirror CookieSync.parseCookieInput exactly — a JSON
/// array, Netscape cookies.txt, or a raw name=value header in the paste box,
/// and .json only in the file picker (a plain Muse Switcher backup or a
/// cookie JSON array). If that parser ever changes, change this text too.
struct CookieTutorialView: View {
    @Environment(\.dismiss) private var dismiss

    var body: some View {
        NavigationStack {
            ScrollView {
                VStack(alignment: .leading, spacing: 16) {
                    header
                    securityWarning
                    desktopOneAccount
                    desktopAllAccounts
                    browserMethod
                    acceptedFormats
                    troubleshooting
                    indonesianSummary
                }
                .padding(16)
            }
            .background(Color(uiColor: .systemGroupedBackground))
            .navigationTitle("How to get cookies")
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .confirmationAction) {
                    Button("Done") { dismiss() }
                }
            }
        }
    }

    // MARK: - Top

    private var header: some View {
        HStack(spacing: 14) {
            Image(systemName: "questionmark.circle.fill")
                .font(.system(size: 26, weight: .semibold))
                .foregroundStyle(.white)
                .frame(width: 60, height: 60)
                .background(RoundedRectangle(cornerRadius: 17, style: .continuous).fill(AppTheme.heroGradient))
                .accessibilityHidden(true)
            VStack(alignment: .leading, spacing: 3) {
                Text("What are cookies?")
                    .font(.title3.weight(.bold))
                Text("A small piece of text that proves you are already logged in. Copy it from your computer, paste it here, and this app opens the account — no password typing. Pick the one way below that fits you.")
                    .font(.subheadline)
                    .foregroundStyle(.secondary)
            }
            Spacer(minLength: 0)
        }
        .padding(.vertical, 4)
    }

    private var securityWarning: some View {
        HStack(alignment: .top, spacing: 12) {
            Image(systemName: "exclamationmark.shield.fill")
                .font(.title3)
                .foregroundStyle(Color.red)
                .accessibilityHidden(true)
            VStack(alignment: .leading, spacing: 3) {
                Text("Cookies are your login")
                    .font(.subheadline.weight(.bold))
                Text("Anyone who has them can open your account without your password. Never send them to anyone, and never paste them into a website, a chat, or an AI — only move them between your own devices.")
                    .font(.subheadline)
                    .foregroundStyle(.secondary)
            }
            Spacer(minLength: 0)
        }
        .padding(16)
        .background(
            RoundedRectangle(cornerRadius: AppTheme.cardCornerRadius, style: .continuous)
                .fill(Color.red.opacity(0.10))
        )
        .overlay(
            RoundedRectangle(cornerRadius: AppTheme.cardCornerRadius, style: .continuous)
                .stroke(Color.red.opacity(0.25), lineWidth: 1)
        )
        .accessibilityElement(children: .combine)
    }

    // MARK: - The three ways

    private var desktopOneAccount: some View {
        card(
            title: "Easiest: one account from Muse Switcher on your Mac",
            icon: "laptopcomputer",
            tint: .indigo
        ) {
            step(1, "Open Muse Switcher on your Mac. Click the account you want, so it opens and its card expands. Check that it is logged in — you can see its chats.")
            step(2, "On that account's card, click the small cookie icon in the bottom row. When you hover over it, it says “Copy Cookie (Netscape)”. A message like “Copied 12 cookies (NETSCAPE)” appears. The cookies are now copied — you will not see them yet.")
            step(3, "Get the copy to your iPhone. If your Mac and iPhone use the same Apple ID and are near each other, the copy usually appears on the iPhone by itself (Universal Clipboard) — just paste in the next step. If not, paste it into a note or text file on the Mac, AirDrop that file to your own iPhone, open it, and copy everything.")
            step(4, "Back here: type a name for the account, tap the “Paste cookies” box, and paste. Long lines of gibberish are normal. Do not edit or shorten them.")
            step(5, "Tap “Import cookies”. The account is added and opened.")
            note("The cookie icon only shows on the account that is currently open, so always click the right account first.")
        }
    }

    private var desktopAllAccounts: some View {
        card(
            title: "All accounts at once: a backup file",
            icon: "tray.and.arrow.down.fill",
            tint: .blue
        ) {
            step(1, "In Muse Switcher on your Mac, click the cloud icon at the top. When you hover over it, it says “Encrypted backup & WebDAV sync”.")
            step(2, "Find the card called “Plain cookies backup (JSON)” and click “Export all cookies”. Save the file. Its name looks like muse-switcher-cookies-2026-12-11.json.")
            step(3, "AirDrop that file to your own iPhone, so it ends up in the Files app.")
            step(4, "Back here, tap “Choose a file…” and pick it. Every account in the file is added, and accounts you already have are skipped.")
            note("Do not paste a backup file into the text box — always use “Choose a file…”. And the encrypted .musebackup file from that same page does not work in this app; you need the plain JSON one, so treat the file like a password and delete it when you are done.")
        }
    }

    private var browserMethod: some View {
        card(
            title: "No desktop app? Copy from your browser",
            icon: "globe",
            tint: .teal
        ) {
            step(1, "On your computer, open muse.ai in your browser and log in. Check that your chats load. Make sure it is the account you want.")
            step(2, "Install a cookie exporter extension, for example Cookie Editor. Only get it from your browser's official extension store.")
            step(3, "Keep the muse.ai tab open and in front, then open the extension. Export or copy ALL cookies for this site, as JSON. Button names differ per extension — look for words like “Export” or “Copy”, and choose JSON.")
            step(4, "Move the text or file to your own iPhone the same way as above: your own clipboard, or AirDrop. Then paste it into the “Paste cookies” box here — or, if it is a .json file, use “Choose a file…”.")
            step(5, "Type a name and tap “Import cookies”.")
            note("Export while you are on muse.ai, not on another site. One browser profile holds one Muse account, so repeat this per account.")
        }
    }

    // MARK: - Reference

    private var acceptedFormats: some View {
        card(
            title: "What this app accepts",
            icon: "checkmark.seal.fill",
            tint: .green
        ) {
            Text("In the paste box:")
                .font(.subheadline.weight(.semibold))
            bullet("A JSON array — text that starts with [ — like a browser extension export.")
            bullet("Netscape cookies.txt — lines separated by tabs. This is what the Mac app's cookie icon copies.")
            bullet("A raw cookie header, like name=value; name2=value2. This works, but it leaves out details, so JSON or Netscape is better.")
            Text("With “Choose a file…” (only .json files can be picked):")
                .font(.subheadline.weight(.semibold))
                .padding(.top, 4)
            bullet("A Muse Switcher plain backup file — all its accounts are added, duplicates skipped.")
            bullet("A .json file holding one account's cookies.")
        }
    }

    private var troubleshooting: some View {
        card(
            title: "If something goes wrong",
            icon: "wrench.and.screwdriver.fill",
            tint: .orange
        ) {
            problem(
                "“No cookies found”",
                "The box was empty, only part of the text got copied, or a backup file was pasted as text. Copy again and paste everything without editing it. A backup file goes through “Choose a file…”, not the box."
            )
            problem(
                "It still asks me to log in",
                "The cookies are old or expired, the account was not logged in when you copied, or only some cookies came along. Easiest fix: just log in once inside this app. Or log in on the Mac or in the browser first, then copy fresh cookies — all of them — and import again."
            )
            problem(
                "It opened the wrong account",
                "The cookies came from a different account or browser profile. On the Mac, click the right account before the cookie icon. In a browser, check who is logged in on muse.ai before you export."
            )
            problem(
                "My file is greyed out",
                "The file picker only takes .json. For a .txt file, open it, copy everything, and paste it into the box instead. An encrypted .musebackup file is not accepted here — export the plain JSON backup instead."
            )
            problem(
                "The pasted text looks like gibberish",
                "That is normal. Cookies are meant for computers, not people. Leave the text exactly as it is."
            )
        }
    }

    private var indonesianSummary: some View {
        card(
            title: "Ringkasan (Bahasa Indonesia)",
            icon: "text.book.closed.fill",
            tint: .purple
        ) {
            step(1, "Paling gampang dari Muse Switcher di Mac: klik akun yang mau dipindah sampai kartunya terbuka dan pastikan sudah login, lalu klik ikon cookie kecil di kartu itu (“Copy Cookie (Netscape)”). Cookies langsung ter-copy.")
            step(2, "Pindahkan ke iPhone sendiri: kalau satu Apple ID biasanya copy-nya nyambung sendiri (Universal Clipboard), atau paste ke file teks lalu AirDrop ke iPhone sendiri.")
            step(3, "Di app ini: isi nama, paste ke kotak “Paste cookies” tanpa diedit, lalu tap “Import cookies”. Teks panjang kayak acak-acakan itu normal.")
            bullet("Semua akun sekaligus: di Mac klik ikon awan di atas, cari “Plain cookies backup (JSON)”, klik “Export all cookies”, AirDrop file .json-nya, lalu di sini pakai “Choose a file…” — jangan di-paste ke kotak teks.")
            bullet("Dari browser: login dulu di muse.ai, lalu pakai ekstensi cookie exporter (misalnya Cookie Editor) untuk ekspor SEMUA cookie situs itu sebagai JSON, baru paste di sini.")
            bullet("Kalau tetap diminta login, cookies-nya sudah kedaluwarsa atau kepotong — login sekali di app ini, atau copy ulang yang masih segar.")
            note("Penting: cookies itu sama dengan login kamu. Siapa pun yang punya bisa masuk akunmu tanpa password, jadi jangan kirim ke siapa pun dan jangan paste ke website atau chat.")
        }
    }

    // MARK: - Pieces

    private func card<Content: View>(
        title: String,
        icon: String,
        tint: Color,
        @ViewBuilder content: () -> Content
    ) -> some View {
        VStack(alignment: .leading, spacing: 12) {
            HStack(spacing: 10) {
                Image(systemName: icon)
                    .font(.subheadline.weight(.semibold))
                    .foregroundStyle(.white)
                    .frame(width: 32, height: 32)
                    .background(RoundedRectangle(cornerRadius: 9, style: .continuous).fill(tint))
                    .accessibilityHidden(true)
                Text(title)
                    .font(.headline)
                    .fixedSize(horizontal: false, vertical: true)
                Spacer(minLength: 0)
            }
            content()
        }
        .frame(maxWidth: .infinity, alignment: .leading)
        .padding(16)
        .appCard()
    }

    private func step(_ number: Int, _ text: String) -> some View {
        HStack(alignment: .top, spacing: 12) {
            Text("\(number)")
                .font(.caption.weight(.bold))
                .foregroundStyle(.white)
                .frame(width: 24, height: 24)
                .background(Circle().fill(AppTheme.heroGradient))
            Text(text)
                .font(.subheadline)
                .fixedSize(horizontal: false, vertical: true)
            Spacer(minLength: 0)
        }
        .accessibilityElement(children: .combine)
        .accessibilityLabel("Step \(number). \(text)")
    }

    private func bullet(_ text: String) -> some View {
        HStack(alignment: .top, spacing: 10) {
            Circle()
                .fill(Color.secondary)
                .frame(width: 5, height: 5)
                .padding(.top, 7)
                .accessibilityHidden(true)
            Text(text)
                .font(.subheadline)
                .fixedSize(horizontal: false, vertical: true)
            Spacer(minLength: 0)
        }
    }

    private func problem(_ title: String, _ text: String) -> some View {
        VStack(alignment: .leading, spacing: 3) {
            Text(title)
                .font(.subheadline.weight(.semibold))
            Text(text)
                .font(.subheadline)
                .foregroundStyle(.secondary)
                .fixedSize(horizontal: false, vertical: true)
        }
        .frame(maxWidth: .infinity, alignment: .leading)
        .accessibilityElement(children: .combine)
    }

    private func note(_ text: String) -> some View {
        HStack(alignment: .top, spacing: 10) {
            Image(systemName: "lightbulb.fill")
                .font(.subheadline)
                .foregroundStyle(Color.orange)
                .accessibilityHidden(true)
            Text(text)
                .font(.subheadline)
                .foregroundStyle(.secondary)
                .fixedSize(horizontal: false, vertical: true)
            Spacer(minLength: 0)
        }
        .accessibilityElement(children: .combine)
    }
}

// MARK: - Proxy tutorial

/// Plain-language help for "Dedicated proxy", opened from the proxy
/// settings sheet. Same voice as the cookie tutorial above: short
/// sentences, numbered steps, the exact format providers hand out,
/// and an Indonesian summary. Written for someone who has never
/// bought a proxy: what it is, where to get one, what to paste, and
/// why free proxies are a bad idea for a logged-in account.
struct ProxyTutorialView: View {
    @Environment(\.dismiss) private var dismiss

    var body: some View {
        NavigationStack {
            ScrollView {
                VStack(alignment: .leading, spacing: 16) {
                    header
                    freeProxyWarning
                    buying
                    fillingIn
                    troubleshooting
                    indonesianSummary
                }
                .padding(16)
            }
            .background(Color(uiColor: .systemGroupedBackground))
            .navigationTitle("How to get a proxy")
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .confirmationAction) {
                    Button("Done") { dismiss() }
                }
            }
        }
    }

    private var header: some View {
        HStack(spacing: 14) {
            Image(systemName: "network")
                .font(.system(size: 26, weight: .semibold))
                .foregroundStyle(.white)
                .frame(width: 60, height: 60)
                .background(RoundedRectangle(cornerRadius: 17, style: .continuous).fill(AppTheme.heroGradient))
                .accessibilityHidden(true)
            VStack(alignment: .leading, spacing: 3) {
                Text("What is a dedicated proxy?")
                    .font(.title3.weight(.bold))
                Text("A go-between server for one account. That account's traffic leaves through the proxy's address (its IP) instead of your phone's, like the account is sitting in another city or country. Give each account its own proxy and they no longer share one IP. Accounts without a proxy keep using your normal connection.")
                    .font(.subheadline)
                    .foregroundStyle(.secondary)
            }
            Spacer(minLength: 0)
        }
        .padding(.vertical, 4)
    }

    private var freeProxyWarning: some View {
        HStack(alignment: .top, spacing: 12) {
            Image(systemName: "exclamationmark.shield.fill")
                .font(.title3)
                .foregroundStyle(Color.red)
                .accessibilityHidden(true)
            VStack(alignment: .leading, spacing: 3) {
                Text("Never use a free proxy for a logged-in account")
                    .font(.subheadline.weight(.bold))
                Text("Whoever runs the proxy can see which sites the account connects to and when, and a dishonest one can tamper with unencrypted traffic or harvest sessions. Free proxies are also shared by thousands of strangers, so their IP is usually already flagged, slow, or banned. A proxy you pay a known provider for is the only kind worth putting a login behind.")
                    .font(.subheadline)
                    .foregroundStyle(.secondary)
            }
            Spacer(minLength: 0)
        }
        .padding(16)
        .background(
            RoundedRectangle(cornerRadius: AppTheme.cardCornerRadius, style: .continuous)
                .fill(Color.red.opacity(0.10))
        )
        .overlay(
            RoundedRectangle(cornerRadius: AppTheme.cardCornerRadius, style: .continuous)
                .stroke(Color.red.opacity(0.25), lineWidth: 1)
        )
        .accessibilityElement(children: .combine)
    }

    private var buying: some View {
        card(title: "Buying one (residential is the usual choice)", icon: "cart.fill", tint: .indigo) {
            step(1, "Pick a proxy provider and a plan. For Muse accounts most people buy residential proxies — addresses that look like normal home internet — ideally static (the same IP every day) rather than rotating, so the account's location does not jump around.")
            step(2, "Choose the country or city you want the account to appear from, and how many proxies you need — one per account you want to separate.")
            step(3, "The provider gives you a host, a port, and usually a username and password, often as one line like this:")
            bullet("http://user:pass@gate.example.com:8080")
            bullet("socks5://user:pass@gate.example.com:1080")
            bullet("gate.example.com:8080:user:pass")
            step(4, "HTTP and SOCKS5 both work here. If the provider offers both for the same proxy, either is fine on iPhone — use the host and port that match the type you pick, they are often different ports.")
            note("Some providers authenticate by IP whitelist instead of a password: you register your own IP with them and leave username and password empty here. That breaks when your IP changes (mobile data changes it often), so username + password is easier on a phone.")
        }
    }

    private var fillingIn: some View {
        card(title: "Putting it on an account", icon: "person.crop.circle.badge.checkmark", tint: .blue) {
            step(1, "On the dashboard, long-press the account's card and tap “Dedicated proxy…”. Or tap Manage, then the … menu on the account's row. You can also paste a proxy address while adding a new account, so even the first sign-in uses it.")
            step(2, "Paste the whole line from your provider into “Paste what your provider gave you” and tap “Fill the fields from this”. Check the filled host, port, type and username look right.")
            step(3, "Tap “Test connection”. “Proxy reachable” with a time in ms means the address and password work. Anything else, fix the fields before saving — the troubleshooting below covers the usual causes.")
            step(4, "Make sure the switch at the top is on, then Save. The account's card now shows a “Dedicated proxy” badge with the endpoint.")
            step(5, "Open the account. Its page reloads once so everything — sign-in, chats, quota, group chats — goes through the proxy from then on. Your login is kept.")
            note("The password is stored in this iPhone's Keychain only. It is not in the cookie backup file, so after moving accounts to another device you type the proxy password there once more.")
        }
    }

    private var troubleshooting: some View {
        card(title: "If something goes wrong", icon: "wrench.and.screwdriver.fill", tint: .orange) {
            problem(
                "Test says “Proxy unavailable”",
                "The host, port, username or password is wrong, the proxy plan expired, or the provider only allows whitelisted IPs. Copy the line from the provider again exactly, check the type (HTTP vs SOCKS5) matches the port, and confirm the plan is still active."
            )
            problem(
                "The account page will not load at all",
                "That is this app refusing to fall back to your real IP when the proxy is down — by design, so the account never leaks its real location by accident. Fix the proxy, or turn its switch off to use your normal connection again."
            )
            problem(
                "It asks me to sign in again",
                "A new IP can look like a new location to Muse, so a fresh sign-in or a security check the first time is normal. Sign in once through the proxy and it settles. Avoid switching one account between many IPs."
            )
            problem(
                "Everything is slow",
                "Pick a proxy city closer to you, or a static residential plan instead of a rotating one. The test button's ms number is a quick way to compare."
            )
        }
    }

    private var indonesianSummary: some View {
        card(title: "Ringkasan (Bahasa Indonesia)", icon: "text.book.closed.fill", tint: .purple) {
            step(1, "Proxy itu server perantara buat satu akun: trafik akun itu keluar lewat IP proxy, bukan IP HP kamu. Tiap akun bisa punya proxy sendiri, jadi IP-nya nggak campur.")
            step(2, "Beli di provider proxy, biasanya yang residential dan static (IP tetap), pilih negara/kota dan jumlahnya sesuai akun yang mau dipisah.")
            step(3, "Provider ngasih host, port, username, password — sering dalam satu baris kayak http://user:pass@gate.example.com:8080 atau gate.example.com:8080:user:pass.")
            step(4, "Di app: long-press kartu akun → “Dedicated proxy…”, paste baris itu, tap “Fill the fields from this”, lalu “Test connection”. Kalau hasilnya “Proxy reachable”, tap Save.")
            step(5, "Buka akunnya, halamannya reload sekali, setelah itu semua trafik akun itu lewat proxy. Login tetap aman, nggak perlu login ulang kecuali Muse minta cek keamanan karena IP baru.")
            bullet("Jangan pakai proxy gratis buat akun yang sudah login: yang punya proxy bisa lihat kamu connect ke mana, IP-nya dipakai ribuan orang dan biasanya sudah kena flag/banned.")
            bullet("Password proxy disimpan di Keychain iPhone ini saja, tidak ikut file backup cookies — pindah HP, ketik ulang sekali.")
            note("Kalau proxy mati, akunnya sengaja tidak bisa load daripada diam-diam pakai IP asli kamu. Perbaiki proxynya, atau matikan switch-nya buat balik ke koneksi biasa.")
        }
    }

    // MARK: - Pieces (same shapes as the cookie tutorial)

    private func card<Content: View>(
        title: String,
        icon: String,
        tint: Color,
        @ViewBuilder content: () -> Content
    ) -> some View {
        VStack(alignment: .leading, spacing: 12) {
            HStack(spacing: 10) {
                Image(systemName: icon)
                    .font(.subheadline.weight(.semibold))
                    .foregroundStyle(.white)
                    .frame(width: 32, height: 32)
                    .background(RoundedRectangle(cornerRadius: 9, style: .continuous).fill(tint))
                    .accessibilityHidden(true)
                Text(title)
                    .font(.headline)
                    .fixedSize(horizontal: false, vertical: true)
                Spacer(minLength: 0)
            }
            content()
        }
        .frame(maxWidth: .infinity, alignment: .leading)
        .padding(16)
        .appCard()
    }

    private func step(_ number: Int, _ text: String) -> some View {
        HStack(alignment: .top, spacing: 12) {
            Text("\(number)")
                .font(.caption.weight(.bold))
                .foregroundStyle(.white)
                .frame(width: 24, height: 24)
                .background(Circle().fill(AppTheme.heroGradient))
            Text(text)
                .font(.subheadline)
                .fixedSize(horizontal: false, vertical: true)
            Spacer(minLength: 0)
        }
        .accessibilityElement(children: .combine)
        .accessibilityLabel("Step \(number). \(text)")
    }

    private func bullet(_ text: String) -> some View {
        HStack(alignment: .top, spacing: 10) {
            Circle()
                .fill(Color.secondary)
                .frame(width: 5, height: 5)
                .padding(.top, 7)
                .accessibilityHidden(true)
            Text(text)
                .font(.subheadline)
                .fixedSize(horizontal: false, vertical: true)
            Spacer(minLength: 0)
        }
    }

    private func problem(_ title: String, _ text: String) -> some View {
        VStack(alignment: .leading, spacing: 3) {
            Text(title)
                .font(.subheadline.weight(.semibold))
            Text(text)
                .font(.subheadline)
                .foregroundStyle(.secondary)
                .fixedSize(horizontal: false, vertical: true)
        }
        .frame(maxWidth: .infinity, alignment: .leading)
        .accessibilityElement(children: .combine)
    }

    private func note(_ text: String) -> some View {
        HStack(alignment: .top, spacing: 10) {
            Image(systemName: "lightbulb.fill")
                .font(.subheadline)
                .foregroundStyle(Color.orange)
                .accessibilityHidden(true)
            Text(text)
                .font(.subheadline)
                .foregroundStyle(.secondary)
                .fixedSize(horizontal: false, vertical: true)
            Spacer(minLength: 0)
        }
        .accessibilityElement(children: .combine)
    }
}
