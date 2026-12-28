//! Diagnostic instrument (twin seat, Nov 8, 2026): decode one WAV with a
//! caller-supplied hotwords file, hotwords score and max_active_paths, using
//! the same sherpa configuration shape as `Recognizer::load_with_bias`.
//! Built to bisect why Joel's full 90-word dictionary list garbles decoding
//! on the desktop while the greedy path is clean.
//!
//! Args: <models_root> <wav> <hotwords_file|NONE> <score> <max_active_paths>

use sherpa_onnx::{OfflineRecognizer, OfflineRecognizerConfig, OfflineTransducerModelConfig};
use std::path::Path;

fn read_wav_i16(path: &Path) -> Vec<i16> {
    let data = std::fs::read(path).expect("read wav");
    // Minimal RIFF parse: find the data chunk (our corpus files are plain
    // 16 kHz mono s16 WAVs written by hound).
    let mut off = 12usize;
    while off + 8 <= data.len() {
        let id = &data[off..off + 4];
        let size = u32::from_le_bytes([data[off + 4], data[off + 5], data[off + 6], data[off + 7]])
            as usize;
        if id == b"data" {
            let start = off + 8;
            let end = (start + size).min(data.len());
            return data[start..end]
                .chunks_exact(2)
                .map(|c| i16::from_le_bytes([c[0], c[1]]))
                .collect();
        }
        off += 8 + size + (size % 2);
    }
    panic!("no data chunk");
}

fn main() {
    let args: Vec<String> = std::env::args().collect();
    let models_root = Path::new(&args[1]);
    let wav = Path::new(&args[2]);
    let hotwords = &args[3];
    let score: f32 = args[4].parse().expect("score");
    let paths: i32 = args[5].parse().expect("paths");

    let root = models_root.join("parakeet-v2-int8");
    let mut config = OfflineRecognizerConfig::default();
    config.model_config.transducer = OfflineTransducerModelConfig {
        encoder: Some(
            root.join("encoder.int8.onnx")
                .to_string_lossy()
                .into_owned(),
        ),
        decoder: Some(
            root.join("decoder.int8.onnx")
                .to_string_lossy()
                .into_owned(),
        ),
        joiner: Some(root.join("joiner.int8.onnx").to_string_lossy().into_owned()),
    };
    config.model_config.tokens = Some(root.join("tokens.txt").to_string_lossy().into_owned());
    config.model_config.num_threads = 8;
    config.model_config.provider = Some("cpu".into());
    config.model_config.model_type = Some("nemo_transducer".into());
    if hotwords != "NONE" {
        config.decoding_method = Some("modified_beam_search".into());
        config.max_active_paths = paths;
        config.hotwords_file = Some(hotwords.to_string());
        config.hotwords_score = score;
    } else {
        config.decoding_method = Some("greedy_search".into());
    }
    let rec = OfflineRecognizer::create(&config).expect("recognizer create");
    if args.len() > 6 && args[6] == "warmup" {
        let silence = vec![0.0f32; 16000];
        let s0 = rec.create_stream();
        s0.accept_waveform(16000, &silence);
        rec.decode(&s0);
    }
    let samples16 = read_wav_i16(wav);
    let samples: Vec<f32> = samples16.iter().map(|&s| s as f32 / 32768.0).collect();
    let stream = rec.create_stream();
    stream.accept_waveform(16000, &samples);
    rec.decode(&stream);
    let text = stream
        .get_result()
        .map(|r| r.text.trim().to_string())
        .unwrap_or_default();
    println!("TEXT: {text}");
}
