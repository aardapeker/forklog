//! Fragmented MP4 for Media Source Extensions: one init segment, then one moof+mdat per frame.
//! Input is H.264 in Annex-B form (start codes), as Android's MediaCodec writes it.

const TIMESCALE: u32 = 90_000;

pub enum Out {
    /// Must be appended first; `codec` goes into the SourceBuffer's MIME type.
    Init { codec: String, data: Vec<u8> },
    Segment(Vec<u8>),
}

pub struct Muxer {
    width: u16,
    height: u16,
    sps: Option<Vec<u8>>,
    pps: Option<Vec<u8>>,
    started: bool,
    seq: u32,
    first_pts: Option<u64>,
    last_dts: Option<u64>,
}

impl Muxer {
    pub fn new(width: u16, height: u16) -> Self {
        Self { width, height, sps: None, pps: None, started: false, seq: 0, first_pts: None, last_dts: None }
    }

    /// One encoder output buffer: parameter sets and/or one frame. Returns what to append, in order.
    pub fn push(&mut self, annexb: &[u8], key: bool, pts_us: u64) -> Vec<Out> {
        let mut out = Vec::new();
        let mut frame = Vec::new();
        let mut idr = false;
        for nal in split_nals(annexb) {
            match nal[0] & 0x1f {
                7 => {
                    if self.sps.as_deref() != Some(nal) {
                        self.sps = Some(nal.to_vec());
                        self.started = false; // new parameters: a new init segment
                    }
                }
                8 => {
                    if self.pps.as_deref() != Some(nal) {
                        self.pps = Some(nal.to_vec());
                        self.started = false;
                    }
                }
                9 | 6 => {} // access unit delimiter, SEI: not needed
                t => {
                    idr |= t == 5;
                    frame.extend((nal.len() as u32).to_be_bytes());
                    frame.extend_from_slice(nal);
                }
            }
        }
        if frame.is_empty() {
            return out;
        }
        let key = key || idr;
        if !self.started {
            let (Some(sps), Some(pps)) = (&self.sps, &self.pps) else { return out };
            if !key || sps.len() < 4 {
                return out; // wait for a keyframe after the parameters
            }
            out.push(Out::Init {
                codec: codec_of(sps),
                data: init_segment(self.width, self.height, sps, pps),
            });
            self.started = true;
        }
        let first = *self.first_pts.get_or_insert(pts_us);
        let mut dts = pts_us.saturating_sub(first) * TIMESCALE as u64 / 1_000_000;
        if let Some(last) = self.last_dts {
            dts = dts.max(last + 1); // never go backwards
        }
        let duration = self.last_dts.map(|l| (dts - l).clamp(1, TIMESCALE as u64)).unwrap_or(3000) as u32;
        self.last_dts = Some(dts);
        self.seq += 1;
        out.push(Out::Segment(media_segment(self.seq, dts, duration, key, &frame)));
        out
    }
}

/// "avc1.PPCCLL" from an SPS (profile, constraints, level).
fn codec_of(sps: &[u8]) -> String {
    format!("avc1.{:02X}{:02X}{:02X}", sps[1], sps[2], sps[3])
}

/// Frames for WebCodecs, decoded as they arrive (no MP4, no buffering), in AVCC form:
/// a Config with the avcC `description` before the first keyframe (again whenever SPS/PPS change),
/// then length-prefixed NAL units. AVCC + description is what every engine accepts; Annex-B made
/// WebKitGTK's decoder fail.
pub enum RawOut {
    Config { codec: String, description: Vec<u8> },
    Frame { key: bool, data: Vec<u8> },
}

#[derive(Default)]
pub struct Annexb {
    sps: Option<Vec<u8>>,
    pps: Option<Vec<u8>>,
    configured: bool,
}

impl Annexb {
    pub fn push(&mut self, annexb: &[u8], key: bool) -> Vec<RawOut> {
        let mut out = Vec::new();
        let mut frame = Vec::new();
        let mut idr = false;
        for nal in split_nals(annexb) {
            match nal[0] & 0x1f {
                7 if self.sps.as_deref() != Some(nal) => {
                    self.sps = Some(nal.to_vec());
                    self.configured = false;
                }
                8 if self.pps.as_deref() != Some(nal) => {
                    self.pps = Some(nal.to_vec());
                    self.configured = false;
                }
                7 | 8 | 9 | 6 => {}
                t => {
                    idr |= t == 5;
                    frame.extend((nal.len() as u32).to_be_bytes());
                    frame.extend_from_slice(nal);
                }
            }
        }
        if frame.is_empty() {
            return out;
        }
        let key = key || idr;
        let (Some(sps), Some(pps)) = (&self.sps, &self.pps) else { return out };
        if !self.configured {
            if !key || sps.len() < 4 {
                return out;
            }
            out.push(RawOut::Config { codec: codec_of(sps), description: avcc(sps, pps) });
            self.configured = true;
        }
        out.push(RawOut::Frame { key, data: frame });
        out
    }
}

