use std::io::Cursor;
use std::path::PathBuf;
use std::sync::atomic::{AtomicU64, Ordering};

use pellin_common::take_lifecycle::{TakeStatus, TakeStore};
use pellin_common::worker_ipc::{
    read_frame, write_frame, WorkerRequest, WorkerResponse, MAX_FRAME_BYTES, PROTOCOL_VERSION,
    WORKER_FLAG,
};

static TEST_SEQ: AtomicU64 = AtomicU64::new(1);

fn unique_temp_dir(label: &str) -> PathBuf {
    let seq = TEST_SEQ.fetch_add(1, Ordering::Relaxed);
    let dir = std::env::temp_dir().join(format!("pellin-s2-{label}-{}-{seq}", std::process::id()));
    let _ = std::fs::remove_dir_all(&dir);
    std::fs::create_dir_all(&dir).unwrap();
    dir
}

#[test]
fn worker_ipc_roundtrip_eof_truncated_and_frame_cap() {
    assert_eq!(WORKER_FLAG, "--engine");

    let mut buf = Vec::new();
    let reqs = [
        WorkerRequest::Ping { seq: 7 },
        WorkerRequest::DecodeTake {
            take_id: "take-001".to_string(),
            wav_path: PathBuf::from("/tmp/take-001.wav"),
            model_hint: Some("parakeet-tdt-v2".to_string()),
        },
        WorkerRequest::Shutdown,
    ];
    for req in &reqs {
        write_frame(&mut buf, req).unwrap();
    }

    let mut reader = Cursor::new(buf);
    for expected in &reqs {
        let got: Option<WorkerRequest> = read_frame(&mut reader).unwrap();
        assert_eq!(got.as_ref(), Some(expected));
    }
    let eof: Option<WorkerRequest> = read_frame(&mut reader).unwrap();
    assert!(eof.is_none(), "clean EOF must return Ok(None)");

    // Truncated frame without trailing newline must return UnexpectedEof.
    let mut partial = Cursor::new(b"{\"type\":\"ping\"".to_vec());
    let partial_err = read_frame::<_, WorkerRequest>(&mut partial).unwrap_err();
    assert_eq!(partial_err.kind(), std::io::ErrorKind::UnexpectedEof);

    // Oversized frame must be rejected with InvalidData.
    let oversized = vec![b'a'; MAX_FRAME_BYTES + 16];
    let mut bad_reader = Cursor::new(oversized);
    let err = read_frame::<_, WorkerResponse>(&mut bad_reader).unwrap_err();
    assert_eq!(err.kind(), std::io::ErrorKind::InvalidData);

    // Response round-trip.
    let mut resp_buf = Vec::new();
    let ready = WorkerResponse::Ready {
        protocol_version: PROTOCOL_VERSION,
        pid: 4242,
    };
    write_frame(&mut resp_buf, &ready).unwrap();
    let got_ready: Option<WorkerResponse> = read_frame(&mut Cursor::new(resp_buf)).unwrap();
    assert_eq!(got_ready, Some(ready));
}

#[test]
fn take_lifecycle_persists_audio_atomically_and_recovers_orphans_on_startup() {
    let dir = unique_temp_dir("lifecycle");
    let store = TakeStore::new(&dir).unwrap();

    // Path traversal take_id must be rejected.
    assert!(store.begin_recording("../escape").is_err());
    assert!(store.begin_recording("").is_err());
    assert!(store.begin_recording("a/b").is_err());

    let rec = store.begin_recording("take-100").unwrap();
    assert_eq!(rec.status, TakeStatus::Recording);

    let fake_wav = b"RIFF\x24\x00\x00\x00WAVEfmt 0123456789abcdef0123456789abcdef-pcm";
    let pending = store.commit_audio("take-100", fake_wav).unwrap();
    assert_eq!(pending.status, TakeStatus::PendingDecode);
    assert_eq!(std::fs::read(&pending.wav_path).unwrap(), fake_wav);

    // Also add an interrupted Recording take (no WAV), a Recording take with a surviving
    // valid WAV (>= MIN_WAV_BYTES), a PendingDecode with missing WAV, a header-only 44-byte WAV,
    // and a corrupt JSON file.
    store.begin_recording("take-mid-rec").unwrap();
    let rec_with_wav = store.begin_recording("take-rec-with-wav").unwrap();
    std::fs::write(&rec_with_wav.wav_path, fake_wav).unwrap();
    store.begin_recording("take-missing-wav").unwrap();
    let missing_wav_rec = store.commit_audio("take-missing-wav", fake_wav).unwrap();
    std::fs::remove_file(&missing_wav_rec.wav_path).unwrap();
    store.begin_recording("take-truncated-wav").unwrap();
    let _ = store
        .commit_audio("take-truncated-wav", &[0u8; 44])
        .unwrap();
    std::fs::write(dir.join("corrupt.json"), b"{not valid json").unwrap();

    // Simulate supervisor restart: both take-100 (PendingDecode) and take-rec-with-wav
    // (Recording with valid surviving WAV) recover as Orphaned.
    let recovered = store.recover_orphans_on_startup().unwrap();
    assert_eq!(recovered.len(), 2);
    let recovered_ids: Vec<&str> = recovered.iter().map(|r| r.take_id.as_str()).collect();
    assert!(recovered_ids.contains(&"take-100"));
    assert!(recovered_ids.contains(&"take-rec-with-wav"));
    assert!(recovered.iter().all(|r| r.status == TakeStatus::Orphaned));

    assert_eq!(
        store.load_record("take-mid-rec").unwrap().status,
        TakeStatus::Failed
    );
    assert_eq!(
        store.load_record("take-missing-wav").unwrap().status,
        TakeStatus::Failed
    );
    assert_eq!(
        store.load_record("take-truncated-wav").unwrap().status,
        TakeStatus::Failed
    );

    let orphaned = store.list_orphaned().unwrap();
    assert_eq!(orphaned.len(), 2);

    // Once retried and delivered, take-100 leaves the orphan list.
    let delivered = store
        .mark_delivered(
            "take-100",
            "check shopify".to_string(),
            "check Shopify".to_string(),
        )
        .unwrap();
    assert_eq!(delivered.status, TakeStatus::Delivered);
    assert_eq!(delivered.delivered_text.as_deref(), Some("check Shopify"));
    let remaining = store.list_orphaned().unwrap();
    assert_eq!(remaining.len(), 1);
    assert_eq!(remaining[0].take_id, "take-rec-with-wav");

    let _ = std::fs::remove_dir_all(&dir);
}
