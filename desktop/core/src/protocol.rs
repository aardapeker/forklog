//! The channel of PROTOCOL.md: key derivation, AES-256-GCM frames and their encoding.

use aes_gcm::{
    aead::{Aead, KeyInit},
    Aes256Gcm, Nonce,
};
use base64::{engine::general_purpose::URL_SAFE_NO_PAD, Engine};
use hmac::{Hmac, Mac};
use serde_json::Value;
use sha2::Sha256;
use std::io;
use tokio::io::{AsyncRead, AsyncReadExt, AsyncWrite, AsyncWriteExt};

pub type Result<T> = std::result::Result<T, String>;

pub const MAGIC: &[u8; 4] = b"FKL1";
pub const MAX_FRAME: usize = 1024 * 1024 + 64;
pub const MAX_CHUNK: usize = 256 * 1024;

fn hmac(key: &[u8], msg: &[u8]) -> [u8; 32] {
    let mut m = <Hmac<Sha256> as Mac>::new_from_slice(key).expect("HMAC takes any key length");
    m.update(msg);
    m.finalize().into_bytes().into()
}

/// (phone→PC, PC→phone)
pub fn derive(k: &[u8], salt_phone: &[u8], salt_pc: &[u8]) -> ([u8; 32], [u8; 32]) {
    let prk = hmac(&[salt_phone, salt_pc].concat(), k);
    (hmac(&prk, b"forklog1 phone->pc\x01"), hmac(&prk, b"forklog1 pc->phone\x01"))
}

fn nonce(counter: u64) -> [u8; 12] {
    let mut n = [0u8; 12];
    n[4..].copy_from_slice(&counter.to_be_bytes());
    n
}

/// Seals one direction's frames, counting nonces from 0.
pub struct Sealer {
    cipher: Aes256Gcm,
    counter: u64,
}

impl Sealer {
    pub fn new(key: &[u8; 32]) -> Self {
        Self { cipher: Aes256Gcm::new_from_slice(key).expect("32-byte key"), counter: 0 }
    }

    pub fn seal(&mut self, plain: &[u8]) -> Vec<u8> {
        let n = nonce(self.counter);
        self.counter += 1;
        self.cipher.encrypt(Nonce::from_slice(&n), plain).expect("AES-GCM encryption can't fail")
    }
}

/// Opens the other direction's frames; any tampering or reordering fails.
pub struct Opener {
    cipher: Aes256Gcm,
    counter: u64,
}

impl Opener {
    pub fn new(key: &[u8; 32]) -> Self {
        Self { cipher: Aes256Gcm::new_from_slice(key).expect("32-byte key"), counter: 0 }
    }

    pub fn open(&mut self, sealed: &[u8]) -> Result<Vec<u8>> {
        let n = nonce(self.counter);
        self.counter += 1;
        self.cipher.decrypt(Nonce::from_slice(&n), sealed).map_err(|_| "wrong or old code".to_string())
    }
}

#[derive(Debug)]
pub enum Frame {
    Json(Value),
    Chunk(u32, Vec<u8>),
}

pub fn json_plain(v: &Value) -> Vec<u8> {
    let mut b = vec![0u8];
    b.extend(serde_json::to_vec(v).expect("JSON values serialize"));
    b
}

pub fn chunk_plain(id: u32, data: &[u8]) -> Vec<u8> {
    let mut b = Vec::with_capacity(5 + data.len());
    b.push(1);
    b.extend(id.to_be_bytes());
    b.extend_from_slice(data);
    b
}

pub fn decode(plain: &[u8]) -> Result<Frame> {
    match plain.first() {
        Some(0) => serde_json::from_slice(&plain[1..]).map(Frame::Json).map_err(|e| e.to_string()),
        Some(1) if plain.len() >= 5 => {
            Ok(Frame::Chunk(u32::from_be_bytes(plain[1..5].try_into().unwrap()), plain[5..].to_vec()))
        }
        _ => Err("bad frame".into()),
    }
}

