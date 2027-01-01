# Forklog

Use your Android phone from your PC, over your own Wi-Fi. No accounts, no cloud, nothing leaves your home network.

- **Files:** browse the recent photos, videos, voice notes and documents of every app on the phone (WhatsApp, Camera, Downloads, Screenshots…), download them, and drag files onto the PC window to send them to the phone.
- **Screen:** see the phone's screen live on the PC, about half a second behind.
- **Control:** click, scroll, swipe, press Back or Home, and type on the phone with the PC's keyboard (any language, emoji, paste).

Android 11+ on the phone. Linux or Windows on the PC.

> Forklog isn't on Google Play: Play only allows "All files access" for file managers, backup and antivirus apps, and Android makes apps from outside a store jump through a few extra hoops. This README walks you through every one of them. Most people only need the first half.

---

## 1. Install

### On the phone
1. Open the [latest release](../../releases/latest) in the phone's browser and download `Forklog-<version>.apk`.
2. Open the downloaded file and tap **Install**. The first time, Android asks to allow installing apps from your browser or file manager: allow it.
3. If it says **"App not installed"**, see [Troubleshooting → Installing the phone app](#app-not-installed).

### On the PC
From the same release page:

| PC | File | How |
|---|---|---|
| Fedora / openSUSE | `Forklog-<version>.x86_64.rpm` | `sudo dnf install ./Forklog-<version>.x86_64.rpm` |
| Ubuntu / Mint / Debian | `Forklog-<version>-amd64.deb` | `sudo apt install ./Forklog-<version>-amd64.deb` |
| Any Linux | `Forklog-<version>-x86_64.AppImage` | `chmod +x Forklog-*.AppImage` then run it |
| Windows 10/11 | `Forklog-<version>-setup.exe` | run it (see [SmartScreen](#windows-smartscreen)) |

## 2. Connect
1. Put the phone and the PC on the **same Wi-Fi**.
2. Open Forklog on the PC. It shows a QR code.
3. Open Forklog on the phone, tap **Scan the PC code**, and point the camera at it. Don't use the phone's normal camera app: it doesn't know Forklog codes and just searches them on the web.

A new code appears every time, and a code only works once. Forklog stops by itself after 15 idle minutes, when the Wi-Fi changes, or when you tap **Stop** in the phone's notification.

## 3. The phone's permissions (each one is optional)
The phone app shows a card for each permission you haven't given yet, with a button that opens the right setting.

| Card | Needed for | What it does |
|---|---|---|
| **Allow All files access** | Files | Lets the PC list other apps' documents. Photos and videos alone would need less, but PDFs and voice notes from other apps need this. |
| **Allow notifications** | Everything | The "Forklog is on" notification with its Stop button, and the screen-sharing request. |
| **Allow updates from the PC** | Updating | Lets the PC app send a newer Forklog, which Android then asks you to install. Only Forklog itself, signed with the same key. |
| **Allow control from the PC** | Control | Turns on the **Forklog control** Accessibility Service. Android 13+ blocks this for apps installed from a file, see [Restricted setting](#restricted-setting). |
| **On Xiaomi phones** | Staying on | Autostart and battery settings, see [Forklog stops when the screen is off](#stops-screen-off). |

## 4. Use it
- **Files:** pick an app on the left and a type on top. Click a file to download it, or tick several and press **Download**. Downloads go to `Downloads/Forklog` on the PC. Drop files anywhere on the window to send them to `Download/Forklog` on the phone.
- **Screen:** click **Screen**. The phone shows a notification: tap it, then **Start** (Android asks every time, on purpose). The label under the screen says `WebCodecs` (fast) or `MSE` (fallback) and the frames per second; a still screen sends few frames, which is normal.
- **Control** (while the screen is shared): click = tap, hold = long press, drag = swipe, mouse wheel = scroll, right-click or Esc = Back. The ■ ● ◀ ⌄ bar under the screen is Recents, Home, Back and the notification shade. To type, click a text field on the phone, then type on the PC.
- **Updating the phone app:** in the PC app, **Update phone app…** → pick the new `Forklog-<version>.apk` → tap **Install** on the phone, then scan again.

---

## Troubleshooting

### Installing the phone app <a id="app-not-installed"></a>

**"App not installed"**
This message hides the real reason. Try these in order:
1. **Download it again** and wait until the download has fully finished before opening it. Some installers fail on a half-written file.
2. **Open the APK from a different app**: the phone's own file manager instead of the browser's downloads list, or the other way round. Some phones' installers refuse files for no visible reason and accept them from another app.
3. **Uninstall the old Forklog first** if it came from somewhere else (another build, another key). Android only updates an app with one signed by the same key.
4. Still failing? Install it with adb (below): instead of "App not installed" it prints the exact reason.

**"Blocked by Play Protect"** → tap **More details → Install anyway**. It warns about every app that isn't from Play.

### Setting up adb over Wi-Fi <a id="adb"></a>
adb is Android's official developer tool. Forklog only needs it for the two Android locks below, and only once.

1. **Install it on the PC:** Fedora `sudo dnf install android-tools`, Ubuntu `sudo apt install adb`, Windows: [Platform Tools](https://developer.android.com/tools/releases/platform-tools) (unzip it and run `adb` from that folder).
2. **Turn on Developer options on the phone:** Settings → About phone → tap **Build number** 7 times (on Xiaomi: **OS version**).
3. Developer options → turn on **Wireless debugging**, then tap its name to open it.
4. **Pair** (only the first time): tap **Pair device with pairing code**. A popup shows an address and a 6-digit code. Keep it open and run:
   ```sh
   adb pair <phone-ip>:<port from the popup>
   ```
   and type the 6-digit code.
5. **Connect**: close the popup. The Wireless debugging screen shows **IP address & Port** with a *different* port:
   ```sh
   adb connect <phone-ip>:<port from "IP address & Port">
   ```

| Message | Meaning |
|---|---|
| `failed to connect … Connection refused` | You used the pairing port with `connect`, or the port changed. Ports change every time Wireless debugging restarts, so read the screen again. |
| "Pairing unsuccessful" on the phone | A `connect` was sent to the pairing port. Pair again with a new popup. |
| `more than one device/emulator` | adb found the phone twice (by address and by auto-discovery). Add `-s <phone-ip>:<port>` to the command. |
| `device '…' not found` | The connection dropped, usually because Wireless debugging was turned off or restarted. Connect again. |

**Installing with adb:** `adb -s <phone-ip>:<port> install -r Forklog-<version>.apk` (download the APK to the PC first).

| adb says | Fix |
|---|---|
| `Success` | Done. The phone's normal installer was the problem. |
| `INSTALL_FAILED_USER_RESTRICTED: Install canceled by user` | **Xiaomi/Redmi/POCO:** Developer options → turn on **Install via USB** (it asks you to sign in to a Mi account). Then run the command again with the phone unlocked and tap **Install** on the popup. |
| `INSTALL_FAILED_UPDATE_INCOMPATIBLE` | The installed Forklog is signed with another key: uninstall it, then install again. |
| `INSTALL_FAILED_VERSION_DOWNGRADE` | The phone has a newer Forklog than the file. Use the latest release. |

Turn **Wireless debugging** off again when you're done.

### "Restricted setting" when turning on Forklog control <a id="restricted-setting"></a>
*"For your security, this setting is currently unavailable."* Android 13+ blocks Accessibility for apps installed from a file until you unlock it. The unlock option only appears **after** you've seen this message once.

- **Most phones (Pixel, Samsung, Motorola…):** Settings → Apps → Forklog → **⋮** (top right) → **Allow restricted settings** → confirm with your PIN or fingerprint. Then turn on **Forklog control** in Accessibility.
- **Xiaomi / Redmi / POCO (HyperOS, MIUI):** the ⋮ menu there doesn't have the option. Use adb once (see [adb](#adb)):
  ```sh
  adb -s <phone-ip>:<port> shell appops set com.aardapeker.forklog ACCESS_RESTRICTED_SETTINGS allow
  ```
  It prints nothing when it works. Then Settings → Accessibility → Downloaded apps → **Forklog control** → on. Updates keep the unlock.

Android shows a long warning about what an Accessibility Service can do. Forklog control only acts on commands from your PC **while you're sharing the screen with it**, reads nothing on the screen and logs nothing. You can turn it off there any time.

### The phone can't connect to the PC
- **"…wrong or old code"**: scan the code that's on the PC right now. Each code works once, and a new one appears after every disconnect.
- **"Connection refused" / "timed out" / "Your PC isn't on this Wi-Fi"**: both must be on the same network. Guest networks and some routers' **AP isolation** (often on by default for 5 GHz or guest Wi-Fi) stop devices from seeing each other. A VPN on either device can too.
- **The PC's firewall** may block port 47100:
  - Fedora: `sudo firewall-cmd --permanent --add-port=47100/tcp && sudo firewall-cmd --reload`
  - Ubuntu with ufw: `sudo ufw allow 47100/tcp`
  - Windows: when Windows asks, allow Forklog on **private networks**.
- **Quick test:** while the PC shows its code, open `http://<pc-ip>:47100` in the phone's browser (the address is under the QR code). If the browser quickly says the page is empty or the connection was reset, the network is fine and it's the code. If it keeps loading until it times out, a firewall or the router is blocking it. Afterwards press **New code** on the PC.

### Forklog stops when the screen is off <a id="stops-screen-off"></a>
Some phones kill background apps aggressively.
- **Xiaomi / Redmi / POCO:** turn on **Autostart** for Forklog, and in App info set **Battery saver → No restrictions** (both buttons are on Forklog's Xiaomi card).
- **Samsung:** Settings → Battery → Background usage limits → add Forklog to **Never sleeping apps**.
- **Others:** Settings → Apps → Forklog → Battery → **Unrestricted**.

[dontkillmyapp.com](https://dontkillmyapp.com) lists the steps for many more brands.

### Screen sharing
- **Black screen, but the rest works:** the app on the phone blocks screen capture (banking apps, password fields, paid video, some private chats). That's Android's protection, and Forklog doesn't try to get around it.
- **Stuck on "Look at your phone":** tap Forklog's notification on the phone, then **Start**. No notification? Allow Forklog's notifications.
- **"This PC can't play the phone's H.264 video yet"** (Linux): install an H.264 decoder for GStreamer, then restart Forklog.
  - Fedora: `sudo dnf install gstreamer1-plugin-openh264 gstreamer1-plugins-bad-free`
  - Ubuntu: `sudo apt install gstreamer1.0-libav gstreamer1.0-plugins-bad`
- **Big delay:** check the label under the screen. `MSE` buffers more than `WebCodecs`. On busy 2.4 GHz Wi-Fi, a 5 GHz network helps; the phone drops frames rather than falling behind.
- **The picture is small with black bars:** the phone is rotated. Taps still land in the right place.

### Control
- **"Share the screen first, then control it":** control only works while the screen is shared, so you always see what it does.
- **"Turn on control on the phone…":** see [Restricted setting](#restricted-setting).
- **"Click a text field on the phone first":** click the field in the screen view so the phone's cursor is in it, then type.
- **Typing does nothing in one app:** some fields (games, some web pages, banking apps) don't accept text from Accessibility. Other apps work normally.

### Files
- **An app's files are missing:** Android keeps every app's private storage (`Android/data/…`) off-limits, even with All files access. Only what apps save to shared folders shows up. Telegram, for example, shows files you saved to Downloads or the gallery, not its cache. Hidden folders and folders named `Private` are skipped on purpose.

### Windows SmartScreen <a id="windows-smartscreen"></a>
"Windows protected your PC" → **More info → Run anyway**. The installer isn't code-signed (that costs money every year), so Windows doesn't know it yet.

### AppImage doesn't start (Ubuntu)
Install FUSE 2: `sudo apt install libfuse2t64` (or `libfuse2` on older Ubuntu).

---

## Privacy and security
- Off until you scan a code. It never restarts by itself.
- The QR code holds a fresh 32-byte key. Each connection derives its own keys from it (HKDF-SHA256), and every message is AES-256-GCM encrypted and authenticated, so other devices on the Wi-Fi see only noise and can't inject anything.
- The phone connects out to the PC; it never listens on the network. It only accepts private addresses in its own Wi-Fi subnet, and uses the Wi-Fi even when mobile data is on.
- The PC only gets file IDs, never paths. Only `DCIM`, `Pictures`, `Movies`, `Download`, `Documents` and `Android/media` are exposed.
- Screen sharing needs Android's consent every time. Control only works while the screen is shared.
- Phone updates from the PC only install Forklog itself, signed with the same key.
- Logs never contain file names or contents.

---

## For developers
- `android/`: the phone app (Kotlin, no framework). `desktop/`: the PC app (Tauri 2: Rust + React/TypeScript). `desktop/core/`: the PC side of the protocol without the GUI. `PROTOCOL.md`: how the two talk, with test vectors both sides check.
- Tests: `cargo test -p forklog-core` in `desktop/` (protocol vectors, a fake phone session, MP4 muxing checked with ffprobe when ffmpeg is installed); the phone's unit tests run in CI.
- Desktop dev: `cd desktop && npm ci && npx tauri dev` (Fedora: `sudo dnf install webkit2gtk4.1-devel libappindicator-gtk3-devel librsvg2-devel`).
- Testing the phone without the PC app: `pip install --user cryptography qrcode`, then `python3 tools/fake_pc.py --upload some.pdf`, and scan the code in the terminal.

### Builds
A commit whose message contains `Build: apk`, `Build: desktop` or `Build: both` builds that part in GitHub Actions and publishes it under Releases (version `0.2.<run>`).

The APK's signing key lives only in GitHub secrets. To use your own, in a fork:
```sh
keytool -genkeypair -v -keystore forklog.keystore -alias forklog -keyalg RSA -keysize 4096 -validity 10000 -dname "CN=Forklog"
gh secret set FORKLOG_KEYSTORE_B64 < <(base64 -w0 forklog.keystore)
gh secret set FORKLOG_KEY_ALIAS --body forklog
gh secret set FORKLOG_KEYSTORE_PASSWORD     # asks for it
```
Keep `forklog.keystore` out of the repo (`.gitignore` blocks it). Without these secrets, builds use a throwaway key, and each one has to be uninstalled before the next can be installed.

## License
[MIT](LICENSE): use it, change it, share it. No warranty.
