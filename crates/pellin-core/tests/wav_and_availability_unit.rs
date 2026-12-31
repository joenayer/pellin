use std::path::PathBuf;
use std::sync::atomic::{AtomicU64, Ordering};

use pellin_core::decode::{list_engine_availability, Engine, SAMPLE_RATE};
use pellin_core::wav::{
    encode_pcm16_mono_wav, parse_pcm16_mono_wav, read_pcm16_mono_wav, WavError,
};

static SEQ: AtomicU64 = AtomicU64::new(1);

fn temp_dir(label: &str) -> PathBuf {
    let id = SEQ.fetch_add(1, Ordering::Relaxed);
    let dir = std::env::temp_dir().join(format!(
        "pellin-core-s9-{label}-{}-{id}",
        std::process::id()
    ));
    let _ = std::fs::remove_dir_all(&dir);
    std::fs::create_dir_all(&dir).unwrap();
    dir
}

#[test]
fn wav_roundtrip_and_non_44_byte_junk_chunk_with_odd_padding() {
    let samples: Vec<i16> = vec![0, 1234, -5678, i16::MAX, i16::MIN, 42];
    let raw = encode_pcm16_mono_wav(SAMPLE_RATE, &samples);
    let parsed = parse_pcm16_mono_wav(&raw).expect("standard 44-byte WAV");
    assert_eq!(parsed.sample_rate, SAMPLE_RATE);
    assert_eq!(parsed.samples, samples);

    // Inject an odd-sized JUNK chunk (3 bytes + 1 pad byte) between fmt and data.
    let mut with_junk = Vec::new();
    with_junk.extend_from_slice(&raw[..36]); // RIFF header + fmt chunk
    with_junk.extend_from_slice(b"JUNK");
    with_junk.extend_from_slice(&3u32.to_le_bytes());
    with_junk.extend_from_slice(b"abc\x00"); // 3 payload bytes + 1 RIFF alignment pad byte
    with_junk.extend_from_slice(&raw[36..]); // data chunk
    let riff_size = (with_junk.len() - 8) as u32;
    with_junk[4..8].copy_from_slice(&riff_size.to_le_bytes());

    let parsed_junk = parse_pcm16_mono_wav(&with_junk).expect("WAV with odd-length JUNK chunk");
    assert_eq!(parsed_junk.sample_rate, SAMPLE_RATE);
    assert_eq!(parsed_junk.samples, samples);
}

#[test]
fn wav_rejects_corrupt_stereo_wrong_format_and_empty_audio() {
    assert!(matches!(
        parse_pcm16_mono_wav(b"not a wav"),
        Err(WavError::InvalidHeader(_))
    ));

    // Stereo (channels = 2) must be rejected.
    let mut stereo = encode_pcm16_mono_wav(SAMPLE_RATE, &[1, 2, 3, 4]);
    stereo[22..24].copy_from_slice(&2u16.to_le_bytes());
    assert!(matches!(
        parse_pcm16_mono_wav(&stereo),
        Err(WavError::UnsupportedFormat(_))
    ));

    // Float PCM (audio_format = 3) must be rejected.
    let mut float_pcm = encode_pcm16_mono_wav(SAMPLE_RATE, &[1, 2]);
    float_pcm[20..22].copy_from_slice(&3u16.to_le_bytes());
    assert!(matches!(
        parse_pcm16_mono_wav(&float_pcm),
        Err(WavError::UnsupportedFormat(_))
    ));

    // Empty sample payload must be rejected.
    let empty = encode_pcm16_mono_wav(SAMPLE_RATE, &[]);
    assert!(matches!(
        parse_pcm16_mono_wav(&empty),
        Err(WavError::EmptyAudio)
    ));

    // Truncated data chunk must be rejected.
    let mut trunc = encode_pcm16_mono_wav(SAMPLE_RATE, &[1, 2, 3, 4]);
    trunc.truncate(trunc.len() - 3);
    assert!(matches!(
        parse_pcm16_mono_wav(&trunc),
        Err(WavError::Truncated(_))
    ));
}

#[test]
fn wav_read_from_disk_roundtrips_cleanly() {
    let dir = temp_dir("wav-disk");
    let path = dir.join("take.wav");
    let samples = vec![100i16, -200, 300, -400];
    std::fs::write(&path, encode_pcm16_mono_wav(SAMPLE_RATE, &samples)).unwrap();

    let parsed = read_pcm16_mono_wav(&path).expect("read wav from disk");
    assert_eq!(parsed.sample_rate, SAMPLE_RATE);
    assert_eq!(parsed.samples, samples);

    let _ = std::fs::remove_dir_all(&dir);
}

#[test]
fn engine_availability_reports_missing_zero_byte_and_installed_packs() {
    let dir = temp_dir("availability");

    // Empty models root: all 3 engines missing all required files.
    let empty = list_engine_availability(&dir);
    assert_eq!(empty.len(), 3);
    assert!(empty.iter().all(|a| !a.installed));

    // Populate Cohere Transcribe 2 Nano files, leaving tokens.txt empty (0 bytes -> still missing).
    let cohere_dir = dir.join(Engine::CohereTranscribe2Nano.model_dir_name());
    std::fs::create_dir_all(&cohere_dir).unwrap();
    std::fs::write(cohere_dir.join("cohere-encoder.int8.onnx"), b"enc").unwrap();
    std::fs::write(cohere_dir.join("cohere-decoder.int8.onnx"), b"dec").unwrap();
    std::fs::write(cohere_dir.join("tokens.txt"), b"").unwrap();

    let partial = Engine::CohereTranscribe2Nano.check_availability(&dir);
    assert!(!partial.installed);
    assert_eq!(partial.missing_files, vec!["tokens.txt"]);

    // Fill tokens.txt with non-empty content -> now installed.
    std::fs::write(cohere_dir.join("tokens.txt"), b"<unk> 0\n").unwrap();
    let ready = Engine::CohereTranscribe2Nano.check_availability(&dir);
    assert!(ready.installed);
    assert!(ready.missing_files.is_empty());

    let _ = std::fs::remove_dir_all(&dir);
}
