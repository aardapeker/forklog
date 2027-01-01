//! Dev tool: turns a raw H.264 file into the screen messages the desktop UI receives
//! ([u32 BE length][kind][body] each), to test the player without a phone.
//! cargo run -p forklog-core --example screen_dump -- in.h264 out.bin WIDTH HEIGHT [raw]

use forklog_core::mp4::{split_nals, Annexb, Muxer, Out, RawOut};

fn main() {
    let a: Vec<String> = std::env::args().collect();
    let data = std::fs::read(&a[1]).expect("input");
    let (w, h): (u16, u16) = (a[3].parse().unwrap(), a[4].parse().unwrap());
    let mut units: Vec<Vec<u8>> = Vec::new();
    for nal in split_nals(&data) {
        if nal[0] & 0x1f == 9 || units.is_empty() {
            units.push(Vec::new());
        }
        let u = units.last_mut().unwrap();
        u.extend([0, 0, 0, 1]);
        u.extend_from_slice(nal);
    }
    let raw = a.get(5).map(|x| x == "raw").unwrap_or(false);
    let mut m = Muxer::new(w, h);
    let mut r = Annexb::default();
    let mut out = Vec::new();
    let mut put = |msg: Vec<u8>| {
        out.extend((msg.len() as u32).to_be_bytes());
        out.extend(msg);
    };
    put(vec![4]); // "asking"
    for (i, u) in units.iter().enumerate() {
        let pts = i as u64 * 33_333;
        if raw {
            for o in r.push(u, false) {
                put(match o {
                    RawOut::Config { codec, description } => {
                        let head = format!(r#"{{"codec":"{codec}","width":{w},"height":{h}}}"#);
                        [&[5u8][..], head.as_bytes(), &b"\n"[..], &description[..]].concat()
                    }
                    RawOut::Frame { key, data } => [&[6u8, key as u8][..], &pts.to_be_bytes()[..], &data[..]].concat(),
                });
            }
            continue;
        }
        for o in m.push(u, false, pts) {
            put(match o {
                Out::Init { codec, data } => {
                    let head = format!(r#"{{"codec":"{codec}","width":{w},"height":{h}}}"#);
                    [&[1u8][..], head.as_bytes(), &b"\n"[..], &data[..]].concat()
                }
                Out::Segment(s) => [&[2u8][..], &s[..]].concat(),
            });
        }
    }
    std::fs::write(&a[2], out).expect("output");
}
