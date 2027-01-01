# Forklog protocol v1

The PC app (desktop) listens; the phone connects. The phone never opens a port.

## Pairing
The desktop shows a QR code with a fresh key every time it starts listening:

```
forklog1://<ipv4>:<port>?k=<base64url, 32 bytes, no padding>&n=<url-encoded PC name>
```

The phone accepts only private IPv4 addresses (10/8, 172.16/12, 192.168/16) in the same subnet as its Wi-Fi.

## Handshake (clear text, 20 bytes each way)
1. Phone → PC: `FKL1` + 16 random bytes (`salt_phone`)
2. PC → phone: `FKL1` + 16 random bytes (`salt_pc`)

Keys (HKDF-SHA256, one block):
```
prk = HMAC-SHA256(key = salt_phone || salt_pc, msg = k)
p2c = HMAC-SHA256(prk, "forklog1 phone->pc" || 0x01)   // phone → PC
c2p = HMAC-SHA256(prk, "forklog1 pc->phone" || 0x01)   // PC → phone
```

## Frames
`u32 big-endian length` + AES-256-GCM ciphertext (tag included, no AAD).
Nonce = 4 zero bytes + `u64 big-endian counter`. Each direction has its own key and counter, starting at 0.
Max ciphertext length: 1 MiB + 64. A frame that fails to decrypt closes the connection.

Plaintext: first byte is the kind.
- `0x00` JSON message (UTF-8), always has `"t"`.
- `0x01` binary chunk: `u32 big-endian request id` + bytes (max 256 KiB).

The first frame from the phone must be `{"t":"hello","v":1,"device":"…","app":"<Forklog version>"}`; the PC answers `{"t":"welcome","v":1}` within 10 s. Either side closes on anything else. That exchange proves both sides know `k`.

## Messages (the PC asks, the phone answers; `id` is chosen by the PC)
| PC → phone | Phone → PC |
|---|---|
| `{"t":"sources","id"}` | `{"t":"sources","id","sources":[{"key","label","count"}]}` |
| `{"t":"list","id","source"?,"type"?,"after"?,"limit"?}` | `{"t":"list","id","items":[Item],"next"?}` |
| `{"t":"thumb","id","file","size"?}` | binary chunks, then `{"t":"done","id","mime":"image/jpeg"}` |
| `{"t":"get","id","file"}` | `{"t":"meta","id","name","size","mime"}`, chunks, `{"t":"done","id"}` |
| `{"t":"put","id","name","size"}`, then chunks with that id, then `{"t":"end","id"}` | `{"t":"saved","id","name"}` |
| `{"t":"install","id","size"}`, then chunks with that id, then `{"t":"end","id"}` | `{"t":"installing","id"}` (Android then asks the user) |
| `{"t":"screen","id","on":true}` | `{"t":"screen","id","state":"asking"}`, after the user's OK `{"t":"screen","id","state":"on","w","h"}`, then one chunk per encoder buffer, until `{"t":"done","id","reason"}` |
| `{"t":"screen","id","on":false}` or `cancel` | (sharing stops) |
| `{"t":"input","id","a",…}` | `{"t":"ok","id"}` |
| `{"t":"cancel","id"}` | (nothing; the request stops) |
| `{"t":"pong"}` | `{"t":"ping"}` every 30 s |
| | `{"t":"error","id","code","msg"}` for any failed request |
| | `{"t":"bye","reason"}` before the phone closes |

- `type`: `image`, `video`, `audio`, `doc` (omitted = all).
- `source`: a `key` from `sources` (omitted = all).
- `limit`: 1–200, default 100. `next` is an opaque string; pass it back as `after` for the next page.
- `Item`: `{"id","name","size","mime","type","date" (ms),"source","w"?,"h"?}`. `id` is an opaque string: the phone never takes a path.
- `thumb` `size`: 64–512, default 256. `code` `none` = no thumbnail for this file (show an icon).
- `install` updates Forklog itself: the phone streams it into an Android PackageInstaller session locked to its own package name (Android also checks the signing key), and fails with `needs_permission` until the user allows updates from the PC.
- The phone's socket send buffer is kept small (256 KiB) so slow Wi-Fi drops frames instead of adding delay.
- Screen chunks: `[flags: 1 = codec config, 2 = keyframe][presentation time µs, u64 BE][H.264 Annex-B]`, up to 1 MiB. Android asks the user every time (MediaProjection); apps that block capture are black. Error code `denied` when the user says no.
- `input` (phase 3), only while the screen is shared: `a` is `tap`/`long` (`x`,`y`), `swipe` (`x`,`y`,`x2`,`y2`,`ms`), `scroll` (`x`,`y`,`dy` ±1), `key` (`k`: `back`, `home`, `recents`, `notifications`, `enter`, `backspace`) or `text` (`s`). Points are 0..1 of the video; the phone undoes the letterbox when it's rotated. Typing sets the focused field's text (Unicode), it doesn't fake key presses. Error codes `no_screen`, `needs_accessibility` (the user must turn on Forklog control), `no_field`.
- Uploads land in `Download/Forklog/`. The phone may rename to avoid clashes; `saved.name` is the final name.
- Error codes: `bad_request`, `not_found`, `none`, `too_big`, `no_space`, `io`, `needs_permission`, `denied`, `no_screen`, `needs_accessibility`, `no_field`.

## Phone-side rules
- Only folders under `DCIM/`, `Pictures/`, `Movies/`, `Download/`, `Documents/`, `Android/media/` are exposed; folders whose name starts with `.` or is `Private` are skipped.
- The session ends after 15 minutes without PC requests (pings don't count), when Wi-Fi changes or drops, or after 90 s without any frame from the PC.

## Test vectors
```
k          = 00 01 02 … 1f              (QR: AAECAwQFBgcICQoLDA0ODxAREhMUFRYXGBkaGxwdHh8)
salt_phone = a0 a1 … af
salt_pc    = c0 c1 … cf
p2c        = 88e47737c6b6517131a2e7e34e6f3912b2f7cd0281d17946b28b90a0047856a5
c2p        = e1998c0a56be98c4cb8fdf0b519e31a2518b10c74881d076117202c1cc5fe4dd
p2c #0  seal(00 + {"t":"hello","v":1,"device":"Test"})
        = 958669c7018de725338dc232ba4f6bf585d8e569600b4d4d8f0cbaca782f8b24e5e0a0b62d66d962d2eacdd7f75465fdd4d54f85
c2p #0  seal(00 + {"t":"welcome","v":1})
        = ae375273cd203b58bbf83bbbc657b43835926593c23541d6e3281eaf6297b5458eb76d2ee3c9
p2c #1  seal(01 + 00000007 + "abc")
        = e194ebb6ab34a11b759736887448ca8ee672878d6788541c
```
