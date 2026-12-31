<div align="center">

<picture>
  <source media="(prefers-color-scheme: dark)" srcset="docs/icon-dark.svg">
  <img src="docs/icon.svg" width="96" height="96" alt="Waygate icon">
</picture>

# Waygate

**Control default handlers & cross-app jumps on Android 12+**

Picker takeover · Domain routing · Jump guard

<p>
  <a href="https://github.com/Yilink/Waygate/releases"><img src="https://img.shields.io/github/v/release/Yilink/Waygate?label=Release&color=0066E6" alt="Release"></a>
  <img src="https://img.shields.io/badge/Android-12%20--%2016-3DDC84?logo=android&logoColor=white" alt="Android 12-16">
  <img src="https://img.shields.io/badge/LSPosed-API%20101%2B-6750A4" alt="LSPosed API 101+">
  <a href="LICENSE"><img src="https://img.shields.io/badge/License-GPL--3.0-0066E6" alt="GPL-3.0"></a>
</p>

[简体中文](README.md) · **English**

</div>

---

| Timeline | Reroute | Rules | File Picker |
| :---: | :---: | :---: | :---: |
| <img src="docs/screenshots/timeline.jpg" width="220" alt="Live jump timeline"> | <img src="docs/screenshots/reroute.jpg" width="220" alt="One-tap reroute, ask, or block"> | <img src="docs/screenshots/rules.jpg" width="220" alt="Default pickers and routing rules"> | <img src="docs/screenshots/picker_files.jpg" width="220" alt="File picker takeover sheet"> |

## Features

### 1. Use your preferred gallery & file manager
On Android 13+, many apps force the built-in Photo Picker or Files app, hiding third-party galleries and file managers like MT Manager.

Override **Photo / File Pickers** (and optionally the **APK Installer**) globally or per app at the top of the **Rules** tab:
- **Set a default**: Route photo picking to your gallery, file picking to MT Manager, or APK installs to a third-party installer.
- **Expand the chooser**: Restore hidden third-party galleries and file managers into the system chooser when you prefer choosing each time.
- **Per-app exemption**: Set apps that rely on native SAF directory access to **Keep Original** without affecting other apps.

<p align="center">
  <img src="docs/screenshots/compare_file_picker.png" width="560" alt="Before (System Files) vs After (MT Manager)">
  <br>
  <sub>Before (System Files) → After (MT Manager)</sub>
</p>

### 2. Route by source app & domain
Decide which app handles cross-app links and custom schemes:
- **Route domains to clients or browsers**: e.g., `y.music.163.com` in QQ → NetEase Cloud Music, `accounts.google.com` in Google → Kiwi Browser, `linux.do` in Grok → FluxDO.
- **Unwrap locked-in browser schemes**: e.g., `mibrowser://` in Super XiaoAi → Via automatically extracts and opens the underlying web URL.
- **Pick a specific Activity**: When a target app exposes multiple entry points, route straight to the one you want.

### 3. Skip redirect pages & block unwanted launches
- **Direct external links**: 21 built-in rules (Zhihu, CoolApk, Weibo, WeChat, etc.) skip "leaving app" interstitials and pass the real URL straight into your routing rules, without affecting logins or payment callbacks.
- **Ask / Block**: Prompt before unwanted app-to-app jumps or drop them silently. Blocking launches that expect a result automatically returns a canceled state so the calling app never gets stuck loading.

<p align="center">
  <img src="docs/screenshots/compare_unwrap.png" width="560" alt="Skip redirect warning interstitial and open target page directly">
  <br>
  <sub>Before (Redirect interstitial) → After (Direct target page)</sub>
</p>

### 4. Configure straight from Timeline — no regex needed
No package names or complex rules to write. Tap any captured jump in **Timeline**, pick the scope, condition, and target app — changes apply immediately without rebooting.

---

## Highlights

- **System Framework (`system`) only**: Never injects into regular apps — zero per-app memory overhead and avoids in-process Xposed injection checks.
- **Offline & APK under 2 MB**: Only requests `QUERY_ALL_PACKAGES` to list installed apps (no internet or storage permissions); jump history stays in RAM only; JSON rule export/import supported.
- **Material 3 UI**: Light/Dark themes, 6 built-in color presets, and Android 12+ Dynamic Color.

---

## Requirements

- **OS**: Android 12 – 16 (tested on HyperOS; expected to work on other standard AOSP-based ROMs — feedback with diagnostics welcome)
- **Framework**: LSPosed (requires LibXposed API 101+; legacy LSPosed 1.9.2 is not supported)

---

## Usage

1. Install the APK from [Releases](https://github.com/Yilink/Waygate/releases), enable Waygate in LSPosed, and select **System Framework (`system`) only**.
2. **Reboot** your device and open Waygate to confirm it shows **Active**.
3. Switch to **Timeline** and tap any captured jump (or **Test Jump** in the menu) to start adding rules.

> Note: Waygate only governs cross-app launches (not in-app WebViews or intra-app navigation). Launchers, SystemUI, permission dialogs, and other critical system components are protected against blocking.

---

## Reporting Issues

1. Open **Waygate → Settings → top Status card → Diagnostics → Copy** (supports preview and toggling off recent jumps so you can review redaction before sharing).
2. Paste into a new [GitHub Issue](https://github.com/Yilink/Waygate/issues). LSPosed logs are usually not needed upfront — attach them if a core hook reports `false`, a crash occurs, or further troubleshooting is needed.

---

## License

[GNU General Public License v3.0](LICENSE)
