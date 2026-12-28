//! Small Python-semantics helpers the ported algorithms rely on.
//!
//! This is deliberately *not* a re-implementation of Python's runtime
//! (per the rust-port skill): it covers only the handful of string
//! behaviours the formatting/cleanup code actually uses, where Rust's
//! standard library differs in ways that are observable on realistic
//! input. Known exotic divergences are listed in PORTING.md.

use fancy_regex::{Captures, Regex};

thread_local! {
    /// Compiled-pattern cache, mirroring CPython's `re` module cache:
    /// the original compiles its dynamic patterns once per call but
    /// CPython memoises them; without this the port spent its time
    /// recompiling large phrase patterns.
    static PATTERN_CACHE: std::cell::RefCell<std::collections::HashMap<String, std::rc::Rc<Regex>>> =
        std::cell::RefCell::new(std::collections::HashMap::new());
}

/// Compile (or fetch from the per-thread cache) a pattern, panicking
/// with the pattern in the message on error. All patterns are static
/// program text, so a failure is a porting bug.
pub fn re_new(pattern: &str) -> Regex {
    PATTERN_CACHE.with(|cache| {
        if let Some(found) = cache.borrow().get(pattern) {
            return (**found).clone();
        }
        let compiled =
            Regex::new(pattern).unwrap_or_else(|e| panic!("invalid regex {pattern:?}: {e}"));
        cache
            .borrow_mut()
            .insert(pattern.to_string(), std::rc::Rc::new(compiled.clone()));
        compiled
    })
}

/// Python `str.casefold()` (approximately): full lowercase plus the
/// special foldings (`ß` -> `ss`, ligatures -> their letters).
pub fn py_casefold(s: &str) -> String {
    let lowered = s.to_lowercase();
    let mut out = String::with_capacity(lowered.len());
    for ch in lowered.chars() {
        match ch {
            'ß' => out.push_str("ss"),
            '\u{fb00}' => out.push_str("ff"),
            '\u{fb01}' => out.push_str("fi"),
            '\u{fb02}' => out.push_str("fl"),
            '\u{fb03}' => out.push_str("ffi"),
            '\u{fb04}' => out.push_str("ffl"),
            '\u{fb05}' | '\u{fb06}' => out.push_str("st"),
            _ => out.push(ch),
        }
    }
    out
}

/// Python `str.lower()`.
pub fn py_lower(s: &str) -> String {
    s.to_lowercase()
}

/// Python `str.capitalize()`: first character titlecased (uppercased
/// here; the titlecase-only code points are exotic), the rest lowered.
pub fn py_capitalize(s: &str) -> String {
    let mut chars = s.chars();
    match chars.next() {
        None => String::new(),
        Some(first) => {
            let mut out: String = first.to_uppercase().collect();
            out.push_str(&chars.as_str().to_lowercase());
            out
        }
    }
}

/// Python `str.isdigit()` for a whole string, approximated with
/// `char::is_numeric` (see PORTING.md for the vulgar-fraction caveat).
pub fn py_isdigit_str(s: &str) -> bool {
    !s.is_empty() && s.chars().all(|c| c.is_numeric())
}

/// Python `ch.isdigit()` for one character (same approximation).
pub fn py_isdigit_char(c: char) -> bool {
    c.is_numeric()
}

/// Python `f"{value:,}"` thousands grouping.
pub fn fmt_grouped(value: i64) -> String {
    let digits = value.unsigned_abs().to_string();
    let mut out = String::new();
    if value < 0 {
        out.push('-');
    }
    for (i, ch) in digits.chars().enumerate() {
        if i > 0 && (digits.len() - i).is_multiple_of(3) {
            out.push(',');
        }
        out.push(ch);
    }
    out
}

/// All non-overlapping captures of `re` in `text`, left to right.
pub fn captures_iter<'t>(re: &Regex, text: &'t str) -> Vec<Captures<'t>> {
    re.captures_iter(text)
        .collect::<Result<Vec<_>, _>>()
        .expect("regex iteration failed")
}

/// The first capture of `re` in `text`, if any.
pub fn first_capture<'t>(re: &Regex, text: &'t str) -> Option<Captures<'t>> {
    re.captures(text).expect("regex search failed")
}

/// Whether `re` matches anywhere in `text`.
pub fn is_match(re: &Regex, text: &str) -> bool {
    re.is_match(text).expect("regex search failed")
}

