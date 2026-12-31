//! Muxes a real x264 stream and checks that ffprobe decodes every frame (skipped without ffmpeg).

use forklog_core::mp4::{split_nals, Muxer, Out};
use std::process::Command;

#[test]
fn real_h264_decodes() {
    if Command::new("ffmpeg").arg("-version").output().is_err() {
        eprintln!("ffmpeg not found: skipped");
        return;
    }
    let dir = tempfile::tempdir().unwrap();
    let raw = dir.path().join("in.h264");
    // 60 frames like a phone encoder: Annex-B, one access unit delimiter per frame
    let ok = Command::new("ffmpeg")
        .args(["-v", "error", "-f", "lavfi", "-i", "testsrc=size=576x1280:rate=30", "-frames:v", "60", "-c:v", "libx264", "-g", "30", "-bf", "0", "-x264-params", "aud=1", "-f", "h264"])
        .arg(&raw)
        .status()
        .unwrap()
        .success();
    assert!(ok);
    let data = std::fs::read(&raw).unwrap();

    // cut into access units at each AUD, like separate MediaCodec output buffers
    let nals = split_nals(&data);
    let mut units: Vec<Vec<u8>> = Vec::new();
    for nal in nals {
        if nal[0] & 0x1f == 9 || units.is_empty() {
            units.push(Vec::new());
        }
        let u = units.last_mut().unwrap();
        u.extend([0, 0, 0, 1]);
        u.extend_from_slice(nal);
    }

    let mut m = Muxer::new(576, 1280);
    let mut file = Vec::new();
    let mut inits = 0;
    for (i, u) in units.iter().enumerate() {
        for o in m.push(u, false, i as u64 * 33_333) {
            match o {
                Out::Init { codec, data } => {
                    assert!(codec.starts_with("avc1."));
                    inits += 1;
                    file.extend(data);
                }
                Out::Segment(s) => file.extend(s),
            }
        }
    }
    assert_eq!(inits, 1);
    let mp4 = dir.path().join("out.mp4");
    std::fs::write(&mp4, &file).unwrap();
    let probe = Command::new("ffprobe")
        .args(["-v", "error", "-count_frames", "-select_streams", "v:0", "-show_entries", "stream=nb_read_frames,width,height,codec_name", "-of", "csv=p=0"])
        .arg(&mp4)
        .output()
        .unwrap();
    let text = String::from_utf8_lossy(&probe.stdout);
    assert!(probe.status.success(), "ffprobe failed: {}", String::from_utf8_lossy(&probe.stderr));
    assert_eq!(text.trim(), "h264,576,1280,60", "ffprobe said: {text}");
}
