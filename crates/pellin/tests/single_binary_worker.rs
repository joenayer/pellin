use std::path::PathBuf;
use std::sync::atomic::{AtomicU64, Ordering};

use pellin_common::supervisor::{Supervisor, WorkerHandle};
use pellin_common::take_lifecycle::{TakeStatus, TakeStore};
use pellin_core::dictionary::{DictionaryStore, EntryStatus, LiveDictionary};

static TEST_SEQ: AtomicU64 = AtomicU64::new(1);

fn unique_temp_dir(label: &str) -> PathBuf {
    let seq = TEST_SEQ.fetch_add(1, Ordering::Relaxed);
    let dir = std::env::temp_dir().join(format!(
        "pellin-bin-s2-{label}-{}-{seq}",
        std::process::id()
    ));
    let _ = std::fs::remove_dir_all(&dir);
    std::fs::create_dir_all(&dir).unwrap();
    dir
}

fn pellin_bin() -> PathBuf {
    PathBuf::from(env!("CARGO_BIN_EXE_pellin"))
}

#[test]
fn single_binary_self_spawns_worker_and_exits_cleanly_on_stdin_eof() {
    let mut worker = WorkerHandle::spawn_exe(&pellin_bin(), &[]).unwrap();
    assert_ne!(worker.pid(), std::process::id());
    assert_eq!(worker.ping(42).unwrap(), 42);

    // Dropping stdin without Shutdown must trigger clean stdin-EOF exit.
    worker.close_stdin();
    let status = worker.wait_exit().unwrap();
    assert!(
        status.success(),
        "worker must exit cleanly on stdin EOF, got: {status}"
    );
}

#[test]
fn mid_decode_worker_crash_preserves_audio_respawns_and_delivers_with_dictionary() {
    let dir = unique_temp_dir("crash-recover");
    let takes_dir = dir.join("takes");
    let crash_marker = dir.join("crashed_once.flag");

    let store = TakeStore::new(&takes_dir).unwrap();
    store.begin_recording("take-crash-1").unwrap();
    let wav_bytes = b"RIFF\x24\x00\x00\x00WAVEfmt mock-pcm-audio";
    let committed = store.commit_audio("take-crash-1", wav_bytes).unwrap();
    assert_eq!(committed.status, TakeStatus::PendingDecode);

    let mut dict_store = DictionaryStore::new();
    dict_store.import_corrections_txt("Shopify\nCPG\n", EntryStatus::Active);
    let live_dict = LiveDictionary::try_new(&dict_store).unwrap();

    let mut sup = Supervisor::new(
        store,
        pellin_bin(),
        vec![
            "--test-crash-once-marker".to_string(),
            crash_marker.to_string_lossy().to_string(),
            "--test-mock-decode-text".to_string(),
            "check shopify and cpg".to_string(),
        ],
        1,
    );

    let first_pid = sup.ensure_worker().unwrap();
    let result = sup
        .decode_with_recovery("take-crash-1", None, |raw| live_dict.apply(raw))
        .unwrap();

    assert!(crash_marker.exists(), "first worker must have crashed once");
    assert_eq!(result.status, TakeStatus::Delivered);
    assert_eq!(result.attempts, 2);
    assert_eq!(result.raw_text.as_deref(), Some("check shopify and cpg"));
    assert_eq!(
        result.delivered_text.as_deref(),
        Some("check Shopify and CPG")
    );
    assert_eq!(std::fs::read(&result.wav_path).unwrap(), wav_bytes);

    let second_pid = sup.ensure_worker().unwrap();
    assert_ne!(
        first_pid, second_pid,
        "supervisor must respawn a fresh worker PID after mid-decode crash"
    );

    sup.shutdown_worker().unwrap();
    let _ = std::fs::remove_dir_all(&dir);
}

#[test]
fn exhausted_retries_leave_take_orphaned_with_intact_audio_for_try_again() {
    let dir = unique_temp_dir("orphan-surface");
    let takes_dir = dir.join("takes");

    let store = TakeStore::new(&takes_dir).unwrap();
    store.begin_recording("take-orphan-1").unwrap();
    let wav_bytes = b"RIFF\x24\x00\x00\x00WAVEfmt intact-audio";
    store.commit_audio("take-orphan-1", wav_bytes).unwrap();

    let mut sup = Supervisor::new(
        store,
        pellin_bin(),
        vec!["--test-crash-always".to_string()],
        1,
    );

    let result = sup
        .decode_with_recovery("take-orphan-1", None, |raw| raw.to_string())
        .unwrap();
    assert_eq!(result.status, TakeStatus::Orphaned);
    assert_eq!(result.attempts, 2);
    assert!(result.last_error.is_some());
    assert_eq!(std::fs::read(&result.wav_path).unwrap(), wav_bytes);

    let orphaned = sup.store().list_orphaned().unwrap();
    assert_eq!(orphaned.len(), 1);
    assert_eq!(orphaned[0].take_id, "take-orphan-1");

    let _ = std::fs::remove_dir_all(&dir);
}
