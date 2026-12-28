//! Single instance per app dir: the named-mutex name that
//! keeps two copies of one binary from running out of the
//! same folder.
//!
//! The defect this closes (field, Nov 27, 2026): an older
//! engine binary left resident in the app folder
//! (pellin-engine-pre-closure.exe) ran alongside
//! PellinEngine.exe. Both installed the chord hook, both
//! captured, both wrote state.json and the take ledger —
//! same-second double take starts, twin completions per
//! take, and the companion's phase display strobing
//! between the two writers several times a second: the
//! visible "flashing" at initiation. Name-based process
//! checks never saw the second engine; a per-dir mutex
//! cannot miss it, because it keys on the folder, not the
//! file name.
//!
//! The name derives from the app dir the binary was
//! launched from (its exe dir), so:
//! - two binaries sharing a dir — any names — collide;
//! - distinct installs and test rigs (different dirs)
//!   never collide.
//!
//! [`dir_key`] normalizes the path LEXICALLY: slash
//! direction, duplicate separators, "." and ".." segments,
//! trailing separators, and case (the Win32 namespace is
//! case-insensitive; the key folds ASCII case). What
//! lexical normalization cannot do, stated plainly: it
//! cannot resolve 8.3 short names ("PROGRA~1") or symlinks
//! / junctions to their long targets. Callers pass the exe
//! dir as the OS reports it (the long form), so two
//! spellings of one real folder key alike short of a
//! short-name or link-based launch path — and a launch
//! through such a path is itself a deliberate act, not an
//! accident this guard exists to catch.
//!
//! The mutex name itself is `Local\<app>-<16 hex>`: the
//! session-local namespace (the pair lives in one logon
//! session), the app tag, and an FNV-1a 64 hash of the
//! key — short enough for the 260-char object-name limit
//! at any path depth, with no characters a mutex name
//! forbids.

/// FNV-1a 64 over the string's bytes. (Not cryptographic —
/// it only has to spread similar paths over distinct
/// names; two dirs colliding needs the same normalized
/// key AND the same hash.)
fn fnv1a_64(s: &str) -> u64 {
    let mut h: u64 = 0xcbf2_9ce4_8422_2325;
    for b in s.as_bytes() {
        h ^= u64::from(*b);
        h = h.wrapping_mul(0x0000_0100_0000_01b3);
    }
    h
}

/// The normalized key for a directory path. See the
/// module docs for what is and is not normalized.
#[must_use]
pub fn dir_key(path: &str) -> String {
    let s = path.replace('/', "\\");
    let bytes = s.as_bytes();
    // Split off the root: UNC \\server\share, a drive
    // (C:), a rooted path (\), or none (relative).
    let (root, rest): (String, &str) = if let Some(tail) = s.strip_prefix("\\\\") {
        // UNC: the first two segments are the root.
        let mut parts = tail.splitn(3, '\\');
        let server = parts.next().unwrap_or("");
        let share = parts.next().unwrap_or("");
        let tail_rest = parts.next().unwrap_or("");
        (format!("\\\\{server}\\{share}"), tail_rest)
    } else if bytes.len() >= 2 && bytes[1] == b':' && bytes[0].is_ascii_alphabetic() {
        (s[..2].to_string(), s[2..].trim_start_matches('\\'))
    } else if let Some(tail) = s.strip_prefix('\\') {
        ("\\".to_string(), tail)
    } else {
        (String::new(), s.as_str())
    };
    let rooted = !root.is_empty();
    let mut segs: Vec<&str> = Vec::new();
    for seg in rest.split('\\') {
        match seg {
            "" | "." => {}
            ".." => {
                if segs.last().is_some_and(|&l| l != "..") {
                    segs.pop();
                } else if !rooted {
                    segs.push("..");
                }
                // Rooted with nothing to pop: the ".." is
                // above the root and simply vanishes.
            }
            x => segs.push(x),
        }
    }
    let mut key = root;
    if !segs.is_empty() {
        if !key.is_empty() && !key.ends_with('\\') {
            key.push('\\');
        }
        key.push_str(&segs.join("\\"));
    } else if key.len() == 2 && key.as_bytes()[1] == b':' {
        // A bare drive root keys as "C:\" so it can never
        // equal a drive-relative spelling of a subdir.
        key.push('\\');
    }
    key.chars().map(|c| c.to_ascii_uppercase()).collect()
}