pub async fn write_frame<W: AsyncWrite + Unpin>(w: &mut W, sealed: &[u8]) -> io::Result<()> {
    w.write_all(&(sealed.len() as u32).to_be_bytes()).await?;
    w.write_all(sealed).await?;
    w.flush().await
}

pub async fn read_frame<R: AsyncRead + Unpin>(r: &mut R) -> io::Result<Vec<u8>> {
    let len = r.read_u32().await? as usize;
    if !(17..=MAX_FRAME).contains(&len) {
        return Err(io::Error::new(io::ErrorKind::InvalidData, "bad frame length"));
    }
    let mut b = vec![0u8; len];
    r.read_exact(&mut b).await?;
    Ok(b)
}

/// What the QR code says.
pub fn pairing_uri(host: &str, port: u16, k: &[u8; 32], pc_name: &str) -> String {
    format!("forklog1://{host}:{port}?k={}&n={}", URL_SAFE_NO_PAD.encode(k), urlencoding::encode(pc_name))
}

#[cfg(test)]
mod tests {
    use super::*;

    fn hex(s: &str) -> Vec<u8> {
        (0..s.len()).step_by(2).map(|i| u8::from_str_radix(&s[i..i + 2], 16).unwrap()).collect()
    }
    fn to_hex(b: &[u8]) -> String {
        b.iter().map(|x| format!("{x:02x}")).collect()
    }

    const K: [u8; 32] = {
        let mut k = [0u8; 32];
        let mut i = 0;
        while i < 32 {
            k[i] = i as u8;
            i += 1;
        }
        k
    };

    fn keys() -> ([u8; 32], [u8; 32]) {
        let sp: Vec<u8> = (0..16).map(|i| 0xA0 + i).collect();
        let sc: Vec<u8> = (0..16).map(|i| 0xC0 + i).collect();
        derive(&K, &sp, &sc)
    }

    /// The test vectors in PROTOCOL.md (the phone's unit test checks the same ones).
    #[test]
    fn vectors() {
        let (p2c, c2p) = keys();
        assert_eq!(to_hex(&p2c), "88e47737c6b6517131a2e7e34e6f3912b2f7cd0281d17946b28b90a0047856a5");
        assert_eq!(to_hex(&c2p), "e1998c0a56be98c4cb8fdf0b519e31a2518b10c74881d076117202c1cc5fe4dd");

        let mut seal_c2p = Sealer::new(&c2p);
        let welcome = seal_c2p.seal(&json_plain(&serde_json::json!({"t": "welcome", "v": 1})));
        assert_eq!(to_hex(&welcome), "ae375273cd203b58bbf83bbbc657b43835926593c23541d6e3281eaf6297b5458eb76d2ee3c9");

        let mut open_p2c = Opener::new(&p2c);
        let hello = open_p2c
            .open(&hex("958669c7018de725338dc232ba4f6bf585d8e569600b4d4d8f0cbaca782f8b24e5e0a0b62d66d962d2eacdd7f75465fdd4d54f85"))
            .unwrap();
        assert_eq!(&hello[1..], br#"{"t":"hello","v":1,"device":"Test"}"#);
        let chunk = open_p2c.open(&hex("e194ebb6ab34a11b759736887448ca8ee672878d6788541c")).unwrap();
        assert!(matches!(decode(&chunk).unwrap(), Frame::Chunk(7, d) if d == b"abc"));
    }

    #[test]
    fn wrong_counter_fails() {
        let (p2c, _) = keys();
        let mut o = Opener::new(&p2c);
        assert!(o.open(&hex("e194ebb6ab34a11b759736887448ca8ee672878d6788541c")).is_err());
    }

    #[test]
    fn uri() {
        let u = pairing_uri("192.168.1.20", 47100, &K, "My PC");
        assert_eq!(u, "forklog1://192.168.1.20:47100?k=AAECAwQFBgcICQoLDA0ODxAREhMUFRYXGBkaGxwdHh8&n=My%20PC");
    }
}
