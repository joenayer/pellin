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

#[test]
fn wav_rejects_malformed_chunks_duplicates_trailing_bytes_and_non_regular_paths() {
    // chunk_len == u32::MAX must return Truncated without overflowing.
    let mut overflow = encode_pcm16_mono_wav(SAMPLE_RATE, &[1, 2]);
    overflow[40..44].copy_from_slice(&u32::MAX.to_le_bytes());
    assert!(matches!(
        parse_pcm16_mono_wav(&overflow),
        Err(WavError::Truncated(_))
    ));

    // fmt shorter than 16 bytes
    let mut short_fmt = Vec::new();
    short_fmt.extend_from_slice(
        b"RIFF\x14\x00\x00\x00WAVEfmt \x08\x00\x00\x00\x01\x00\x01\x00\x80\x3e\x00\x00",
    );
    assert!(matches!(
        parse_pcm16_mono_wav(&short_fmt),
        Err(WavError::InvalidHeader(_))
    ));

    // sample_rate == 0
    let zero_rate = encode_pcm16_mono_wav(0, &[1, 2]);
    assert!(matches!(
        parse_pcm16_mono_wav(&zero_rate),
        Err(WavError::InvalidHeader(_))
    ));

    // bits_per_sample != 16 (e.g. 24-bit)
    let mut bit24 = encode_pcm16_mono_wav(SAMPLE_RATE, &[1, 2]);
    bit24[34..36].copy_from_slice(&24u16.to_le_bytes());
    assert!(matches!(
        parse_pcm16_mono_wav(&bit24),
        Err(WavError::UnsupportedFormat(_))
    ));

    // bad block_align (4 instead of 2)
    let mut bad_align = encode_pcm16_mono_wav(SAMPLE_RATE, &[1, 2]);
    bad_align[32..34].copy_from_slice(&4u16.to_le_bytes());
    assert!(matches!(
        parse_pcm16_mono_wav(&bad_align),
        Err(WavError::InvalidHeader(_))
    ));

    // bad byte_rate
    let mut bad_rate = encode_pcm16_mono_wav(SAMPLE_RATE, &[1, 2]);
    bad_rate[28..32].copy_from_slice(&999u32.to_le_bytes());
    assert!(matches!(
        parse_pcm16_mono_wav(&bad_rate),
        Err(WavError::InvalidHeader(_))
    ));

    // missing data chunk (only fmt)
    let only_fmt = encode_pcm16_mono_wav(SAMPLE_RATE, &[1, 2])[..36].to_vec();
    assert!(matches!(
        parse_pcm16_mono_wav(&only_fmt),
        Err(WavError::InvalidHeader(_))
    ));

    // odd byte count in data chunk
    let mut odd_data = encode_pcm16_mono_wav(SAMPLE_RATE, &[1, 2]);
    odd_data[40..44].copy_from_slice(&3u32.to_le_bytes());
    odd_data.truncate(47);
    assert!(matches!(
        parse_pcm16_mono_wav(&odd_data),
        Err(WavError::Truncated(_))
    ));

    // duplicate data chunk
    let base = encode_pcm16_mono_wav(SAMPLE_RATE, &[1, 2]);
    let mut dup_data = base.clone();
    dup_data.extend_from_slice(&base[36..]);
    assert!(matches!(
        parse_pcm16_mono_wav(&dup_data),
        Err(WavError::InvalidHeader(_))
    ));

    // duplicate fmt chunk
    let mut dup_fmt = Vec::new();
    dup_fmt.extend_from_slice(&base[..36]);
    dup_fmt.extend_from_slice(&base[12..36]);
    dup_fmt.extend_from_slice(&base[36..]);
    assert!(matches!(
        parse_pcm16_mono_wav(&dup_fmt),
        Err(WavError::InvalidHeader(_))
    ));

    // trailing 3-byte garbage after final chunk
    let mut trailing = base.clone();
    trailing.extend_from_slice(b"xyz");
    assert!(matches!(
        parse_pcm16_mono_wav(&trailing),
        Err(WavError::Truncated(_))
    ));

    // directory passed to read_pcm16_mono_wav must be rejected as non-regular file
    let dir = temp_dir("dir-as-wav");
    assert!(matches!(
        read_pcm16_mono_wav(&dir),
        Err(WavError::InvalidHeader(_))
    ));
    let _ = std::fs::remove_dir_all(&dir);
}