/// The named-mutex name guarding one binary (`app` tag,
/// e.g. "PellinEngine") in one app dir. The same dir and
/// tag always produce the same name; a different dir or
/// tag produces a different one.
#[must_use]
pub fn mutex_name(app: &str, dir: &str) -> String {
    let tag: String = app
        .chars()
        .filter(|c| c.is_ascii_alphanumeric() || *c == '-')
        .collect();
    let tag = if tag.is_empty() { "App" } else { &tag };
    format!("Local\\{tag}-{:016x}", fnv1a_64(&dir_key(dir)))
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn fnv_known_vectors() {
        assert_eq!(fnv1a_64(""), 0xcbf2_9ce4_8422_2325);
        assert_eq!(fnv1a_64("a"), 0xaf63_dc4c_8601_ec8c);
    }

    #[test]
    fn trailing_slash_and_case_and_direction_agree() {
        let base = dir_key("C:\\Users\\joeln\\Pellin");
        assert_eq!(base, dir_key("C:\\Users\\joeln\\Pellin\\"));
        assert_eq!(base, dir_key("c:\\users\\JOELN\\pellin"));
        assert_eq!(base, dir_key("C:/Users/joeln/Pellin"));
        assert_eq!(base, "C:\\USERS\\JOELN\\PELLIN");
    }

    #[test]
    fn duplicate_separators_and_dot_segments_agree() {
        assert_eq!(
            dir_key("C:\\\\Pellin\\\\.\\\\app"),
            dir_key("C:\\Pellin\\app")
        );
    }

    #[test]
    fn dotdot_resolves_lexically() {
        assert_eq!(
            dir_key("C:\\Pellin\\sub\\..\\app"),
            dir_key("C:\\Pellin\\app")
        );
        // ".." above a root vanishes; above a relative
        // start it is preserved (a different place).
        assert_eq!(dir_key("C:\\..\\Pellin"), dir_key("C:\\Pellin"));
        assert_ne!(dir_key("..\\Pellin"), dir_key("Pellin"));
    }

    #[test]
    fn distinct_dirs_key_distinctly() {
        assert_ne!(dir_key("C:\\Pellin"), dir_key("D:\\Pellin"));
        assert_ne!(dir_key("C:\\Pellin"), dir_key("C:\\Pellin2"));
        assert_ne!(dir_key("C:\\Pellin"), dir_key("C:\\Pellin\\app"));
        assert_ne!(
            mutex_name("PellinEngine", "C:\\Pellin"),
            mutex_name("PellinEngine", "C:\\PellinStage")
        );
    }

    #[test]
    fn drive_roots() {
        assert_eq!(dir_key("C:\\"), dir_key("c:"));
        assert_ne!(dir_key("C:\\"), dir_key("D:\\"));
        assert_ne!(dir_key("C:\\"), dir_key("C:\\Pellin"));
    }

    #[test]
    fn unc_paths() {
        assert_eq!(
            dir_key("\\\\NAS\\share\\pellin\\"),
            dir_key("\\\\nas\\SHARE\\pellin")
        );
        assert_ne!(dir_key("\\\\NAS\\share\\pellin"), dir_key("C:\\pellin"));
    }

    #[test]
    fn relative_paths() {
        assert_eq!(dir_key("pellin"), dir_key(".\\pellin"));
        assert_eq!(dir_key("pellin"), dir_key("PELLIN"));
    }

    #[test]
    fn name_shape_is_mutex_legal() {
        let n = mutex_name("PellinEngine", "C:\\Users\\joeln\\Pellin");
        assert!(n.starts_with("Local\\PellinEngine-"));
        // Exactly one backslash (the namespace separator).
        assert_eq!(n.matches('\\').count(), 1);
        let hash = n.rsplit('-').next().unwrap();
        assert_eq!(hash.len(), 16);
        assert!(hash
            .chars()
            .all(|c| c.is_ascii_hexdigit() && !c.is_ascii_uppercase()));
        assert!(n.len() < 260);
        // Deep paths stay short: the name carries a hash,
        // not the path.
        let deep_path = format!("C:\\{}", "deep\\".repeat(60));
        let deep = mutex_name("PellinEngine", &deep_path);
        assert_eq!(deep.len(), n.len());
    }

    #[test]
    fn app_tag_is_sanitized() {
        // A tag with spaces/punctuation cannot smuggle a
        // second namespace separator or an illegal char in.
        let n = mutex_name("Pellin Engine!", "C:\\Pellin");
        assert!(n.starts_with("Local\\PellinEngine-"));
        assert_eq!(n.matches('\\').count(), 1);
        // Engine and companion in the SAME dir must not
        // block each other.
        assert_ne!(
            mutex_name("PellinEngine", "C:\\Pellin"),
            mutex_name("Pellin", "C:\\Pellin")
        );
    }
}