/// The byte range of the first match of `re` in `text`, if any.
pub fn search_range(re: &Regex, text: &str) -> Option<(usize, usize)> {
    re.find(text)
        .expect("regex search failed")
        .map(|m| (m.start(), m.end()))
}

/// Python `re.match`: a match anchored at the start of `text`.
pub fn match_at_start<'t>(re: &Regex, text: &'t str) -> Option<Captures<'t>> {
    let caps = re.captures_from_pos(text, 0).ok()??;
    let whole = caps.get(0)?;
    if whole.start() == 0 {
        Some(caps)
    } else {
        None
    }
}

/// Python `_replace_matches`: replace each match for which `f` returns
/// `Some`; a `None` result keeps the match's original text.
pub fn replace_matches(
    text: &str,
    re: &Regex,
    mut f: impl FnMut(&Captures<'_>) -> Option<String>,
) -> String {
    let caps_list = captures_iter(re, text);
    let mut pieces: Vec<String> = Vec::new();
    let mut cursor = 0usize;
    let mut replaced_any = false;
    for caps in &caps_list {
        let whole = caps.get(0).expect("capture 0 always exists");
        if let Some(value) = f(caps) {
            pieces.push(text[cursor..whole.start()].to_string());
            pieces.push(value);
            cursor = whole.end();
            replaced_any = true;
        }
    }
    if !replaced_any && cursor == 0 {
        return text.to_string();
    }
    pieces.push(text[cursor..].to_string());
    pieces.concat()
}

/// Python `re.sub` with a callable replacement.
pub fn sub_fn(text: &str, re: &Regex, mut f: impl FnMut(&Captures<'_>) -> String) -> String {
    replace_matches(text, re, |caps| Some(f(caps)))
}

/// Expand a Python `re.sub` replacement template: `\g<name>`, `\g<N>`,
/// `\1`..`\9` and `\\`. Only the constructs the original code uses.
fn expand_template(template: &str, caps: &Captures<'_>) -> String {
    let mut out = String::new();
    let bytes: Vec<char> = template.chars().collect();
    let mut i = 0;
    while i < bytes.len() {
        let ch = bytes[i];
        if ch != '\\' || i + 1 >= bytes.len() {
            out.push(ch);
            i += 1;
            continue;
        }
        let next = bytes[i + 1];
        if next == '\\' {
            out.push('\\');
            i += 2;
        } else if next == 'g' && i + 2 < bytes.len() && bytes[i + 2] == '<' {
            let mut j = i + 3;
            let mut name = String::new();
            while j < bytes.len() && bytes[j] != '>' {
                name.push(bytes[j]);
                j += 1;
            }
            if let Ok(index) = name.parse::<usize>() {
                if let Some(m) = caps.get(index) {
                    out.push_str(m.as_str());
                }
            } else if let Some(m) = caps.name(&name) {
                out.push_str(m.as_str());
            }
            i = j + 1;
        } else if next.is_ascii_digit() {
            let index = next as usize - '0' as usize;
            if let Some(m) = caps.get(index) {
                out.push_str(m.as_str());
            }
            i += 2;
        } else {
            out.push(next);
            i += 2;
        }
    }
    out
}

/// Python `re.sub` with a string replacement template.
pub fn sub_template(text: &str, re: &Regex, template: &str) -> String {
    sub_fn(text, re, |caps| expand_template(template, caps))
}

/// Group-0 strings of every match (Python `re.findall` for the
/// group-less patterns the original uses it with).
pub fn find_all(re: &Regex, text: &str) -> Vec<String> {
    re.find_iter(text)
        .map(|m| m.expect("regex iteration failed").as_str().to_string())
        .collect()
}

/// Number of matches (Python `len(re.findall(...))` for counting uses).
pub fn count_matches(re: &Regex, text: &str) -> usize {
    re.find_iter(text).count()
}

/// The capture-group text by name, or "" when the group did not match
/// (mirrors Python's `match.group("name") or ""` idiom used throughout).
pub fn group_str(caps: &Captures<'_>, name: &str) -> String {
    caps.name(name)
        .map(|m| m.as_str().to_string())
        .unwrap_or_default()
}

/// The capture-group text by index, or "" when absent.
pub fn group_idx(caps: &Captures<'_>, index: usize) -> String {
    caps.get(index)
        .map(|m| m.as_str().to_string())
        .unwrap_or_default()
}