/// NAL units between Annex-B start codes (00 00 01 or 00 00 00 01).
pub fn split_nals(b: &[u8]) -> Vec<&[u8]> {
    let mut starts = Vec::new(); // (start code begins, NAL begins)
    let mut i = 0;
    while i + 3 <= b.len() {
        if b[i] == 0 && b[i + 1] == 0 && b[i + 2] == 1 {
            starts.push((if i > 0 && b[i - 1] == 0 { i - 1 } else { i }, i + 3));
            i += 3;
        } else {
            i += 1;
        }
    }
    if starts.is_empty() {
        return if b.is_empty() { vec![] } else { vec![b] };
    }
    let mut nals = Vec::with_capacity(starts.len());
    for (k, &(_, s)) in starts.iter().enumerate() {
        let e = starts.get(k + 1).map(|x| x.0).unwrap_or(b.len());
        if e > s {
            nals.push(&b[s..e]);
        }
    }
    nals
}

fn bx(kind: &[u8; 4], payload: &[u8]) -> Vec<u8> {
    let mut v = Vec::with_capacity(8 + payload.len());
    v.extend(((8 + payload.len()) as u32).to_be_bytes());
    v.extend(kind);
    v.extend(payload);
    v
}

fn full(kind: &[u8; 4], version: u8, flags: u32, payload: &[u8]) -> Vec<u8> {
    let mut p = vec![version];
    p.extend(&flags.to_be_bytes()[1..]);
    p.extend(payload);
    bx(kind, &p)
}

fn cat(parts: &[&[u8]]) -> Vec<u8> {
    parts.concat()
}

const MATRIX: [u32; 9] = [0x0001_0000, 0, 0, 0, 0x0001_0000, 0, 0, 0, 0x4000_0000];

fn matrix() -> Vec<u8> {
    MATRIX.iter().flat_map(|m| m.to_be_bytes()).collect()
}

/// The AVCDecoderConfigurationRecord: profile, level, 4-byte lengths, one SPS, one PPS.
fn avcc(sps: &[u8], pps: &[u8]) -> Vec<u8> {
    let mut v = vec![1, sps[1], sps[2], sps[3], 0xff, 0xe1];
    v.extend((sps.len() as u16).to_be_bytes());
    v.extend(sps);
    v.push(1);
    v.extend((pps.len() as u16).to_be_bytes());
    v.extend(pps);
    v
}

fn init_segment(w: u16, h: u16, sps: &[u8], pps: &[u8]) -> Vec<u8> {
    let ftyp = bx(b"ftyp", &cat(&[b"isom", &0x200u32.to_be_bytes(), b"isom", b"iso6", b"avc1", b"mp41"]));

    let mvhd = full(
        b"mvhd",
        0,
        0,
        &cat(&[
            &[0u8; 8],                    // creation, modification
            &1000u32.to_be_bytes(),       // timescale
            &0u32.to_be_bytes(),          // duration
            &0x0001_0000u32.to_be_bytes(), // rate 1.0
            &0x0100u16.to_be_bytes(),     // volume
            &[0u8; 10],
            &matrix(),
            &[0u8; 24],
            &2u32.to_be_bytes(), // next track id
        ]),
    );

    let tkhd = full(
        b"tkhd",
        0,
        3, // enabled, in movie
        &cat(&[
            &[0u8; 8],
            &1u32.to_be_bytes(), // track id
            &[0u8; 4],
            &0u32.to_be_bytes(), // duration
            &[0u8; 8],
            &[0u8; 8], // layer, alternate group, volume, reserved
            &matrix(),
            &((w as u32) << 16).to_be_bytes(),
            &((h as u32) << 16).to_be_bytes(),
        ]),
    );

    let mdhd = full(b"mdhd", 0, 0, &cat(&[&[0u8; 8], &TIMESCALE.to_be_bytes(), &0u32.to_be_bytes(), &0x55c4u16.to_be_bytes(), &[0u8; 2]]));
    let hdlr = full(b"hdlr", 0, 0, &cat(&[&[0u8; 4], b"vide", &[0u8; 12], b"Forklog screen\0"]));

    let avc1 = bx(
        b"avc1",
        &cat(&[
            &[0u8; 6],
            &1u16.to_be_bytes(), // data reference index
            &[0u8; 16],
            &w.to_be_bytes(),
            &h.to_be_bytes(),
            &0x0048_0000u32.to_be_bytes(),
            &0x0048_0000u32.to_be_bytes(),
            &[0u8; 4],
            &1u16.to_be_bytes(), // frame count
            &[0u8; 32],          // compressor name
            &0x0018u16.to_be_bytes(),
            &0xffffu16.to_be_bytes(),
            &bx(b"avcC", &avcc(sps, pps)),
        ]),
    );
    let stsd = full(b"stsd", 0, 0, &cat(&[&1u32.to_be_bytes(), &avc1]));
    let empty = |k: &[u8; 4]| full(k, 0, 0, &0u32.to_be_bytes());
    let stsz = full(b"stsz", 0, 0, &[0u8; 8]);
    let stbl = bx(b"stbl", &cat(&[&stsd, &empty(b"stts"), &empty(b"stsc"), &stsz, &empty(b"stco")]));
    let vmhd = full(b"vmhd", 0, 1, &[0u8; 8]);
    let dref = full(b"dref", 0, 0, &cat(&[&1u32.to_be_bytes(), &full(b"url ", 0, 1, &[])]));
    let minf = bx(b"minf", &cat(&[&vmhd, &bx(b"dinf", &dref), &stbl]));
    let mdia = bx(b"mdia", &cat(&[&mdhd, &hdlr, &minf]));
    let trak = bx(b"trak", &cat(&[&tkhd, &mdia]));
    let trex = full(b"trex", 0, 0, &cat(&[&1u32.to_be_bytes(), &1u32.to_be_bytes(), &[0u8; 12]]));
    let moov = bx(b"moov", &cat(&[&mvhd, &trak, &bx(b"mvex", &trex)]));
    cat(&[&ftyp, &moov])
}

