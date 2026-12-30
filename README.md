# Forklog

Use your Android phone from your PC over your own Wi-Fi. No accounts, no cloud.

- `android/`: the phone app (Kotlin, Android 11+). It never listens on the network: it scans the PC's QR code and connects out.
- `desktop/`: the PC app (Tauri, Linux + Windows). Coming next; until then `tools/fake_pc.py` plays the PC.
- `PROTOCOL.md`: how the two talk, with test vectors both sides check.

## Phases
1. **Files** (now): recent photos, videos, audio and documents from every app's shared folders, with thumbnails, filters by app and type, downloads, and uploads into `Download/Forklog/`.
2. **Screen**: the live phone screen on the PC (MediaProjection + hardware H.264). Apps that block capture stay black.
3. **Control**: tap, scroll, Back, Home and typing (Turkish letters too) through an Accessibility Service you turn on yourself.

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

## Testing phase 1 without the desktop app
```sh
pip install --user cryptography qrcode
sudo firewall-cmd --add-port=47100/tcp      # Fedora, until reboot
python3 tools/fake_pc.py --upload some.pdf
```
Scan the code in the terminal with the phone app. It lists the sources and the 10 newest files, downloads the newest into `forklog-downloads/`, and uploads the file.

## Builds
A commit whose message contains `Build: apk` builds a signed APK in GitHub Actions and publishes it under Releases (version `0.1.<run>`). The protocol unit tests run first.

The release key lives only in GitHub secrets. To create it once on your PC:
```sh
keytool -genkeypair -v -keystore forklog.keystore -alias forklog -keyalg RSA -keysize 4096 -validity 10000
gh secret set FORKLOG_KEYSTORE_B64 < <(base64 -w0 forklog.keystore)
gh secret set FORKLOG_KEY_ALIAS --body forklog
gh secret set FORKLOG_KEYSTORE_PASSWORD     # prompts for it
```
Keep `forklog.keystore` somewhere safe and out of the repo (`.gitignore` blocks it). Without the secrets, builds use a throwaway key and won't update an earlier install.
