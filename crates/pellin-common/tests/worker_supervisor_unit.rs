use std::io::Cursor;
use std::path::PathBuf;
use std::sync::atomic::{AtomicU64, Ordering};

use pellin_common::take_lifecycle::{PruneReport, TakeRetentionPolicy, TakeStatus, TakeStore};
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

#[test]
fn take_store_delete_and_prune_protect_active_and_orphaned_takes() {
    let dir = unique_temp_dir("retention");
    let store = TakeStore::new(&dir).unwrap();

    // Build deterministic WAV payloads of known size (200 bytes each).
    let mut wav_200 = vec![0u8; 200];
    wav_200[0..4].copy_from_slice(b"RIFF");
    wav_200[8..12].copy_from_slice(b"WAVE");

    // 1) Active takes: Recording and PendingDecode must NEVER be deleted or pruned.
    store.begin_recording("take-active-rec").unwrap();
    store.begin_recording("take-active-pending").unwrap();
    store.commit_audio("take-active-pending", &wav_200).unwrap();

    // 2) Orphaned take: must be protected by prune_takes, but allowed on explicit delete_take.
    store.begin_recording("take-orphan-keep").unwrap();
    store.commit_audio("take-orphan-keep", &wav_200).unwrap();
    store
        .mark_orphaned("take-orphan-keep", "worker crashed".to_string())
        .unwrap();

    // 3) Create 3 Delivered takes and 2 Failed takes with strictly ordered timestamps.
    for (id, ts) in [
        ("take-deliv-1", 1_700_000_001_000_u64),
        ("take-deliv-2", 1_700_000_002_000_u64),
        ("take-deliv-3", 1_700_000_003_000_u64),
    ] {
        store.begin_recording(id).unwrap();
        store.commit_audio(id, &wav_200).unwrap();
        store
            .mark_delivered(id, "hello".to_string(), "hello".to_string())
            .unwrap();
        let meta_path = dir.join(format!("{id}.json"));
        let mut val: serde_json::Value =
            serde_json::from_slice(&std::fs::read(&meta_path).unwrap()).unwrap();
        val["created_unix_ms"] = serde_json::json!(ts);
        std::fs::write(&meta_path, serde_json::to_vec_pretty(&val).unwrap()).unwrap();
    }

    for (id, ts) in [
        ("take-fail-1", 1_700_000_001_500_u64),
        ("take-fail-2", 1_700_000_002_500_u64),
    ] {
        store.begin_recording(id).unwrap();
        store.commit_audio(id, &wav_200).unwrap();
        store.mark_failed(id, "decode failed".to_string()).unwrap();
        let meta_path = dir.join(format!("{id}.json"));
        let mut val: serde_json::Value =
            serde_json::from_slice(&std::fs::read(&meta_path).unwrap()).unwrap();
        val["created_unix_ms"] = serde_json::json!(ts);
        std::fs::write(&meta_path, serde_json::to_vec_pretty(&val).unwrap()).unwrap();
    }

    // Active takes cannot be explicitly deleted.
    assert_eq!(
        store.delete_take("take-active-rec").unwrap_err().kind(),
        std::io::ErrorKind::InvalidInput
    );
    assert_eq!(
        store.delete_take("take-active-pending").unwrap_err().kind(),
        std::io::ErrorKind::InvalidInput
    );
    assert_eq!(
        store.delete_take("does-not-exist").unwrap_err().kind(),
        std::io::ErrorKind::NotFound
    );

    // Count-cap prune: keep max 2 delivered and max 1 failed; no byte cap yet.
    let report: PruneReport = store
        .prune_takes(TakeRetentionPolicy {
            max_delivered: 2,
            max_failed: 1,
            max_total_wav_bytes: None,
        })
        .unwrap();
    assert_eq!(report.preserved_orphaned, 1);
    assert_eq!(report.preserved_active, 2);
    assert_eq!(report.deleted_take_ids.len(), 2);
    assert!(report
        .deleted_take_ids
        .contains(&"take-deliv-1".to_string()));
    assert!(report.deleted_take_ids.contains(&"take-fail-1".to_string()));
    assert!(report.reclaimed_bytes >= 400);
    assert!(!dir.join("take-deliv-1.wav").exists());
    assert!(!dir.join("take-deliv-1.json").exists());
    assert!(!dir.join("take-fail-1.wav").exists());

    // Byte-cap prune: remaining WAVs = active-pending(200) + orphan(200) + fail-2(200) + deliv-2(200) + deliv-3(200) = 1000.
    // Cap at 600 bytes -> must evict fail-2 first, then deliv-2 (oldest delivered), leaving deliv-3 + orphan + active-pending (600 bytes).
    let byte_report = store
        .prune_takes(TakeRetentionPolicy {
            max_delivered: 10,
            max_failed: 10,
            max_total_wav_bytes: Some(600),
        })
        .unwrap();
    assert_eq!(
        byte_report.deleted_take_ids,
        vec!["take-fail-2".to_string(), "take-deliv-2".to_string()]
    );
    assert_eq!(byte_report.preserved_orphaned, 1);
    assert_eq!(byte_report.preserved_active, 2);
    assert!(store.load_record("take-deliv-3").is_ok());
    assert!(store.load_record("take-orphan-keep").is_ok());

    // Even a 0-byte cap must NEVER evict Orphaned or Active takes (only evicts remaining deliv-3).
    let zero_cap_report = store
        .prune_takes(TakeRetentionPolicy {
            max_delivered: 10,
            max_failed: 10,
            max_total_wav_bytes: Some(0),
        })
        .unwrap();
    assert_eq!(
        zero_cap_report.deleted_take_ids,
        vec!["take-deliv-3".to_string()]
    );
    assert!(store.load_record("take-orphan-keep").is_ok());
    assert!(store.load_record("take-active-rec").is_ok());
    assert!(store.load_record("take-active-pending").is_ok());

    // Explicit delete_take on an orphaned take succeeds even if its WAV was already removed.
    std::fs::remove_file(dir.join("take-orphan-keep.wav")).unwrap();
    let reclaimed = store.delete_take("take-orphan-keep").unwrap();
    assert!(reclaimed > 0);
    assert!(!dir.join("take-orphan-keep.json").exists());

    // Partial TakeRetentionPolicy JSON inherits defaults via #[serde(default)].
    let partial: TakeRetentionPolicy = serde_json::from_str(r#"{"max_delivered": 12}"#).unwrap();
    assert_eq!(partial.max_delivered, 12);
    assert_eq!(
        partial.max_failed,
        TakeRetentionPolicy::default().max_failed
    );
    assert_eq!(
        partial.max_total_wav_bytes,
        TakeRetentionPolicy::default().max_total_wav_bytes
    );

    // A renamed .json whose filename stem mismatches rec.take_id is skipped by list_all().
    let bogus = serde_json::json!({
        "take_id": "take-active-rec",
        "created_unix_ms": 1_700_000_000_000_u64,
        "wav_path": dir.join("take-active-rec.wav"),
        "status": "failed",
        "raw_text": null,
        "delivered_text": null,
        "attempts": 0,
        "last_error": "copied file"
    });
    std::fs::write(
        dir.join("renamed-copy.json"),
        serde_json::to_vec_pretty(&bogus).unwrap(),
    )
    .unwrap();
    let all = store.list_all().unwrap();
    assert!(all
        .iter()
        .all(|r| r.last_error.as_deref() != Some("copied file")));

    let _ = std::fs::remove_dir_all(&dir);
}

#[test]
fn take_store_storage_stats_counts_statuses_and_regular_file_bytes() {
    let dir = unique_temp_dir("take_storage_stats");
    let store = TakeStore::new(&dir).unwrap();

    // Empty store reports all zeroes.
    let empty = store.storage_stats().unwrap();
    assert_eq!(empty.total_takes, 0);
    assert_eq!(empty.delivered_takes, 0);
    assert_eq!(empty.orphaned_takes, 0);
    assert_eq!(empty.failed_takes, 0);
    assert_eq!(empty.active_takes, 0);
    assert_eq!(empty.total_wav_bytes, 0);
    assert_eq!(empty.total_meta_bytes, 0);
    assert_eq!(empty.total_bytes(), 0);

    // 1 active (Recording, no WAV yet), 1 active (PendingDecode, 200 B WAV),
    // 1 Orphaned (300 B WAV), 1 Failed (150 B WAV), 2 Delivered (250 B + 0 B missing WAV).
    store.begin_recording("s-active-rec").unwrap();
    let wav = vec![0xABu8; 200];
    store.begin_recording("s-active-pending").unwrap();
    store.commit_audio("s-active-pending", &wav).unwrap();

    store.begin_recording("s-orphan").unwrap();
    store.commit_audio("s-orphan", &[1u8; 300]).unwrap();
    store.mark_orphaned("s-orphan", "crash".into()).unwrap();

    store.begin_recording("s-failed").unwrap();
    store.commit_audio("s-failed", &[2u8; 150]).unwrap();
    store.mark_failed("s-failed", "corrupt".into()).unwrap();

    store.begin_recording("s-deliv-1").unwrap();
    store.commit_audio("s-deliv-1", &[3u8; 250]).unwrap();
    store
        .mark_delivered("s-deliv-1", "hi".into(), "Hi.".into())
        .unwrap();

    store.begin_recording("s-deliv-no-wav").unwrap();
    store.commit_audio("s-deliv-no-wav", &[4u8; 100]).unwrap();
    store
        .mark_delivered("s-deliv-no-wav", "ok".into(), "Ok.".into())
        .unwrap();
    std::fs::remove_file(dir.join("s-deliv-no-wav.wav")).unwrap();

    let stats = store.storage_stats().unwrap();
    assert_eq!(stats.total_takes, 6);
    assert_eq!(stats.active_takes, 2);
    assert_eq!(stats.orphaned_takes, 1);
    assert_eq!(stats.failed_takes, 1);
    assert_eq!(stats.delivered_takes, 2);
    assert_eq!(stats.total_wav_bytes, 200 + 300 + 150 + 250);
    assert!(stats.total_meta_bytes > 0);
    assert_eq!(
        stats.total_bytes(),
        stats.total_wav_bytes + stats.total_meta_bytes
    );

    let _ = std::fs::remove_dir_all(&dir);
}

#[test]
fn read_bounded_json_rejects_symlink_dangling_symlink_directory_and_oversized() {
    let dir = unique_temp_dir("read_bounded_json_guards");
    std::fs::create_dir_all(&dir).unwrap();

    let valid_path = dir.join("valid.json");
    let payload = br#"{"ok":true}"#;
    std::fs::write(&valid_path, payload).unwrap();

    let parsed: serde_json::Value =
        pellin_common::take_lifecycle::read_bounded_json(&valid_path, payload.len())
            .expect("exact max_bytes JSON must load");
    assert_eq!(parsed["ok"], serde_json::json!(true));

    let over_err = pellin_common::take_lifecycle::read_bounded_json::<serde_json::Value>(
        &valid_path,
        payload.len() - 1,
    )
    .expect_err("oversized JSON must fail");
    assert_eq!(over_err.kind(), std::io::ErrorKind::InvalidData);

    let big_path = dir.join("oversized.json");
    std::fs::write(&big_path, vec![b' '; 2048]).unwrap();
    let big_err =
        pellin_common::take_lifecycle::read_bounded_json::<serde_json::Value>(&big_path, 1024)
            .expect_err("file strictly larger than max_bytes must fail");
    assert_eq!(big_err.kind(), std::io::ErrorKind::InvalidData);

    let bad_json_path = dir.join("malformed.json");
    std::fs::write(&bad_json_path, b"{not valid json").unwrap();
    let bad_err =
        pellin_common::take_lifecycle::read_bounded_json::<serde_json::Value>(&bad_json_path, 1024)
            .expect_err("malformed JSON must fail");
    assert_eq!(bad_err.kind(), std::io::ErrorKind::InvalidData);

    let dir_err = pellin_common::take_lifecycle::read_bounded_json::<serde_json::Value>(&dir, 1024)
        .expect_err("directory must fail");
    assert_eq!(dir_err.kind(), std::io::ErrorKind::InvalidInput);

    #[cfg(unix)]
    {
        let live_link = dir.join("live-link.json");
        std::os::unix::fs::symlink(&valid_path, &live_link).expect("create live symlink");
        let live_err =
            pellin_common::take_lifecycle::read_bounded_json::<serde_json::Value>(&live_link, 1024)
                .expect_err("live symlink must be rejected");
        assert_eq!(live_err.kind(), std::io::ErrorKind::InvalidInput);

        let dangling_link = dir.join("dangling-link.json");
        std::os::unix::fs::symlink(dir.join("missing.json"), &dangling_link)
            .expect("create dangling symlink");
        let dangling_err = pellin_common::take_lifecycle::read_bounded_json::<serde_json::Value>(
            &dangling_link,
            1024,
        )
        .expect_err("dangling symlink must be rejected");
        assert_eq!(dangling_err.kind(), std::io::ErrorKind::InvalidInput);
    }

    let _ = std::fs::remove_dir_all(&dir);
}