fn media_segment(seq: u32, dts: u64, duration: u32, key: bool, sample: &[u8]) -> Vec<u8> {
    let flags: u32 = if key { 0x0200_0000 } else { 0x0101_0000 }; // sync / depends on others, non-sync
    let moof = |data_offset: u32| {
        let mfhd = full(b"mfhd", 0, 0, &seq.to_be_bytes());
        let tfhd = full(b"tfhd", 0, 0x02_0000, &1u32.to_be_bytes()); // default-base-is-moof
        let tfdt = full(b"tfdt", 1, 0, &dts.to_be_bytes());
        let trun = full(
            b"trun",
            0,
            0x0001 | 0x0100 | 0x0200 | 0x0400, // data offset, duration, size, flags
            &cat(&[&1u32.to_be_bytes(), &data_offset.to_be_bytes(), &duration.to_be_bytes(), &(sample.len() as u32).to_be_bytes(), &flags.to_be_bytes()]),
        );
        bx(b"moof", &cat(&[&mfhd, &bx(b"traf", &cat(&[&tfhd, &tfdt, &trun]))]))
    };
    let size = moof(0).len() as u32;
    cat(&[&moof(size + 8), &bx(b"mdat", sample)])
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn splits_both_start_codes() {
        let b = [0, 0, 0, 1, 0x67, 1, 2, 0, 0, 1, 0x68, 3, 0, 0, 0, 1, 0x65, 9, 9];
        let n = split_nals(&b);
        assert_eq!(n, vec![&[0x67, 1, 2][..], &[0x68, 3][..], &[0x65, 9, 9][..]]);
    }

    #[test]
    fn raw_frames_carry_parameters_on_keyframes() {
        let mut a = Annexb::default();
        assert!(a.push(&[0, 0, 1, 0x41, 1], false).is_empty());
        assert!(a.push(&[0, 0, 1, 0x67, 0x42, 0xc0, 0x1e, 0, 0, 1, 0x68, 1], false).is_empty());
        let out = a.push(&[0, 0, 1, 0x65, 7], true);
        assert!(matches!(&out[0], RawOut::Config { codec, description } if codec == "avc1.42C01E"
            && description == &[1, 0x42, 0xc0, 0x1e, 0xff, 0xe1, 0, 4, 0x67, 0x42, 0xc0, 0x1e, 1, 0, 2, 0x68, 1]));
        assert!(matches!(&out[1], RawOut::Frame { key: true, data } if data == &[0, 0, 0, 2, 0x65, 7]));
        let out = a.push(&[0, 0, 1, 0x41, 2], false);
        assert!(matches!(&out[0], RawOut::Frame { key: false, data } if data == &[0, 0, 0, 2, 0x41, 2]));
    }

    #[test]
    fn waits_for_parameters_and_keyframe() {
        let mut m = Muxer::new(640, 360);
        assert!(m.push(&[0, 0, 1, 0x41, 1], false, 0).is_empty()); // a P-frame first: nothing
        assert!(m.push(&[0, 0, 1, 0x67, 0x42, 0xc0, 0x1e, 0, 0, 1, 0x68, 1], false, 0).is_empty());
        let out = m.push(&[0, 0, 1, 0x65, 7], true, 33_333);
        assert!(matches!(&out[0], Out::Init { codec, .. } if codec == "avc1.42C01E"));
        assert!(matches!(out[1], Out::Segment(_)));
    }
}
