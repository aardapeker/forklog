#!/usr/bin/env python3
"""A stand-in for the desktop app, to test the phone app before the Tauri app exists.

    pip install --user cryptography qrcode
    python3 tools/fake_pc.py                 # list sources + newest files, download the newest
    python3 tools/fake_pc.py --upload a.pdf  # also send a file to the phone's Download/Forklog

It prints a QR code in the terminal; scan it with Forklog on the phone. Fedora's firewall may block the port:
    sudo firewall-cmd --add-port=47100/tcp     (until reboot)
"""
import argparse, base64, hashlib, hmac, json, os, secrets, socket, struct, sys, urllib.parse
from cryptography.hazmat.primitives.ciphers.aead import AESGCM

MAGIC = b"FKL1"


def derive(k, salt_phone, salt_pc):
    prk = hmac.new(salt_phone + salt_pc, k, hashlib.sha256).digest()
    return (hmac.new(prk, b"forklog1 phone->pc\x01", hashlib.sha256).digest(),
            hmac.new(prk, b"forklog1 pc->phone\x01", hashlib.sha256).digest())


class Channel:
    """The PC side of PROTOCOL.md."""

    def __init__(self, sock, k):
        self.sock = sock
        hello = self._exact(20)
        if hello[:4] != MAGIC:
            raise IOError("not a Forklog phone")
        salt_pc = secrets.token_bytes(16)
        sock.sendall(MAGIC + salt_pc)
        p2c, c2p = derive(k, hello[4:], salt_pc)
        self.recv_key, self.send_key = AESGCM(p2c), AESGCM(c2p)
        self.recv_n = self.send_n = 0

    def _exact(self, n):
        buf = b""
        while len(buf) < n:
            part = self.sock.recv(n - len(buf))
            if not part:
                raise EOFError("phone closed the connection")
            buf += part
        return buf

    @staticmethod
    def _nonce(n):
        return b"\0\0\0\0" + struct.pack(">Q", n)

    def _send(self, plain):
        sealed = self.send_key.encrypt(self._nonce(self.send_n), plain, None)
        self.send_n += 1
        self.sock.sendall(struct.pack(">I", len(sealed)) + sealed)

    def send(self, **msg):
        self._send(b"\0" + json.dumps(msg).encode())

    def send_chunk(self, rid, data):
        self._send(b"\1" + struct.pack(">I", rid) + data)

    def read(self):
        """('json', dict) or ('chunk', id, bytes). Answers pings itself."""
        while True:
            (length,) = struct.unpack(">I", self._exact(4))
            if not 17 <= length <= 1024 * 1024 + 64:
                raise IOError("bad frame length")
            plain = self.recv_key.decrypt(self._nonce(self.recv_n), self._exact(length), None)
            self.recv_n += 1
            if plain[0] == 0:
                msg = json.loads(plain[1:])
                if msg.get("t") == "ping":
                    self.send(t="pong")
                    continue
                return ("json", msg)
            return ("chunk", struct.unpack(">I", plain[1:5])[0], plain[5:])

    def ask(self, **msg):
        """Send a request and wait for its JSON answer (skipping unrelated frames)."""
        self.send(**msg)
        while True:
            f = self.read()
            if f[0] == "json" and f[1].get("id") == msg["id"]:
                if f[1]["t"] == "error":
                    raise IOError(f"{f[1]['code']}: {f[1].get('msg')}")
                return f[1]


def lan_ip():
    with socket.socket(socket.AF_INET, socket.SOCK_DGRAM) as s:
        s.connect(("192.168.1.1", 9))  # no packet is sent; picks the LAN interface
        return s.getsockname()[0]


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--port", type=int, default=47100)
    ap.add_argument("--host", help="this PC's LAN IP (auto by default)")
    ap.add_argument("--upload", help="a file to send to the phone")
    ap.add_argument("--out", default="forklog-downloads")
    a = ap.parse_args()

    k = secrets.token_bytes(32)
    host = a.host or lan_ip()
    uri = f"forklog1://{host}:{a.port}?k={base64.urlsafe_b64encode(k).rstrip(b'=').decode()}&n={urllib.parse.quote(socket.gethostname()[:40])}"
    try:
        import qrcode
        qr = qrcode.QRCode(border=1)
        qr.add_data(uri)
        qr.print_ascii(invert=True)
    except ImportError:
        print("pip install --user qrcode  (to see the QR code); the code text is:")
        print(uri)
    print(f"Waiting on {host}:{a.port} … scan the code with Forklog on the phone.")

    srv = socket.create_server((host, a.port))
    while True:  # a visitor that isn't a Forklog phone with this code is dropped; keep waiting
        sock, addr = srv.accept()
        sock.settimeout(120)
        try:
            ch = Channel(sock, k)
            kind, hello = ch.read()
            if hello.get("t") == "hello":
                break
        except Exception as e:
            print(f"Dropped {addr[0]}: {type(e).__name__} {e} (old code, or not a Forklog phone)")
        sock.close()
    srv.close()  # one phone per code
    ch.send(t="welcome", v=1)
    print(f"Connected: {hello.get('device')} ({addr[0]})")

    try:
        for s in ch.ask(t="sources", id=1)["sources"]:
            print(f"  {s['label']:<22} {s['count']:>6}  [{s['key']}]")
    except IOError as e:
        print("Sources failed:", e)
    try:
        page = ch.ask(t="list", id=2, limit=10)
    except IOError as e:
        print("List failed:", e)
        page = {"items": []}
    print("Newest files:")
    for it in page["items"]:
        print(f"  {it['type']:<6} {it['size'] / 1e6:8.2f} MB  {it['source']:<18} {it['name']}")

    if page["items"]:
        first = page["items"][0]
        pic = next((it for it in page["items"] if it["type"] in ("image", "video")), first)
        ch.send(t="thumb", id=3, file=pic["id"], size=256)
        thumb = b""
        while True:
            f = ch.read()
            if f[0] == "chunk" and f[1] == 3:
                thumb += f[2]
            elif f[0] == "json" and f[1].get("id") == 3:
                print("Thumbnail:", f"{len(thumb)} bytes" if f[1]["t"] == "done" else f[1])
                break
        os.makedirs(a.out, exist_ok=True)
        meta = ch.ask(t="get", id=4, file=first["id"])
        path = os.path.join(a.out, os.path.basename(meta["name"]) or "file")
        got = 0
        with open(path, "wb") as out:
            while True:
                f = ch.read()
                if f[0] == "chunk" and f[1] == 4:
                    out.write(f[2])
                    got += len(f[2])
                elif f[0] == "json" and f[1].get("id") == 4:
                    break
        print(f"Downloaded {got} bytes → {path}")

    if a.upload:
        size = os.path.getsize(a.upload)
        ch.send(t="put", id=5, name=os.path.basename(a.upload), size=size)
        with open(a.upload, "rb") as f:
            while chunk := f.read(256 * 1024):
                ch.send_chunk(5, chunk)
        saved = ch.ask(t="end", id=5)
        print(f"Uploaded → Download/Forklog/{saved['name']}")

    print("Done. Ctrl+C to disconnect (or tap Stop on the phone).")
    try:
        while True:
            print("phone:", ch.read())
    except (KeyboardInterrupt, EOFError):
        pass


if __name__ == "__main__":
    main()
