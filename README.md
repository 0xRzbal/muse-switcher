# Muse Switcher — Native macOS, Windows, iOS & Android Multi-Account Client for Meta Muse (`muse.ai`)

> **Fork notice:** This is a fork of [lucaisgrowing/muse-switcher](https://github.com/lucaisgrowing/muse-switcher), MIT licensed, and the original repository and its authors are credited in full; see [`LICENSE`](./LICENSE). Upstream built the desktop clients (macOS + Windows), quota tracking, desktop group chats, Phone Link / Muse Relay, `SKILL.md` tools, plugins, WebDAV/encrypted sync, per-account proxies, and auto-update. This fork is **English-first** and adds a dashboard home, plain cookie backup, native iOS and Android apps, and one shared version/release across all four platforms — details in [What's added in this fork](#whats-added-in-this-fork) below.

<p align="left">
  <strong>English</strong> | <a href="./README.zh-CN.md">简体中文</a> ·
  <a href="https://fallahibagaskara.github.io/muse-switcher/">Website</a> ·
  <a href="https://github.com/fallahibagaskara/muse-switcher/releases/latest">Download (macOS .dmg / Windows .exe / iOS .ipa / Android .apk)</a> ·
  <a href="https://fallahibagaskara.github.io/muse-switcher/llms.txt">llms.txt</a>
</p>

<p align="center">
  <img src="./docs/assets/showcase-fork.png?v=2" alt="Muse Switcher on four platforms: desktop (macOS & Windows), native iOS app, and native Android app" width="100%" />
</p>

**Muse Switcher** (`muse-switcher`) is an ultra-light (**~3.4 MB on macOS / ~4 MB Windows installer**, zero Electron / Chromium bloat) native multi-platform client for **Meta Muse ([muse.ai](https://muse.ai))** built around these workflows:
1. **Native Desktop Multi-Account Workstation**: OS-level isolated containers on **macOS 14+ (Swift 6 + AppKit + WebKit)** and **Windows 10/11 (Rust + Tauri v2 + Edge WebView2)** with per-account proxies, live quota tracking, one-click cross-account handoff, multi-account group chats, `SKILL.md` workflows, and cross-platform encrypted `.musebackup` / WebDAV sync.
2. **Native iOS & Android Apps**: The real desktop `muse.ai` UI in a native shell on iPhone and Android, one isolated login per account, quota dashboard, and group chats — see [iOS App](#ios-app-ios) and [Android App](#android-app-android) below.
3. **Mobile Companion (`Muse Relay`)**: Pair your iPhone or Android in 3 seconds via offline QR code to carry every desktop Muse account in your pocket — sync real `muse.ai` chat history, switch accounts one-handed via an iOS-style bottom sheet, connect directly over LAN/Tailscale or remotely over 4G/5G using your own free **AES-256-GCM end-to-end encrypted** Cloudflare Worker relay, complete with a built-in 3-step self-check and deployment troubleshooter.


## iOS App (`ios/`)

The same Muse Switcher, native on iPhone: the **real desktop muse.ai UI**
(Spaces, Library, checking Muse's work) in a SwiftUI shell, one isolated
persistent login per account, dashboard with quota bars (free plan and
additional token), cookie import with a built-in tutorial, and group chats at
desktop parity — persistent groups, `@all` / `@member` mentions,
Parallel/Review/A2A, roles, shared context, and `@Muse` auto-select. Plain
cookies backups use the identical format as the desktop app, so accounts move
between Mac and iPhone.

Not on the App Store. Every release here ships an **unsigned `.ipa`** next to
the macOS and Windows builds: no Mac needed, sign and install it from Windows
with your own free Apple ID — beginner guide in English and Bahasa Indonesia:
**[ios/docs/INSTALL-WITHOUT-MAC.md](ios/docs/INSTALL-WITHOUT-MAC.md)**. With a
Mac, open `ios/MuseSwitcher.xcodeproj` in Xcode and run it to your iPhone;
details in **[ios/README.md](ios/README.md)**. Version numbers are shared
across platforms from v1.7.4 on (the iOS app was v1.3.0 in its old repo).

## Android App (`android/`)

The same Muse Switcher, native on Android: the **real desktop muse.ai UI**
(Spaces, Library, checking Muse's work) in a Kotlin shell, one isolated
WebView profile per account so logins never mix, a dashboard with quota (free
plan and additional token), and group chats. Plain cookies backups use the
identical format as the desktop and iOS apps, so accounts move between Mac,
iPhone, and Android.

Not on the Play Store. From v1.7.5 on, every release here ships one
**universal `.apk`** next to the macOS, Windows, and iOS builds — the same
file for arm64 phones and x86_64 emulators, Android 8.0+, no account and no
keystore to manage. It does need an up-to-date **Android System WebView**
(account isolation depends on it, and the app says so plainly instead of
guessing), and Android will ask once about installing from your browser.
Beginner guide in English and Bahasa Indonesia, including the Play Protect
warning, updates, and emulator testing:
**[android/docs/INSTALL-ANDROID.md](android/docs/INSTALL-ANDROID.md)**. To
build it yourself, open `android/` in Android Studio or run Gradle with
JDK 17; details in **[android/README.md](android/README.md)**. Version
numbers are shared across platforms; Android joins at v1.7.5.


## What's added in this fork

Everything in this section is new in this fork; the desktop capabilities
documented further down (quota tracking, desktop group chats, Phone Link /
Muse Relay, skills, plugins, WebDAV sync, proxies, auto-update) come from
[upstream](https://github.com/lucaisgrowing/muse-switcher) and are credited
to its authors.

- **English-first UI** — the upstream Chinese interface translated to
  English throughout (Chinese text is kept only where it matches Muse's own
  page text for detection).
- **Dashboard home (desktop)** — an account overview as the default view,
  with quota at a glance.
- **Plain cookie backup** — export all accounts' cookies to one readable
  JSON file and import it back, with duplicate accounts skipped on import.
  The same backup format works on every platform in this fork, so accounts
  move freely between Mac, Windows, iPhone, and Android.
- **Native iOS app (`ios/`)** — SwiftUI + WKWebView with the real desktop
  `muse.ai` UI (Spaces, Library, checking Muse's work), one persistent
  isolated login per account, free-plan + additional-token quota, cookie
  import with a built-in tutorial, multi-select delete, and group chats at
  desktop parity (`@all` / `@member` mentions, Parallel/Review/A2A, roles,
  shared context, `@Muse` auto-select). Every release ships an unsigned
  `.ipa` plus a no-Mac install guide.
- **Native Android app (`android/`)** — Kotlin with one isolated WebView
  profile per account, the same desktop UI, quota dashboard, cookie import
  with tutorial, and group chats. Every release ships one universal `.apk`
  (Android 8.0+) signed with a permanent key, so updates install in place.
- **In-app sign-in on iOS & Android** — Google/Meta login popups stay inside
  the app and land in the right account's session instead of jumping to the
  system browser.
- **One repo, one version, one release** — macOS, Windows, iOS, and Android
  live in this monorepo and ship together from a single GitHub Release
  (shared versions since v1.7.4; Android joined in v1.7.5). The desktop
  auto-updater points at this fork's releases.
- **Release safety** — CI builds for every platform, and a release check
  that refuses to ship stale or wrong-version assets.

### New in v1.8.0

- **Manual "Check for updates"** on the iOS and Android dashboard — tap to
  check right away instead of waiting for the once-a-day automatic check.
- **Account search** on mobile — filter accounts by name or email.
- **Tidier mobile dashboard** — account total, updates, group chats,
  search, swipeable account cards, backup, then auto-approve.

### New in v1.7.9

- **Merged from upstream v1.7.6–v1.7.9** (desktop, credited to the
  upstream authors): **Split View** — two accounts side by side with a
  draggable divider, swap/close controls, right-click an account to open
  it in the right pane, and ⌘⇧\ / Ctrl+Shift+\ to toggle; quick
  prompts and skills can optionally be sent to **both panes** at once.
  **Background memory reclaim** — with background hibernation on, idle
  hidden WebViews are unloaded after 4 minutes, plus a **Free RAM**
  button in Settings (accounts with auto-approve on are never unloaded,
  so their watcher keeps running). A fuller **English UI pass** covers
  remaining Chinese strings, including native error messages, and the
  macOS menu-bar icon is redrawn as stacked account cards.

### New in v1.7.7

- **Publish-action approval cards** — cards whose button says "Post
  photo", "Publish", "Upload" (instead of "Allow") are now recognised
  and auto-approved in Filtered and Full modes on all four platforms.
- **iOS keep-awake banner** no longer covers the back button or the
  account switcher.

### New in v1.7.6

- **Per-account auto-approve (all four platforms)** — opt-in per account
  (default off), watched without opening the account's chat. Two modes:
  **Filtered** clicks ordinary tool approvals including publish/upload
  tasks, while payment, password/credential, pure-delete, and
  send-to-people cards stay manual; **Full** allows every standard
  approval card, only if you explicitly choose it. "Always allow" is
  never auto-clicked in either mode. On Android it can keep running in
  the background via a foreground service; on iOS a keep-screen-awake
  toggle covers the same need.
- **Per-account proxy on iOS & Android** and **media downloads** that land
  in Photos / the gallery instead of a dead tab.
- **Merged from upstream v1.7.4 + v1.7.5** (desktop): cross-account
  Skill & MCP sync hub, scheduled-tasks board, mini companion window
  (⌘M / Ctrl+M), command palette (⌘K / Ctrl+K), page zoom (⌘+ / ⌘- / ⌘0),
  privacy PIN lock, dynamic avatar accent, group-chat memory isolation,
  and an English/中文 interface-language switch (English by default here).

---

## Flagship Feature: Mobile Companion (`Muse Relay`)

Stop logging in and out on mobile Safari. Control every isolated Muse account running on your desktop from one clean, full-screen mobile app:

- **Full-Screen PWA & Persistent Home Screen Pairing**: Enable **Muse Relay** from the desktop toolbar and scan the offline QR code. Add it to your iOS/Android Home Screen to launch full-screen without browser chrome — pairing stays preserved across launches.
- **Live Desktop Chat History Sync**: Open any account to pull its real `muse.ai` conversation history (including images & earlier turns) directly from desktop, automatically waking background accounts when needed.
- **One-Thumb Native Bottom-Sheet Switcher**: Tap the circular account avatar next to the composer (or the top header) to slide up a full-width native-style sheet with live base/extra quota bars, instant switching, **⚡ Best Quota**, and **↪ Continue** context handoff.
- **Dual Connection Modes (LAN Direct + 4G/5G E2EE Relay)**:

| Mode | Best For | Setup | Privacy & Isolation |
| --- | --- | --- | --- |
| **LAN / Tailscale Direct** | Home / office Wi-Fi or Tailscale | Zero config — scan offline QR | Local direct connection + random Bearer token |
| **4G/5G Self-Hosted E2EE Relay** | Commuting & remote mobile access | 1-min deploy via [`relay-worker/`](./relay-worker/README.md) (100k free Cloudflare Worker requests/day) | Per-desktop random room ID + 256-bit `AES-256-GCM` E2EE; relay sees only ciphertext, stores zero chats, 1-click key rotation |

- **Built-in 3-Step Self-Check & Deployment Troubleshooter**:
  - Saving a relay URL runs a live 3-step check (**Format → HTTP `/health` → real WSS handshake + latency**) so you know immediately whether your relay works.
  - Hit a CLI error while deploying? Paste the terminal output directly into the desktop troubleshooter to identify the exact issue and copy a 1-click fix command.
- **Remote Group Chats & Tool Approvals**: Steer multi-account group chats from your phone and approve pending Muse tool-execution prompts in one tap.

---

## Desktop Capabilities

### 1. OS-Level Multi-Account Isolation & Instant Switching
- **True Container Isolation**: Each Muse account gets its own UUID-backed macOS `WKWebsiteDataStore(forIdentifier:)`, completely isolating cookies, `localStorage`, and `IndexedDB`.
- **Smart Warm-Pool Switching**: Configurable same-IP warm-account cap (default 2 most-recently-used accounts; independent proxies unaffected) + background quiet mode for fast `⌘1–9` / `⌘[` / `⌘]` switching while minimizing same-IP concurrency.
- **Per-Account Proxy & Timezone**: Native macOS 14+ `WKWebsiteDataStore.proxyConfigurations` supporting HTTP CONNECT & SOCKS5 proxies with built-in latency testing, plus per-account custom IANA timezones.
- **Cookie Import / Export, Tags & Pinning**: Paste JSON, Netscape `cookies.txt`, or HTTP `Cookie:` headers directly into an isolated container; organize accounts with custom tags, tag filters, and pinning.

### 2. Muse Power Workflow Tools (`v1.3.0`)
- **Live Quota Sync & One-Click Best-Quota Handoff**: Automatically tracks base plan usage, reset dates, and top-up extra quota. Switch to the freshest account in one click, or click **Continue** to extract recent conversation context and pre-fill the next account's composer.
- **Quick Navigation & Spaces**: Built-in Back / Forward / Home / **Muse Spaces** / Copy Page Link toolbar.
- **Customizable Quick Prompt Bar**: 1-click prompt capsules below the toolbar (click to fill, `Shift+click` to send immediately) plus `/slash` skill completion.
- **Native macOS Task Notifications**: Get macOS notifications when a background or minimized Muse finishes a reply or awaits tool-approval confirmation; click the notification to jump directly to that account.

### 3. Multi-Account Group Chat Orchestration
- Bring multiple isolated Muse accounts, **OpenAI-compatible APIs** (OpenAI, DeepSeek, Ollama), and **local CLIs** (Claude Code, Codex CLI) into a single group chat.
- Supports **Parallel**, **Review Pipeline** (draft → cross-review → synthesis), and **A2A Relay** (1–3 hops) modes with `@Muse` quota-aware auto-routing, failure cooldowns, and shared context pinning.

### 4. `SKILL.md` Library, Plugins & Encrypted Sync
- **SKILL.md & Declarative Plugins**: Import/export standard YAML-frontmatter `SKILL.md` files, scan local skill directories, enable safe single-use tool auto-approval, export Muse chats to Markdown, inject custom CSS, or install JSON plugins with webhooks.
- **End-to-End Encrypted Backup & WebDAV Sync**: Local `.musebackup` export/import (PBKDF2-SHA256 + `AES-256-GCM`) and WebDAV sync (Jianguoyun, Nextcloud, AList/OpenList, NAS), plus legacy Chrome extension migration and built-in GitHub Releases auto-updater.

---

## Download or Build (macOS, Windows, iOS & Android)

Download the latest installers from **[GitHub Releases](https://github.com/fallahibagaskara/muse-switcher/releases/latest)**:
- **macOS (Apple Silicon)**: `Muse-Switcher-*-macOS-arm64.dmg`
- **Windows (x64)**: `Muse-Switcher-*-Windows-x64-setup.exe` (uses built-in Edge WebView2)
- **iOS (unsigned .ipa)**: `MuseSwitcher-*-unsigned.ipa` — sign it with your own free Apple ID, no Mac needed; see [ios/docs/INSTALL-WITHOUT-MAC.md](ios/docs/INSTALL-WITHOUT-MAC.md)
- **Android (8.0+, universal)**: `MuseSwitcher-*.apk` — see [android/docs/INSTALL-ANDROID.md](android/docs/INSTALL-ANDROID.md)

> **Windows first-launch tip**: Because this open-source build is not yet signed with a commercial EV certificate, Windows SmartScreen may appear on first run — click **"More info" → "Run anyway"** to proceed.

Or build from source:

```bash
# macOS (requires macOS 14+, Swift 6, Node.js 20+)
npm install
npm run build:app   # Outputs dist/Muse Switcher.app (~3 MB)
npm start           # Build and launch

# Windows (requires Rust stable, Node.js 20+)
npm install
npm run build:win   # Outputs windows/src-tauri/target/release/bundle/nsis/*-setup.exe (~3.8 MB)
```

### Verification & Tests

```bash
npm run typecheck
npm test
```

---

## License

MIT

---

## Star History

<a href="https://star-history.com/#fallahibagaskara/muse-switcher&Date">
 <picture>
   <source media="(prefers-color-scheme: dark)" srcset="https://api.star-history.com/svg?repos=fallahibagaskara/muse-switcher&type=Date&theme=dark" />
   <source media="(prefers-color-scheme: light)" srcset="https://api.star-history.com/svg?repos=fallahibagaskara/muse-switcher&type=Date" />
   <img alt="Star History Chart" src="https://api.star-history.com/svg?repos=fallahibagaskara/muse-switcher&type=Date" />
 </picture>
</a>
