# Forklog

Use your Android phone from your PC over your own Wi-Fi. No accounts, no cloud.

- `android/`: the phone app (Kotlin, Android 11+). It never listens on the network: it scans the PC's QR code and connects out.
- `desktop/`: the PC app (Tauri 2: Rust + React/TypeScript, Linux and Windows). It shows the QR code and listens for the phone.
  - `desktop/core/`: the PC side of the protocol, with no GUI, so `cargo test -p forklog-core` runs it against a fake phone anywhere.
  - `desktop/src-tauri/`: the window and the commands the UI calls. `desktop/src/`: the UI.
- `tools/fake_pc.py`: a terminal stand-in for the PC app, for testing the phone.
- `PROTOCOL.md`: how the two talk, with test vectors both sides check.

## Phases
1. **Files**: recent photos, videos, audio and documents from every app's shared folders, with thumbnails, filters by app and type, downloads, and uploads into `Download/Forklog/`.
2. **Screen**: the live phone screen on the PC (MediaProjection + hardware H.264, played with MSE). Apps that block capture stay black.
3. **Control** (now): tap, scroll, Back, Home and typing (Turkish letters too) through an Accessibility Service you turn on yourself.

## Security
- Off until you scan a code; stops after 15 idle minutes, when Wi-Fi drops or changes, when the PC goes away, or from the notification's Stop button. It never restarts by itself.
- The QR code holds a fresh 32-byte key. Each connection derives its own keys from it (HKDF-SHA256) and every frame is AES-256-GCM encrypted and authenticated, so other devices on the Wi-Fi see only noise and can't inject anything.
- The phone accepts only private IPv4 addresses in its own Wi-Fi subnet, and connects through the Wi-Fi network even when mobile data is on.
- The PC only ever gets file ids, never paths. Only `DCIM`, `Pictures`, `Movies`, `Download`, `Documents` and `Android/media` are exposed; hidden folders and folders named `Private` are skipped. Upload names are stripped to a plain file name.
- Logs never contain file names or contents. Nothing secret is in this repo.

### What Android doesn't allow (for any app)
Apps' private storage (`Android/data/…`) is off-limits even with All files access, so only what apps save to shared folders shows up. Telegram, for example, shows files you saved to Downloads or the gallery, not its cache.

## Permissions
- **All files access**: needed for other apps' documents (photos and videos alone would need less). Asked with an explanation on the main screen.
- Camera (scanning the code), notifications, Wi-Fi/network state, wake lock, and a `connectedDevice` foreground service while connected.
- Not on Google Play: All files access is only allowed there for file managers, backup and antivirus apps, and the Accessibility Service of phase 3 would need a separate declaration. Install the APK from Releases.

## Xiaomi / HyperOS
Turn on **Autostart** for Forklog and set **Battery saver → No restrictions** (both linked from the main screen), or HyperOS may kill it with the screen off.

## The PC app
Download it from Releases: `Forklog-…-x86_64.AppImage` (any Linux: `chmod +x` it and run), `.rpm` (Fedora), `.deb` (Ubuntu/Mint) or `-setup.exe` (Windows). Open it, scan its code with the phone, and:
- browse recent files newest first, filtered by app (left) and type (top), with thumbnails;
- click a file to download it, or tick several and press **Download**; files land in `Downloads/Forklog` on the PC;
- drop files anywhere on the window to send them to `Download/Forklog` on the phone.

**Seeing the phone screen:** in the PC app, open **Screen**. The phone shows a notification: tap it, then **Start** in Android's dialog (Android asks every time). The screen streams live at up to 1280 px, 30 fps, from the phone's hardware H.264 encoder through the same encrypted channel. The PC decodes each frame as it arrives with WebCodecs (or, where that's missing, plays it with Media Source Extensions, which lags more); the label under the screen says which. Apps that block capture (banking, passwords, paid video) are black, and Forklog doesn't try to get around that. Fedora needs an H.264 decoder for WebKitGTK: `sudo dnf install gstreamer1-plugin-openh264 gstreamer1-plugins-bad-free` (the app says so if it's missing).

**Controlling the phone:** on the phone, turn on **Forklog control** in Settings → Accessibility (Android 13+ may call it a restricted setting for apps installed from a file: App info → ⋮ → *Allow restricted settings* first; the phone app links both). Then, while the screen is shared: click = tap, hold = long press, drag = swipe, mouse wheel = scroll, right-click or Esc = Back, plus Back/Home/Recents/Notifications buttons. Click a text field on the phone and type on the PC keyboard: Forklog sets the field's text directly (Unicode), so Turkish letters, emoji and paste work; a few fields (some web pages, games, banking apps) refuse it. Control only works while the screen is shared, so you always see what it does, and the service reads nothing on the screen.

**Updating the phone app from the PC:** on the phone, tap **Allow updates from the PC** once. Then in the PC app, **Update phone app…** → pick the new `Forklog-….apk`; the phone asks *Install?* and replaces itself (the connection drops, scan again). It only accepts Forklog signed with the same key, so the PC can't install anything else.

The PC listens on port 47100 (a fresh key and QR every time). Fedora's firewall may need `sudo firewall-cmd --permanent --add-port=47100/tcp && sudo firewall-cmd --reload`; Windows asks once.

Develop: `cd desktop && npm ci && npx tauri dev` (Fedora needs `sudo dnf install webkit2gtk4.1-devel libappindicator-gtk3-devel librsvg2-devel`).

## Testing the phone without the PC app
```sh
pip install --user cryptography qrcode
sudo firewall-cmd --add-port=47100/tcp      # Fedora, until reboot
python3 tools/fake_pc.py --upload some.pdf
```
Scan the code in the terminal with the phone app. It lists the sources and the 10 newest files, downloads the newest into `forklog-downloads/`, and uploads the file.

## Builds
A commit whose message contains `Build: apk`, `Build: desktop` or `Build: both` builds that part in GitHub Actions and publishes it under Releases (version `0.2.<run>`, one release per run). The protocol tests run first on both sides.

The release key lives only in GitHub secrets. To create it once on your PC:
```sh
keytool -genkeypair -v -keystore forklog.keystore -alias forklog -keyalg RSA -keysize 4096 -validity 10000
gh secret set FORKLOG_KEYSTORE_B64 < <(base64 -w0 forklog.keystore)
gh secret set FORKLOG_KEY_ALIAS --body forklog
gh secret set FORKLOG_KEYSTORE_PASSWORD     # prompts for it
```
Keep `forklog.keystore` somewhere safe and out of the repo (`.gitignore` blocks it). Without the secrets, builds use a throwaway key and won't update an earlier install.
