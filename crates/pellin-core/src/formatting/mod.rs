//! Pure, deterministic transcript formatting for Pellin 2.3.
//!
//! Port of `flow/formatting/engine.py` from the 2.3.28 tree. The
//! pipeline, rule order, guards and renderings mirror the Python
//! original function for function; see PORTING.md for the mapping and
//! the deliberate differences.

pub mod numbers;

use std::cell::RefCell;
use std::collections::{HashMap, HashSet};
use std::rc::Rc;
use std::sync::LazyLock;

use fancy_regex::{Captures, Regex};

use crate::cleanup::{apply_self_correction, apply_spoken_edits, capitalise_pronoun_i};
use crate::pyutil::{
    captures_iter, find_all, first_capture, group_idx, group_str, is_match, match_at_start,
    py_capitalize, py_casefold, py_isdigit_str, re_new, replace_matches, search_range, sub_fn,
    sub_template,
};
use numbers::{
    days_in_month, digits, month_index, number_phrase, ones, ordinal_phrase, ordinal_render,
    ordinal_value, parse_integer_words, parse_number, parse_under_hundred, parse_year, scales,
    small_number, split_number_words, split_year, tens, CLOCK_HOUR, MONTH_PATTERN, ORDINAL_ATOM,
    UNDER_HUNDRED_PHRASE,
};

// ---------------------------------------------------------------------------
// Public types
// ---------------------------------------------------------------------------

/// Port of the Python `FormatResult` dataclass (`change_summary` is
/// the Python property alias of `summary`).
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct FormatResult {
    pub text: String,
    pub disposition: String,
    pub summary: String,
}

impl FormatResult {
    pub fn change_summary(&self) -> &str {
        &self.summary
    }
}

/// The target-field facts. `None` in [`format_transcript`] maps to
/// the Python default field (prose / not multiline-safe / unchanged).
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct Field {
    pub kind: String,
    pub safe_multiline: bool,
    pub target_unchanged: bool,
}

impl Default for Field {
    fn default() -> Self {
        Field {
            kind: "prose".to_string(),
            safe_multiline: false,
            target_unchanged: true,
        }
    }
}

/// One vocabulary source item: a protected term, or a spoken->written
/// entry (Python mappings with `spoken`/`from` and `written`/`to`).
#[derive(Debug, Clone, PartialEq, Eq)]
pub enum VocabItem {
    Term(String),
    Entry {
        spoken: Option<String>,
        written: Option<String>,
        from: Option<String>,
        to: Option<String>,
    },
}

/// The vocabulary argument/settings value: either a term/entry list
/// or a spoken->written mapping.
#[derive(Debug, Clone, PartialEq, Eq)]
pub enum VocabularyInput {
    Terms(Vec<VocabItem>),
    Mapping(Vec<(String, String)>),
}

/// The formatting settings mapping, with the Python defaults.
#[derive(Debug, Clone)]
pub struct FormatSettings {
    pub formatting: bool,
    pub commands: bool,
    pub legacy_cleanup: bool,
    pub polish: bool,
    pub grammar: bool,
    pub spelling: bool,
    pub flow: bool,
    pub model_available: bool,
    pub whole_message: bool,
    pub vocabulary: Option<VocabularyInput>,
    pub polish_candidate: Option<String>,
    pub polish_elapsed_ms: Option<f64>,
    pub protected_names: Vec<String>,
    pub text_before: Option<String>,
    pub text_after: Option<String>,
    pub vocabulary_replacements: Option<Vec<(String, String)>>,
}

impl Default for FormatSettings {
    fn default() -> Self {
        FormatSettings {
            formatting: true,
            commands: true,
            legacy_cleanup: false,
            polish: false,
            grammar: true,
            spelling: true,
            flow: false,
            model_available: false,
            whole_message: false,
            vocabulary: None,
            polish_candidate: None,
            polish_elapsed_ms: None,
            protected_names: Vec::new(),
            text_before: None,
            text_after: None,
            vocabulary_replacements: None,
        }
    }
}

// ---------------------------------------------------------------------------
// Shared constants and patterns
// ---------------------------------------------------------------------------

type Ranges = Vec<(usize, usize)>;

const BLOCKED: [&str; 2] = ["password", "excluded"];
const LITERAL: [&str; 2] = ["code", "terminal"];
const VOCABULARY_ONLY: [&str; 2] = ["search", "single_line"];
fn is_break_char(c: char) -> bool {
    matches!(c, '\r' | '\n' | '\u{2028}' | '\u{2029}')
}

const MEANING: [&str; 16] = [
    "not", "never", "no", "cannot", "none", "nothing", "before", "after", "until", "unless",
    "except", "without", "only", "if", "nor", "neither",
];

const LOWERCASE_STARTERS: [&str; 20] = [
    "to", "and", "but", "the", "a", "an", "in", "on", "with", "because", "then", "for", "from",
    "of", "or", "as", "at", "by", "into", "is",
];

const ABBREVIATIONS: [&str; 9] = ["dr", "mr", "mrs", "ms", "prof", "sr", "jr", "st", "vs"];

static WORD_RE: LazyLock<Regex> =
    LazyLock::new(|| re_new(r"[A-Za-z]+(?:['\u{2019}][A-Za-z]+)?|\d+(?:[.,:]\d+)*"));
static BASE_PROTECTED_RE: LazyLock<Regex> = LazyLock::new(|| {
    re_new(
        r"(?s:```.*?(?:```|$))|`[^`\r\n]*(?:`|(?=\r?\n)|$)|\b(?:https?://|www\.)[^\s]+|\b[\w.+-]+@[\w.-]+\.[A-Za-z]{2,}\b|\b[A-Za-z0-9-]+(?:\.[A-Za-z0-9-]+)*\.[A-Za-z]{2,}(?:/[^\s]*)?|(?<!\w)(?:[A-Za-z]:\\|/)[^\s]+",
    )
});
static TITLE_NUMBER_RE: LazyLock<Regex> = LazyLock::new(|| {
    re_new(
        r"\b(?:One|Two|Three|Four|Five|Six|Seven|Eight|Nine|First|Second|Third)(?:\s+[A-Z][A-Za-z]+)+\b",
    )
});
static NUMERIC_PROTECTED_RE: LazyLock<Regex> = LazyLock::new(|| {
    re_new(
        r"(?i)(?<!\w)\d+(?:,\d{3})*(?:\.\d+)?(?::\d{2})?(?:\s*[ap]\.?(?:m)\.?)?(?!\w)|\b\d{1,4}(?:/\d{1,2}){1,2}\b|\b(?:[A-Za-z]\.){2,}|\b(?:Dr|Mr|Mrs|Ms|Prof|Sr|Jr|St|vs|etc)\.|\.\.\.",
    )
});
static NUMERIC_PROTECTION_TRIGGER_RE: LazyLock<Regex> = LazyLock::new(|| {
    re_new(r"(?i)\d|\.\.\.|\b(?:Dr|Mr|Mrs|Ms|Prof|Sr|Jr|St|vs|etc)\.|(?:\b[A-Za-z]\.){2,}")
});
const TITLE_NUMBER_PREFIXES: [&str; 12] = [
    "One ", "Two ", "Three ", "Four ", "Five ", "Six ", "Seven ", "Eight ", "Nine ", "First ",
    "Second ", "Third ",
];
static COMMAND_TRIGGER_RE: LazyLock<Regex> = LazyLock::new(|| {
    re_new(
        r"(?i)\b(?:question mark|exclamation mark|exclamation point|full stop|period|semicolon|semi colon|ellipsis|dot dot dot|colon|comma|new paragraph|new line|open parenthesis|close parenthesis|open bracket|close bracket|open brace|close brace|open quote|close quote)\b",
    )
});
static ALL_COMMAND_RE: LazyLock<Regex> = LazyLock::new(|| {
    re_new(
        r"(?i)(?<!\w)(?:new paragraph|new line|question mark|exclamation mark|exclamation point|full stop|period|semicolon|semi colon|ellipsis|dot dot dot|colon|comma|open parenthesis|close parenthesis|open bracket|close bracket|open brace|close brace|open quote|close quote)(?!\w)",
    )
});
static LIST_TRIGGER_RE: LazyLock<Regex> =
    LazyLock::new(|| re_new(r"(?i)\b(?:bullet point|number one)\b"));
static BULLET_OPENER_RE: LazyLock<Regex> =
    LazyLock::new(|| re_new(r"(?i)(?:^|(?<=:)|(?<=\n))[ \t]*bullet point\b[,:;]?[ \t]+"));
static BULLET_MARKER_RE: LazyLock<Regex> = LazyLock::new(|| {
    re_new(
        r"(?i)(?P<separator>[,;:.!?]|\n)[ \t]*(?:next bullet|next item|next point|new bullet)\b[,:;]?[ \t]+",
    )
});
static NUMBERED_OPENER_RE: LazyLock<Regex> =
    LazyLock::new(|| re_new(r"(?i)(?:^|(?<=:)|(?<=\n))[ \t]*number one\b[,:;]?[ \t]+"));
static NUMBERED_MARKER_RE: LazyLock<Regex> = LazyLock::new(|| {
    re_new(
        r"(?i)(?P<separator>[,;:.!?]|\n)[ \t]*(?:number (?P<number>one|two|three|four|five|six|seven|eight|nine|ten))\b[,:;]?[ \t]+",
    )
});
static LEGACY_LINE_FILLER_RE: LazyLock<Regex> =
    LazyLock::new(|| re_new(r"(?im)^[ \t]*(?:um|uh|erm)\b[,]?[ \t]*"));
static LEGACY_INLINE_FILLER_RE: LazyLock<Regex> =
    LazyLock::new(|| re_new(r"(?i)[ \t]*,?[ \t]*(?<![\w])(?:um|uh|erm)\b[,]?[ \t]*"));
static LEGACY_DISCOURSE_RE: LazyLock<Regex> = LazyLock::new(|| {
    re_new(
        r"(?im)(^|[.!?][ \t]+)[ \t]*(?:(?:so[ \t]+basically|you[ \t]+know|i[ \t]+mean)\b[ \t]*,[ \t]*|like,[ \t]*)",
    )
});
static LEGACY_CUTOFF_REPEAT_RE: LazyLock<Regex> = LazyLock::new(|| {
    re_new(
        r"(?i)([A-Za-z][\w']*(?:[ \t]+[A-Za-z][\w']*){0,2})([ \t]*(?:\u{2014}|\u{2013}|\.\.\.)[ \t]*)(\1)\b",
    )
});
static LEGACY_REPEATED_PHRASE_RE: LazyLock<Regex> = LazyLock::new(|| {
    re_new(r"(?i)\b((?:[A-Za-z][\w']*[ \t]+){1,3}[A-Za-z][\w']*)[ \t]+(\1)(?=[ \t]+[A-Za-z])")
});
static LEGACY_FUNCTION_REPEAT_RE: LazyLock<Regex> = LazyLock::new(|| {
    re_new(
        r"(?i)\b(i|we|they|he|she|it|a|an|the|to|of|in|on|for|and|but|is|are|was|were|have|has|do|does|did|can|could|would|will)([ \t]+)\1\b",
    )
});
static SELF_CORRECTION_TRIGGER_RE: LazyLock<Regex> = LazyLock::new(|| {
    re_new(
        r"(?i),\s*(?:no|I mean|no wait|wait),|\bno wait\b|\b(?:wait,\s*|wait\s+)?scratch\s+that\b",
    )
});
static SPOKEN_EDIT_TRIGGER_RE: LazyLock<Regex> =
    LazyLock::new(|| re_new(r"(?i)\bdelete\s+last\s+(?:sentence|word|line)\b"));

fn group_range(caps: &Captures<'_>, name: &str) -> Option<(usize, usize)> {
    caps.name(name).map(|m| (m.start(), m.end()))
}

// ---------------------------------------------------------------------------
// Meaning-word tripwire
// ---------------------------------------------------------------------------

/// Check that meaning words retain count, order, and surrounding location.
pub fn meaning_word_tripwire(before: &str, after: &str) -> bool {
    fn tokens(value: &str) -> Vec<(String, bool)> {
        captures_iter(&WORD_RE, value)
            .iter()
            .map(|caps| {
                let word = py_casefold(&group_idx(caps, 0)).replace('\u{2019}', "'");
                let meaning = MEANING.contains(&word.as_str()) || word.ends_with("n't");
                (word, meaning)
            })
            .collect()
    }
    let left = tokens(before);
    let right = tokens(after);
    let mut left_counts: HashMap<String, i64> = HashMap::new();
    let mut right_counts: HashMap<String, i64> = HashMap::new();
    for (word, meaning) in &left {
        if !meaning {
            *left_counts.entry(word.clone()).or_insert(0) += 1;
        }
    }
    for (word, meaning) in &right {
        if !meaning {
            *right_counts.entry(word.clone()).or_insert(0) += 1;
        }
    }
    let mut common: HashMap<String, i64> = HashMap::new();
    for (word, count) in &left_counts {
        if let Some(other) = right_counts.get(word) {
            common.insert(word.clone(), (*count).min(*other));
        }
    }
    fn signatures(
        value: &[(String, bool)],
        common: &HashMap<String, i64>,
    ) -> Vec<(String, HashSet<(String, i64)>)> {
        let mut seen: HashMap<String, i64> = HashMap::new();
        let mut retained: HashSet<(String, i64)> = HashSet::new();
        let mut result = Vec::new();
        for (word, meaning) in value {
            if *meaning {
                result.push((word.clone(), retained.clone()));
            } else {
                let count = seen.entry(word.clone()).or_insert(0);
                *count += 1;
                let count = *count;
                if count <= *common.get(word).unwrap_or(&0) {
                    retained.insert((word.clone(), count));
                }
            }
        }
        result
    }
    signatures(&left, &common) == signatures(&right, &common)
}

// ---------------------------------------------------------------------------
// Protection: ranges, quoting, masking
// ---------------------------------------------------------------------------

pub fn merge_ranges(ranges: &[(usize, usize)]) -> Ranges {
    let mut sorted: Vec<(usize, usize)> = ranges.to_vec();
    sorted.sort();
    let mut merged: Vec<(usize, usize)> = Vec::new();
    for (start, end) in sorted {
        if start >= end {
            continue;
        }
        if let Some(last) = merged.last_mut() {
            if start < last.1 {
                last.1 = last.1.max(end);
                continue;
            }
        }
        merged.push((start, end));
    }
    merged
}

fn escape_re(s: &str) -> String {
    regex::escape(s)
}

pub fn protected_ranges(
    text: &str,
    vocabulary: &[String],
    names: &[String],
    numeric: bool,
) -> Ranges {
    let mut ranges: Ranges = Vec::new();
    if [
        "\"", "'", "`", "\u{201c}", "\u{201d}", "\u{2018}", "@", "\\", "/",
    ]
    .iter()
    .any(|marker| text.contains(marker))
        || search_range(&re_new(r"\.[A-Za-z]{2}"), text).is_some()
    {
        ranges.extend(
            captures_iter(&BASE_PROTECTED_RE, text)
                .iter()
                .map(|caps| {
                    let m = caps.get(0).expect("group 0");
                    (m.start(), m.end())
                })
                .collect::<Vec<_>>(),
        );
    }
    ranges.extend(quoted_ranges(text, &ranges));
    let phrases: Vec<&String> = vocabulary
        .iter()
        .chain(names.iter())
        .filter(|p| !p.is_empty())
        .collect();
    if !phrases.is_empty() {
        let mut sorted: Vec<&String> = phrases.clone();
        sorted.sort_by_key(|p| std::cmp::Reverse(p.len()));
        let alternatives: Vec<String> = sorted
            .iter()
            .map(|phrase| {
                phrase
                    .split_whitespace()
                    .map(escape_re)
                    .collect::<Vec<_>>()
                    .join(r"\s+")
            })
            .collect();
        let phrase_re = re_new(&format!(r"(?i)(?<!\w)(?:{})(?!\w)", alternatives.join("|")));
        ranges.extend(
            captures_iter(&phrase_re, text)
                .iter()
                .map(|caps| {
                    let m = caps.get(0).expect("group 0");
                    (m.start(), m.end())
                })
                .collect::<Vec<_>>(),
        );
    }
    if TITLE_NUMBER_PREFIXES
        .iter()
        .any(|prefix| text.contains(prefix))
    {
        ranges.extend(
            captures_iter(&TITLE_NUMBER_RE, text)
                .iter()
                .map(|caps| {
                    let m = caps.get(0).expect("group 0");
                    (m.start(), m.end())
                })
                .collect::<Vec<_>>(),
        );
    }
    if numeric && is_match(&NUMERIC_PROTECTION_TRIGGER_RE, text) {
        ranges.extend(
            captures_iter(&NUMERIC_PROTECTED_RE, text)
                .iter()
                .map(|caps| {
                    let m = caps.get(0).expect("group 0");
                    (m.start(), m.end())
                })
                .collect::<Vec<_>>(),
        );
    }
    merge_ranges(&ranges)
}

/// Keep an unfinished quotation literal through the end of the transcript.
pub fn quoted_ranges(text: &str, literals: &[(usize, usize)]) -> Ranges {
    if !['"', '\u{201c}', '\u{201d}', '\'', '\u{2018}']
        .iter()
        .any(|mark| text.contains(*mark))
    {
        return Vec::new();
    }
    let chars: Vec<(usize, char)> = text.char_indices().collect();
    let byte_at = |index: usize| -> usize {
        if index < chars.len() {
            chars[index].0
        } else {
            text.len()
        }
    };
    let char_at = |index: usize| -> Option<char> { chars.get(index).map(|(_, c)| *c) };
    fn word_char(c: Option<char>) -> bool {
        c.map(|c| c.is_alphanumeric() || c == '_').unwrap_or(false)
    }
    let total = chars.len();
    let mut ranges = Vec::new();
    let mut cursor = 0usize;
    while cursor < total {
        let cursor_byte = byte_at(cursor);
        if let Some((_, end)) = literals
            .iter()
            .find(|(start, end)| *start <= cursor_byte && cursor_byte < *end)
        {
            cursor = chars.iter().filter(|(b, _)| *b < *end).count();
            let _ = end;
            continue;
        }
        let opener = char_at(cursor).expect("cursor in range");
        let single = opener == '\'' || opener == '\u{2018}';
        if !['"', '\u{201c}', '\u{201d}', '\'', '\u{2018}'].contains(&opener)
            || (single && cursor > 0 && word_char(char_at(cursor - 1)))
        {
            cursor += 1;
            continue;
        }
        let closer = match opener {
            '\u{201c}' => '\u{201d}',
            '\u{2018}' => '\u{2019}',
            other => other,
        };
        let mut end = cursor + 1;
        while end < total {
            if char_at(end) == Some(closer)
                && (!single || end + 1 == total || !word_char(char_at(end + 1)))
            {
                break;
            }
            end += 1;
        }
        let finish = (end + 1).min(total);
        ranges.push((byte_at(cursor), byte_at(finish)));
        cursor = finish;
    }
    ranges
}

pub fn overlaps(start: usize, end: usize, ranges: &[(usize, usize)]) -> bool {
    ranges
        .iter()
        .any(|(left, right)| start < *right && end > *left)
}

pub fn mask(text: &str, ranges: &[(usize, usize)]) -> (String, Vec<(String, String)>) {
    let mut values: Vec<(String, String)> = Vec::new();
    let mut text = text.to_string();
    for (index, (start, end)) in ranges.iter().enumerate().rev() {
        let key = format!(
            "\u{e000}{}\u{e001}",
            char::from_u32(0xE100 + index as u32).expect("PUA char")
        );
        values.push((key.clone(), text[*start..*end].to_string()));
        text = format!("{}{}{}", &text[..*start], key, &text[*end..]);
    }
    (text, values)
}

pub fn unmask(text: &str, values: &[(String, String)]) -> String {
    let mut text = text.to_string();
    for (key, value) in values {
        text = text.replace(key, value);
    }
    text
}

/// The per-call protection cache (Python's `find_protected` closure).
pub struct ProtectionCache {
    vocab: Vec<String>,
    names: Vec<String>,
    cache: RefCell<HashMap<(String, bool), Rc<Ranges>>>,
}

impl ProtectionCache {
    pub fn new(vocab: Vec<String>, names: Vec<String>) -> Self {
        ProtectionCache {
            vocab,
            names,
            cache: RefCell::new(HashMap::new()),
        }
    }

    pub fn find(&self, value: &str, numeric: bool) -> Rc<Ranges> {
        let key = (value.to_string(), numeric);
        if let Some(found) = self.cache.borrow().get(&key) {
            return found.clone();
        }
        let ranges = if numeric {
            let mut combined: Ranges = self.find(value, false).as_ref().clone();
            if is_match(&NUMERIC_PROTECTION_TRIGGER_RE, value) {
                combined.extend(
                    captures_iter(&NUMERIC_PROTECTED_RE, value)
                        .iter()
                        .map(|caps| {
                            let m = caps.get(0).expect("group 0");
                            (m.start(), m.end())
                        })
                        .collect::<Vec<_>>(),
                );
            }
            merge_ranges(&combined)
        } else {
            protected_ranges(value, &self.vocab, &self.names, false)
        };
        let ranges = Rc::new(ranges);
        self.cache.borrow_mut().insert(key, ranges.clone());
        ranges
    }
}

pub fn outside_protected(
    text: &str,
    transform: &dyn Fn(&str) -> String,
    vocabulary: &[String],
    names: &[String],
    numeric: bool,
    finder: Option<&ProtectionCache>,
) -> String {
    let ranges = match finder {
        Some(cache) => cache.find(text, numeric).as_ref().clone(),
        None => protected_ranges(text, vocabulary, names, numeric),
    };
    let (masked, values) = mask(text, &ranges);
    unmask(&transform(&masked), &values)
}

// ---------------------------------------------------------------------------
// Dates
// ---------------------------------------------------------------------------

fn next_word(text_after: &str) -> Option<String> {
    let re = re_new(r"\s*(\w+)");
    match_at_start(&re, text_after).map(|caps| py_casefold(&group_idx(&caps, 1)))
}

fn normalize_dates(text: &str) -> String {
    let folded = py_casefold(text);
    if !(1..=12).any(|_| false)
        && ![
            "january",
            "february",
            "march",
            "april",
            "may",
            "june",
            "july",
            "august",
            "september",
            "october",
            "november",
            "december",
        ]
        .iter()
        .any(|month| folded.contains(month))
    {
        return text.to_string();
    }
    let date_re = re_new(&format!(
        r"(?i)\b(?P<month>{MONTH_PATTERN})\s+(?:the\s+)?(?P<day>{})(?:\s+(?P<year>{}|\d{{4}}))?\b",
        ordinal_phrase(),
        number_phrase()
    ));
    let dayfirst_re = re_new(&format!(
        r"(?i)\b(?:the\s+)?(?P<day>{})\s+(?:of\s+)?(?P<month>{MONTH_PATTERN})\s+(?P<year>{}|\d{{4}})\b",
        ordinal_phrase(),
        number_phrase()
    ));
    fn date_fn(caps: &Captures<'_>) -> Option<String> {
        let day = ordinal_value(&group_str(caps, "day"))?;
        let year_text = caps.name("year").map(|m| m.as_str().to_string());
        let year = match &year_text {
            Some(t) if py_isdigit_str(t) => Some(t.parse::<i64>().ok()?),
            Some(t) => Some(parse_year(t)?),
            None => None,
        };
        if day > 31 || (year_text.is_some() && year.is_none()) {
            return None;
        }
        let check_year = year.unwrap_or(2024);
        let month = month_index(&py_casefold(&group_str(caps, "month")))?;
        if day > days_in_month(check_year, month) as i64 {
            return None;
        }
        Some(format!(
            "{} {}{}",
            py_capitalize(&group_str(caps, "month")),
            day,
            year.map(|y| format!(", {y}")).unwrap_or_default()
        ))
    }
    let text = &replace_matches(text, &dayfirst_re, date_fn);
    let text = &replace_matches(text, &date_re, date_fn);

    let cardinal_re = re_new(&format!(
        r"(?i)\b(?P<month>{MONTH_PATTERN})\s+(?P<rest>{})\b",
        number_phrase()
    ));
    let cardinal_followers: HashSet<&str> = [
        "at", "on", "in", "is", "was", "were", "will", "would", "works", "worked", "and", "or",
        "to", "from", "by", "for", "when", "while", "before", "after", "during", "until", "of",
    ]
    .into_iter()
    .collect();
    let text_owned = text.clone();
    let cardinal = |caps: &Captures<'_>| -> Option<String> {
        let month_key = py_casefold(&group_str(caps, "month"));
        let words = split_number_words(&group_str(caps, "rest"));
        if words.is_empty() {
            return None;
        }
        if words.len() >= 2 && words[0] == "twenty" && words[1] == "twenty"
            || words[0] == "nineteen"
        {
            return None;
        }
        let ambiguous = month_key == "march" || month_key == "may";
        let month = month_index(&month_key)?;
        for day_len in [2usize, 1] {
            if words.len() < day_len {
                continue;
            }
            let day = match parse_under_hundred(&words[..day_len]) {
                Some(d) => d,
                None => continue,
            };
            if !(1..=31).contains(&day) {
                continue;
            }
            let year_words = &words[day_len..];
            let mut year: Option<i64> = None;
            if !year_words.is_empty() {
                match parse_year(&year_words.join(" ")) {
                    Some(y) => year = Some(y),
                    None => continue,
                }
            } else if ambiguous {
                continue;
            }
            let check_year = year.unwrap_or(2024);
            if day > days_in_month(check_year, month) as i64 {
                continue;
            }
            if year.is_none() {
                let whole = caps.get(0).expect("group 0");
                let follower = next_word(&text_owned[whole.end()..]);
                if let Some(follower) = follower {
                    if !cardinal_followers.contains(follower.as_str()) {
                        return None;
                    }
                }
            }
            return Some(format!(
                "{} {}{}",
                py_capitalize(&group_str(caps, "month")),
                day,
                year.map(|y| format!(", {y}")).unwrap_or_default()
            ));
        }
        None
    };
    let text = &replace_matches(text, &cardinal_re, cardinal);

    let month_year_re = re_new(&format!(
        r"(?i)\b(?P<month>{MONTH_PATTERN})\s+(?:(?P<of>of)\s+)?(?P<year>{}|\d{{4}})\b",
        number_phrase()
    ));
    let month_year_fn = |caps: &Captures<'_>| -> Option<String> {
        let year_text = group_str(caps, "year");
        let year = if py_isdigit_str(&year_text) {
            year_text.parse::<i64>().ok()?
        } else {
            let words = split_number_words(&year_text);
            let year_shaped = words.first().map(|w| w.as_str()) == Some("nineteen")
                || (words.len() >= 2 && words[0] == "two" && words[1] == "thousand")
                || (words.len() >= 2 && words[0] == "twenty" && words[1] == "twenty")
                || (words.len() == 3
                    && (words[0] == "nineteen" || words[0] == "twenty")
                    && words[1] == "oh");
            if !year_shaped {
                return None;
            }
            parse_year(&year_text)?
        };
        if !(1900..=2099).contains(&year) {
            return None;
        }
        let of = caps
            .name("of")
            .map(|_| format!(" {}", group_str(caps, "of")))
            .unwrap_or_default();
        Some(format!(
            "{}{} {}",
            py_capitalize(&group_str(caps, "month")),
            of,
            year
        ))
    };
    replace_matches(text, &month_year_re, month_year_fn)
}

fn capitalise_weekdays(text: &str) -> String {
    let re = re_new(r"(?i)\b(monday|tuesday|wednesday|thursday|friday|saturday|sunday)\b");
    sub_fn(text, &re, |caps| py_capitalize(&group_idx(caps, 0)))
}

fn capitalise_months(text: &str) -> String {
    let re = re_new(
        r"(?i)\b(january|february|april|june|july|august|september|october|november|december|monday|tuesday|wednesday|thursday|friday|saturday|sunday)\b",
    );
    sub_fn(text, &re, |caps| py_capitalize(&group_idx(caps, 0)))
}

// ---------------------------------------------------------------------------
// Identifiers (dictated digit strings under a cue)
// ---------------------------------------------------------------------------

fn normalize_identifiers(text: &str) -> String {
    let lowered = py_casefold(text);
    let cues: [&str; 12] = [
        "phone number",
        "account number",
        "reference number",
        "serial number",
        "postal code",
        "zip code",
        "access code",
        "verification code",
        "confirmation code",
        "security code",
        "confirmation number",
        "pin number",
    ];
    if !cues.iter().any(|cue| lowered.contains(cue))
        && !(lowered.contains("code is") || lowered.contains("number"))
    {
        return text.to_string();
    }
    let digit_alt = "zero|nought|one|two|three|four|five|six|seven|eight|nine|oh";
    let pattern = re_new(&format!(
        r"(?i)\b(?P<cue>{})(?P<is> is)?\s+(?P<digits>(?:{digit_alt})(?:[ ,-]+(?:{digit_alt}))+)\b",
        cues.join("|")
    ));
    fn identifier(caps: &Captures<'_>) -> Option<String> {
        let words = find_all(
            &re_new(r"[A-Za-z]+"),
            &py_casefold(&group_str(caps, "digits")),
        );
        let joined: String = words
            .iter()
            .map(|w| digits(w).unwrap_or(0).to_string())
            .collect();
        Some(format!(
            "{}{} {}",
            group_str(caps, "cue"),
            group_str(caps, "is"),
            joined
        ))
    }
    let text = &replace_matches(text, &pattern, identifier);
    let digit_no_oh = "zero|nought|one|two|three|four|five|six|seven|eight|nine";
    let run_on_guard = format!(r"(?![ ,-]+(?:{digit_alt})\b)");
    let weak_code = re_new(&format!(
        r"(?i)\b(?P<cue>(?:the\s+|my\s+)?code)(?P<is> is)\s+(?P<digits>(?:{digit_no_oh})(?:[ ,-]+(?:{digit_no_oh})){{2,}})\b{run_on_guard}"
    ));
    let text = &replace_matches(text, &weak_code, identifier);
    let weak_number = re_new(&format!(
        r"(?i)\b(?P<cue>(?:[a-z]+\s+)?number)(?P<is> is)?\s+(?P<digits>(?:{digit_no_oh})(?:[ ,-]+(?:{digit_no_oh})){{1,}})\b{run_on_guard}"
    ));
    replace_matches(text, &weak_number, identifier)
}

// ---------------------------------------------------------------------------
// Times
// ---------------------------------------------------------------------------

static SCHEDULE_CONTEXT_RE: LazyLock<Regex> = LazyLock::new(|| {
    re_new(r"(?i)\b(?:call|reminder|timer|alarm|wake|meet|meeting|appointment|schedule)\b")
});
static CUE_BEFORE_RE: LazyLock<Regex> = LazyLock::new(|| re_new(r"(?i)\b(?:at|by|for)[ \t]*$"));
static CURRENCY_AFTER_RE: LazyLock<Regex> =
    LazyLock::new(|| re_new(r"(?i)\s+(?:dollars?|pounds?|euros?)\b"));
static TIME_TRIGGER_RE: LazyLock<Regex> = LazyLock::new(|| {
    re_new(&format!(
        r"(?i)\b(?:(?:{CLOCK_HOUR})(?:\s+[a-z-]+){{0,2}}\s+(?:a\.?m\.?|p\.?m\.?|a m|p m)|(?:{CLOCK_HOUR})\s+o'clock|(?:{CLOCK_HOUR})\s+o\s+clock|(?:at|by|for)\s+(?:{CLOCK_HOUR})(?:\s+[a-z-]+){{1,2}})\b"
    ))
});
static UNSUPPORTED_CLOCK_RE: LazyLock<Regex> = LazyLock::new(|| {
    re_new(&format!(
        r"(?i)\b(?:(?:a\s+)?(?:quarter|half)\s+(?:past|to)\s+(?:{CLOCK_HOUR})(?:\s+(?:a\.?m\.?|p\.?m\.?|in\s+the\s+(?:morning|afternoon|evening)))?|half\s+(?:{CLOCK_HOUR})|(?:(?:twenty|thirty|forty|fifty)(?:\s+(?:one|two|three|four|five|six|seven|eight|nine))?|one|two|three|four|five|six|seven|eight|nine|ten|eleven|twelve|thirteen|fourteen|fifteen|sixteen|seventeen|eighteen|nineteen)(?:\s+minutes)?\s+past\s+(?:{CLOCK_HOUR})|(?:(?:twenty|thirty|forty|fifty)(?:\s+(?:one|two|three|four|five|six|seven|eight|nine))?|one|two|three|four|five|six|seven|eight|nine|ten|eleven|twelve|thirteen|fourteen|fifteen|sixteen|seventeen|eighteen|nineteen)(?:\s+minutes)?\s+to\s+(?:{CLOCK_HOUR})(?=\s+(?:a\.?m\.?|p\.?m\.?|a m|p m|in\s+the\s+(?:morning|afternoon|evening)|o'clock)\b)|(?:{CLOCK_HOUR})\s+(?:oh\s+)?(?:one|two|three|four|five|six|seven|eight|nine|ten|eleven|twelve|thirteen|fourteen|fifteen|sixteen|seventeen|eighteen|nineteen|twenty|thirty|forty|fifty)\s+in\s+the\s+(?:morning|afternoon|evening))\b"
    ))
});

/// Whether the phrase at *start* sits under a time licence (D5).
fn time_licence(text: &str, start: usize) -> bool {
    let before = &text[..start];
    let cut = ['.', '!', '?', '\n']
        .iter()
        .filter_map(|ch| before.rfind(*ch))
        .max()
        .map(|p| p as i64)
        .unwrap_or(-1);
    let segment = &before[(cut + 1) as usize..];
    if is_match(&SCHEDULE_CONTEXT_RE, segment) {
        return true;
    }
    search_range(&CUE_BEFORE_RE, segment).is_some()
}

fn in_digit_run(text: &str, caps: &Captures<'_>) -> bool {
    fn digit_words(segment: &str) -> Vec<String> {
        find_all(&re_new(r"[A-Za-z]+"), segment)
    }
    let whole = caps.get(0).expect("group 0");
    let is_digit_word = |w: &str| digits(&py_casefold(w)).is_some();
    let inside = digit_words(whole.as_str())
        .iter()
        .filter(|w| is_digit_word(w))
        .count();
    let mut count = inside;
    for word in digit_words(&text[..whole.start()]).iter().rev() {
        if is_digit_word(word.as_str()) {
            count += 1;
        } else {
            break;
        }
    }
    for word in digit_words(&text[whole.end()..]) {
        if is_digit_word(word.as_str()) {
            count += 1;
        } else {
            break;
        }
    }
    count >= 3
}

fn run_words(word: &str) -> bool {
    ones(word).is_some()
        || tens(word).is_some()
        || scales(word).is_some()
        || word == "oh"
        || word == "hundred"
}

static RUN_BEFORE_RE: LazyLock<Regex> = LazyLock::new(|| re_new(r"([A-Za-z]+|\d+)[ \t]*$"));
static RUN_AFTER_RE: LazyLock<Regex> = LazyLock::new(|| re_new(r"[ \t]*([A-Za-z]+|\d+)"));

fn run_token_is_number(token: &str) -> bool {
    py_isdigit_str(token) || run_words(&py_casefold(token))
}

fn touches_number_run(text: &str, caps: &Captures<'_>) -> bool {
    let whole = caps.get(0).expect("group 0");
    if let Some(before) = first_capture(&RUN_BEFORE_RE, &text[..whole.start()]) {
        if run_token_is_number(&group_idx(&before, 1)) {
            return true;
        }
    }
    match match_at_start(&RUN_AFTER_RE, &text[whole.end()..]) {
        Some(after) => run_token_is_number(&group_idx(&after, 1)),
        None => false,
    }
}

fn digit_run_before(text: &str, start: usize) -> bool {
    match first_capture(&RUN_BEFORE_RE, &text[..start]) {
        Some(before) => run_token_is_number(&group_idx(&before, 1)),
        None => false,
    }
}

fn digit_run_after(text: &str, end: usize) -> bool {
    match match_at_start(&RUN_AFTER_RE, &text[end..]) {
        Some(after) => run_token_is_number(&group_idx(&after, 1)),
        None => false,
    }
}

fn normalize_times(text: &str) -> String {
    let hour = CLOCK_HOUR;
    let minute = "oh[ -](?:one|two|three|four|five|six|seven|eight|nine)|zero|one|two|three|four|five|six|seven|eight|nine|ten|eleven|twelve|thirteen|fourteen|fifteen|sixteen|seventeen|eighteen|nineteen|twenty(?:[ -](?:one|two|three|four|five|six|seven|eight|nine))?|thirty(?:[ -](?:one|two|three|four|five|six|seven|eight|nine))?|forty(?:[ -](?:one|two|three|four|five|six|seven|eight|nine))?|fifty(?:[ -](?:one|two|three|four|five|six|seven|eight|nine))?";
    let schedule_pattern = re_new(&format!(r"(?i)\b(?P<hour>{hour})\s+(?P<minute>{minute})\b"));
    let mut text = text.to_string();
    if py_casefold(&text).contains("hundred hours") {
        let military = re_new(&format!(
            r"(?i)\b(?P<cue>at|by|until)\s+(?P<amount>{})\s+hundred\s+hours\b",
            number_phrase()
        ));
        let current = text.clone();
        let military_time = |caps: &Captures<'_>| -> Option<String> {
            let (a_start, _) = group_range(caps, "amount")?;
            if digit_run_before(&current, a_start) {
                return None;
            }
            let words = split_number_words(&group_str(caps, "amount"));
            let hour_value = if words.len() == 2
                && (words[0] == "oh" || words[0] == "zero" || words[0] == "nought")
            {
                digits(&words[1])
            } else {
                parse_under_hundred(&words)
            };
            let hour_value = hour_value?;
            if hour_value > 23 {
                return None;
            }
            Some(format!("{} {}:00", group_str(caps, "cue"), hour_value))
        };
        text = replace_matches(&text, &military, military_time);
    }
    if !is_match(&TIME_TRIGGER_RE, &text)
        && !(is_match(&SCHEDULE_CONTEXT_RE, &text) && is_match(&schedule_pattern, &text))
    {
        return text;
    }
    let meridiem = re_new(&format!(
        r"(?i)\b(?P<hour>{hour})(?:\s+(?P<minute>{minute}))?\s+(?P<meridiem>a\.m\.|p\.m\.|a m|p m|am|pm)(?!\w)"
    ));
    let current = text.clone();
    let explicit = |caps: &Captures<'_>| -> Option<String> {
        if touches_number_run(&current, caps) {
            return None;
        }
        let hour_value = ones(&py_casefold(&group_str(caps, "hour")))?;
        let minute_text = caps.name("minute").map(|m| m.as_str().to_string());
        let minute_value = match &minute_text {
            Some(mt) if match_at_start(&re_new(r"(?i)oh[ -]"), mt).is_some() => {
                let folded = py_casefold(mt);
                let tail: String = folded.chars().skip(3).collect();
                digits(&tail)?
            }
            Some(mt) => parse_integer_words(&split_number_words(mt))?,
            None => 0,
        };
        if minute_value >= 60 {
            return None;
        }
        let label = py_casefold(&group_str(caps, "meridiem").replace(['.', ' '], ""));
        Some(format!("{hour_value}:{minute_value:02} {label}"))
    };
    text = replace_matches(&text, &meridiem, explicit);
    let current = text.clone();
    let oclock = |caps: &Captures<'_>| -> Option<String> {
        if touches_number_run(&current, caps) {
            return None;
        }
        Some(format!(
            "{}:00",
            ones(&py_casefold(&group_str(caps, "hour")))?
        ))
    };
    text = replace_matches(
        &text,
        &re_new(&format!(r"(?i)\b(?P<hour>{hour})\s+o'clock\b")),
        oclock,
    );
    let current = text.clone();
    let oclock2 = |caps: &Captures<'_>| -> Option<String> {
        if touches_number_run(&current, caps) {
            return None;
        }
        Some(format!(
            "{}:00",
            ones(&py_casefold(&group_str(caps, "hour")))?
        ))
    };
    text = replace_matches(
        &text,
        &re_new(&format!(r"(?i)\b(?P<hour>{hour})\s+o\s+clock\b")),
        oclock2,
    );
    let cue_pattern = re_new(&format!(
        r"(?i)\b(?P<cue>at|by|for)\s+(?P<hour>{hour})\s+(?P<minute>{minute})\b"
    ));
    let current = text.clone();
    let cued = |caps: &Captures<'_>| -> Option<String> {
        if touches_number_run(&current, caps) {
            return None;
        }
        let whole = caps.get(0).expect("group 0");
        if match_at_start(&CURRENCY_AFTER_RE, &current[whole.end()..]).is_some() {
            return None;
        }
        if in_digit_run(&current, caps) {
            return None;
        }
        let minute_value = parse_integer_words(&split_number_words(&group_str(caps, "minute")))?;
        if minute_value >= 60 {
            return None;
        }
        Some(format!(
            "{} {}:{:02}",
            group_str(caps, "cue"),
            ones(&py_casefold(&group_str(caps, "hour")))?,
            minute_value
        ))
    };
    text = replace_matches(&text, &cue_pattern, cued);
    let current = text.clone();
    let scheduled = |caps: &Captures<'_>| -> Option<String> {
        if touches_number_run(&current, caps) {
            return None;
        }
        let whole = caps.get(0).expect("group 0");
        if match_at_start(&CURRENCY_AFTER_RE, &current[whole.end()..]).is_some() {
            return None;
        }
        if in_digit_run(&current, caps) {
            return None;
        }
        if !time_licence(&current, whole.start()) {
            return None;
        }
        let minute_value = parse_integer_words(&split_number_words(&group_str(caps, "minute")))?;
        if minute_value >= 60 {
            return None;
        }
        Some(format!(
            "{}:{:02}",
            ones(&py_casefold(&group_str(caps, "hour")))?,
            minute_value
        ))
    };
    replace_matches(&text, &schedule_pattern, scheduled)
}

// ---------------------------------------------------------------------------
// Money, fractions, dozen, percent, temperature
// ---------------------------------------------------------------------------

fn normalize_money_units(text: &str) -> String {
    let lowered = py_casefold(text);
    if ![
        "half", "quarter", "third", "dozen", "dollar", "pound", "euro", "percent", "per cent",
        "degrees",
    ]
    .iter()
    .any(|cue| lowered.contains(cue))
    {
        return text.to_string();
    }
    let mut text = text.to_string();
    if ["half", "quarter", "third"]
        .iter()
        .any(|cue| lowered.contains(cue))
    {
        // (pattern, template) or (pattern, closure) — closures encoded
        // by index in the second table below.
        let template_fractions: &[(&str, &str)] = &[
            (
                r"\bhalf (?:a|an) (?P<unit>cup|hour|mile|inch|foot|teaspoon)\b",
                r"1/2 \g<unit>",
            ),
            (
                r"\bone half (?P<unit>cup|hour|mile|inch|foot|teaspoon)\b",
                r"1/2 \g<unit>",
            ),
            (
                r"\ba half (?P<unit>cup|hour|mile|inch|foot|teaspoon)\b",
                r"1/2 \g<unit>",
            ),
            (
                r"\ba quarter (?P<unit>cup|hour|mile|inch|foot|teaspoon)\b",
                r"1/4 \g<unit>",
            ),
            (
                r"\bone third of the (?P<unit>bottle|cup|container)\b",
                r"1/3 of the \g<unit>",
            ),
            (
                r"\btwo thirds of a (?P<unit>teaspoon|cup|bottle)\b",
                r"2/3 of a \g<unit>",
            ),
            (
                r"\b(?:one quarter|a quarter|quarter) of (?P<art>a|an) (?P<unit>cup|hour|mile|inch|foot|teaspoon|ounce)\b",
                r"1/4 of \g<art> \g<unit>",
            ),
            (
                r"\bone quarter (?P<unit>cup|hour|mile|inch|foot|teaspoon|ounce)\b",
                r"1/4 \g<unit>",
            ),
            (
                r"\ba third of (?P<art>a|the) (?P<unit>bottle|cup|container|teaspoon)\b",
                r"1/3 of \g<art> \g<unit>",
            ),
            (
                r"\ba third (?P<unit>bottle|cup|container|teaspoon)\b",
                r"1/3 \g<unit>",
            ),
            (r"\b(?:a|one) third of an hour\b", r"1/3 of an hour"),
            (
                r"\b(?:one half|a half|half) of (?P<art>a|the) (?P<unit>cup|hour|mile|inch|foot|teaspoon)\b",
                r"1/2 of \g<art> \g<unit>",
            ),
            (
                r"\b(?:one half|a half|half) of an (?P<unit>hour|inch)\b",
                r"1/2 of an \g<unit>",
            ),
        ];
        for (pattern, template) in template_fractions {
            let re = re_new(&format!("(?i){pattern}"));
            text = sub_template(&text, &re, template);
        }
        let three_quarters = re_new(
            r"(?i)\bthree quarters(?P<of> of a)? (?P<unit>cup|hour|mile|inch|foot|teaspoon)\b",
        );
        text = sub_fn(&text, &three_quarters, |caps| {
            format!("3/4{} {}", group_str(caps, "of"), group_str(caps, "unit"))
        });
        let thirds_of = re_new(
            r"(?i)\b(?P<num>one|two) thirds? of (?P<art>a|the) (?P<unit>bottle|cup|container|teaspoon)\b",
        );
        text = sub_fn(&text, &thirds_of, |caps| {
            format!(
                "{}/3 of {} {}",
                ones(&py_casefold(&group_str(caps, "num"))).unwrap_or(0),
                group_str(caps, "art"),
                group_str(caps, "unit")
            )
        });
        let thirds_bare =
            re_new(r"(?i)\b(?P<num>one|two) thirds? (?P<unit>bottle|cup|container|teaspoon)\b");
        text = sub_fn(&text, &thirds_bare, |caps| {
            format!(
                "{}/3 {}",
                ones(&py_casefold(&group_str(caps, "num"))).unwrap_or(0),
                group_str(caps, "unit")
            )
        });
        let and_a_half = re_new(
            r"(?i)\b(?P<whole>one|two|three|four|five|six|seven|eight|nine|ten) and a half (?P<unit>yards?|liters?|metres?|meters?|miles?|hours?|cups?)\b",
        );
        text = sub_fn(&text, &and_a_half, |caps| {
            format!(
                "{}.5 {}",
                ones(&py_casefold(&group_str(caps, "whole"))).unwrap_or(0),
                group_str(caps, "unit")
            )
        });
        fn money_half(caps: &Captures<'_>) -> String {
            let currency = py_casefold(&group_str(caps, "currency"));
            let name = currency.trim_end_matches('s');
            let symbol = match name {
                "dollar" => "$",
                "pound" => "£",
                _ => "€",
            };
            let whole = group_str(caps, "whole");
            if whole.is_empty() {
                return format!("{symbol}0.5");
            }
            let value = if py_casefold(&whole) == "a" {
                1
            } else {
                ones(&py_casefold(&whole)).unwrap_or(0)
            };
            format!("{symbol}{value}.50")
        }
        let mh1 = re_new(
            r"(?i)\b(?P<whole>one|two|three|four|five|six|seven|eight|nine|ten) and a half (?P<currency>dollars?|pounds?|euros?)\b",
        );
        text = sub_fn(&text, &mh1, money_half);
        let mh2 = re_new(
            r"(?i)\b(?P<whole>a|one|two|three|four|five|six|seven|eight|nine|ten) (?P<currency>dollars?|pounds?|euros?) and a half\b",
        );
        text = sub_fn(&text, &mh2, money_half);
        let mh3 = re_new(r"(?i)\bhalf an? (?P<currency>dollars?|pounds?|euros?)\b(?P<whole>)");
        text = sub_fn(&text, &mh3, money_half);
        let tq = re_new(r"(?i)\bthree quarters of an (?P<unit>inch|hour|ounce)\b");
        text = sub_template(&text, &tq, r"3/4 of an \g<unit>");
        let oh = re_new(r"(?i)\bone half a (?P<unit>case|cup|bottle|mile|hour)\b");
        text = sub_template(&text, &oh, r"1/2 a \g<unit>");
        let scale_re = re_new(
            r"(?i)\b(?P<frac>three quarters|half|a half|quarter|a quarter|one quarter)(?:\s+of)?\s+(?:an?\s+)?(?P<scale>million|billion)\b(?:\s+(?P<currency>dollars?|euros?|pounds?)\b)?",
        );
        let current = text.clone();
        let scale_fraction = |caps: &Captures<'_>| -> Option<String> {
            let whole = caps.get(0).expect("group 0");
            if digit_run_before(&current, whole.start()) {
                return None;
            }
            let phrase = py_casefold(&group_str(caps, "frac"))
                .split_whitespace()
                .collect::<Vec<_>>()
                .join(" ");
            let value = if phrase.starts_with("three") {
                "0.75"
            } else if phrase.contains("half") {
                "0.5"
            } else {
                "0.25"
            };
            let symbol = match py_casefold(&group_str(caps, "currency")).trim_end_matches('s') {
                "dollar" => "$",
                "euro" => "€",
                "pound" => "£",
                _ => "",
            };
            Some(format!("{symbol}{value} {}", group_str(caps, "scale")))
        };
        text = replace_matches(&text, &scale_re, scale_fraction);
    }

    if lowered.contains("dozen") {
        fn dozen_sub(text: &str, re: &Regex, render: &dyn Fn(&Captures<'_>) -> String) -> String {
            let current = text.to_string();
            sub_fn(text, re, |caps| {
                let whole = caps.get(0).expect("group 0");
                if digit_run_before(&current, whole.start()) {
                    whole.as_str().to_string()
                } else {
                    render(caps)
                }
            })
        }
        let one_half_dozen = re_new(
            r"(?i)\b(?P<whole>one|two|three|four|five|six|seven|eight|nine|ten) and a half dozen (?P<item>(?!times\b)[A-Za-z]+)\b",
        );
        text = dozen_sub(&text, &one_half_dozen, &|caps| {
            format!(
                "{} {}",
                ones(&py_casefold(&group_str(caps, "whole"))).unwrap_or(0) * 12 + 6,
                group_str(caps, "item")
            )
        });
        let half_dozen = re_new(r"(?i)\bhalf a dozen (?P<item>(?!times\b)[A-Za-z]+)\b");
        text = dozen_sub(&text, &half_dozen, &|caps| {
            format!("6 {}", group_str(caps, "item"))
        });
        let a_half_dozen = re_new(r"(?i)\ba half dozen (?P<item>(?!times\b)[A-Za-z]+)\b");
        text = dozen_sub(&text, &a_half_dozen, &|caps| {
            format!("6 {}", group_str(caps, "item"))
        });
        let dozen_re = re_new(
            r"(?i)\b(?P<count>a|one|two|three|four|five|six|seven|eight|nine|ten) dozen (?P<item>(?!times\b)[A-Za-z]+)\b",
        );
        let current = text.clone();
        let dozen_fn = |caps: &Captures<'_>| -> Option<String> {
            let whole = caps.get(0).expect("group 0");
            if digit_run_before(&current, whole.start()) {
                return None;
            }
            let multiplier = py_casefold(&group_str(caps, "count"));
            let value = if multiplier == "a" || multiplier == "one" {
                1
            } else {
                ones(&multiplier)?
            };
            Some(format!("{} {}", value * 12, group_str(caps, "item")))
        };
        text = replace_matches(&text, &dozen_re, dozen_fn);
    }

    let currency_re = re_new(&format!(
        r"(?i)(?<!\w)(?!and\b)(?P<number>{})\s+(?:(?P<qualifier>US|U\.S\.|United States|Canadian|British)\s+)?(?P<currency>dollars?|pounds?|euros?)(?:\s+(?:and\s+)?(?P<cents>{})\s+(?:cents?|pence)|\s+(?P<bare>{})(?=\s*(?:[.,!?;:]|$)|\s+(?:each|per|please|total|only|exactly|back|now|today|for|to)\b))?\b",
        number_phrase(),
        number_phrase(),
        UNDER_HUNDRED_PHRASE
    ));
    fn amount(text: &str, caps: &Captures<'_>) -> Option<String> {
        let (_, _) = group_range(caps, "number")?;
        let (n_start, _) = group_range(caps, "number")?;
        if digit_run_before(text, n_start) {
            return None;
        }
        let mut rendered = parse_number(&group_str(caps, "number"))?;
        let prefix_start = n_start.saturating_sub(24);
        let prefix = py_casefold(&text[prefix_start..caps.get(0).expect("group 0").start()]);
        let currency_name_full = py_casefold(&group_str(caps, "currency"));
        let currency_name = currency_name_full.trim_end_matches('s');
        let qualifier = py_casefold(&group_str(caps, "qualifier")).replace('.', "");
        if currency_name == "pound" && qualifier != "british" {
            let weigh_re = re_new(r"(?:weigh|weighs|weighed|weight|scale reads)\s*$");
            if search_range(&weigh_re, &prefix).is_some() {
                return Some(format!("{} {}", rendered, group_str(caps, "currency")));
            }
            let whole = caps.get(0).expect("group 0");
            let baby_re = re_new(r"\bbaby\s+(?:is|was)\s*$");
            if match_at_start(&re_new(r"\s+of\b"), &text[whole.end()..]).is_some()
                || search_range(&baby_re, &prefix).is_some()
            {
                return Some(format!("{} {}", rendered, group_str(caps, "currency")));
            }
        }
        let symbol = match currency_name {
            "euro" => "€".to_string(),
            "pound" => "£".to_string(),
            _ => {
                if qualifier == "us" || qualifier == "united states" {
                    "US$".to_string()
                } else if qualifier == "canadian" {
                    "CA$".to_string()
                } else {
                    "$".to_string()
                }
            }
        };
        let cents_text = caps.name("cents").map(|m| m.as_str().to_string());
        let mut bare_applied = false;
        if let Some(cents_text) = cents_text {
            let cents = parse_number(&cents_text)?;
            if !py_isdigit_str(&cents) {
                return None;
            }
            let cents_value: i64 = cents.parse().ok()?;
            if cents_value >= 100 {
                return None;
            }
            rendered = format!("{rendered}.{cents_value:02}");
        } else if let Some(bare_text) = caps.name("bare").map(|m| m.as_str().to_string()) {
            let bare = parse_number(&bare_text);
            if let Some(bare) = bare {
                if py_isdigit_str(&bare) && bare.parse::<i64>().unwrap_or(100) < 100 {
                    rendered = format!("{rendered}.{:02}", bare.parse::<i64>().unwrap_or(0));
                    bare_applied = true;
                }
            }
            let _ = bare_applied;
        } else if match_at_start(&re_new(r"-?[1-9]\d*\.\d"), &rendered)
            .map(|caps| group_idx(&caps, 0) == rendered)
            .unwrap_or(false)
        {
            rendered = format!("{rendered}0");
        }
        if let Some(stripped) = rendered.strip_prefix('-') {
            return Some(format!("-{symbol}{stripped}"));
        }
        Some(format!("{symbol}{rendered}"))
    }
    if ["dollar", "pound", "euro"]
        .iter()
        .any(|cue| lowered.contains(cue))
    {
        let article_re = re_new(&format!(
            r"(?i)(?<!\w)a\s+(?P<currency>dollars?|pounds?|euros?)(?:\s+(?:and\s+)?(?P<cents>{})\s+(?:cents?|pence)|\s+(?P<bare>{})(?=\s*(?:[.,!?;:]|$)|\s+(?:each|per|please|total|only|exactly|back|now|today|for|to)\b))\b",
            UNDER_HUNDRED_PHRASE, UNDER_HUNDRED_PHRASE
        ));
        let article_amount = |caps: &Captures<'_>| -> Option<String> {
            let cents_text = caps
                .name("cents")
                .map(|m| m.as_str().to_string())
                .or_else(|| caps.name("bare").map(|m| m.as_str().to_string()));
            let cents = parse_number(cents_text.as_deref()?)?;
            if !py_isdigit_str(&cents) {
                return None;
            }
            let cents_value: i64 = cents.parse().ok()?;
            if cents_value >= 100 {
                return None;
            }
            let symbol = match py_casefold(&group_str(caps, "currency")).trim_end_matches('s') {
                "dollar" => "$",
                "pound" => "£",
                _ => "€",
            };
            Some(format!("{symbol}1.{cents_value:02}"))
        };
        text = replace_matches(&text, &article_re, article_amount);
        let current = text.clone();
        text = replace_matches(&text, &currency_re, |caps| amount(&current, caps));
    }

    if lowered.contains("percent") || lowered.contains("per cent") {
        let percent_re = re_new(&format!(
            r"(?i)(?<!\w)(?P<number>{}\s+and\s+a\s+half|half\s+a|a\s+half|{})\s+(?:percent|per\s+cent)\b",
            number_phrase(),
            number_phrase()
        ));
        let current = text.clone();
        let percent = |caps: &Captures<'_>| -> Option<String> {
            let (n_start, _) = group_range(caps, "number")?;
            if digit_run_before(&current, n_start) {
                return None;
            }
            let mut phrase = group_str(caps, "number");
            let folded_phrase = py_casefold(&phrase)
                .replace('-', " ")
                .split_whitespace()
                .collect::<Vec<_>>()
                .join(" ");
            if folded_phrase == "half a" || folded_phrase == "a half" {
                return Some("0.5%".to_string());
            }
            let half_tail = re_new(r"(.+?)\s+and\s+a\s+half");
            if let Some(tail_caps) = match_at_start(&half_tail, &folded_phrase) {
                if group_idx(&tail_caps, 0) == folded_phrase {
                    let base = parse_number(&group_idx(&tail_caps, 1))?;
                    if is_match(&re_new(r"^-?[\d,]+$"), &base) {
                        return Some(format!("{base}.5%"));
                    }
                    return None;
                }
            }
            let mut conjunction = String::new();
            if py_casefold(&phrase).starts_with("and ") {
                conjunction = phrase[..4].to_string();
                phrase = phrase[4..].to_string();
            }
            let mut article = String::new();
            if py_casefold(&phrase).starts_with("a ")
                && !py_casefold(&phrase).starts_with("a hundred")
            {
                article = phrase[..2].to_string();
                phrase = phrase[2..].to_string();
            }
            let value = parse_number(&phrase)?;
            Some(format!("{conjunction}{article}{value}%"))
        };
        text = replace_matches(&text, &percent_re, percent);
    }

    if lowered.contains("degrees") {
        let temperature_re = re_new(&format!(
            r"(?i)(?<!\w)(?P<number>{})\s+degrees\s+(?P<scale>Celsius|Fahrenheit)\b",
            number_phrase()
        ));
        let current = text.clone();
        let temperature = |caps: &Captures<'_>| -> Option<String> {
            let (n_start, _) = group_range(caps, "number")?;
            if digit_run_before(&current, n_start) {
                return None;
            }
            let value = parse_number(&group_str(caps, "number"))?;
            Some(format!(
                "{}{}",
                value,
                if py_casefold(&group_str(caps, "scale")) == "celsius" {
                    "°C"
                } else {
                    "°F"
                }
            ))
        };
        text = replace_matches(&text, &temperature_re, temperature);
    }
    text
}

// ---------------------------------------------------------------------------
// Ordinals
// ---------------------------------------------------------------------------

const ORDINAL_FIXED_COMPOUNDS: &[(&str, &str)] = &[
    ("first", "name"),
    ("second", "hand"),
    ("third", "party"),
    ("third", "world"),
    ("first", "lady"),
    ("first", "responders"),
    ("fifth", "wheel"),
    ("first", "aid"),
    ("second", "language"),
    ("second", "nature"),
    ("first", "impression"),
    ("first", "responder"),
    ("third", "wheel"),
    ("first", "world"),
    ("second", "world"),
    ("sixth", "sense"),
    ("eleventh", "hour"),
];

const ORDINAL_DETERMINERS: [&str; 11] = [
    "the", "my", "our", "your", "his", "her", "their", "a", "an", "this", "that",
];

fn ordinal_non_noun_followers() -> HashSet<String> {
    let mut set: HashSet<String> = [
        "i", "me", "you", "he", "him", "she", "it", "we", "us", "they", "them", "who", "whom",
        "whose", "which", "what", "one", "am", "is", "are", "was", "were", "be", "been", "being",
        "have", "has", "had", "do", "does", "did", "can", "could", "may", "might", "must", "shall",
        "should", "will", "would", "and", "or", "but", "so", "then", "because", "although",
        "though", "if", "unless", "until", "when", "while", "as", "to", "for", "from", "of", "in",
        "on", "at", "by", "with", "into", "than", "buy", "call", "check", "compare", "draft",
        "open", "pack", "review", "send", "write", "think", "thought", "say", "said", "go", "wait",
    ]
    .iter()
    .map(|s| s.to_string())
    .collect();
    for word in [
        "zero",
        "nought",
        "one",
        "two",
        "three",
        "four",
        "five",
        "six",
        "seven",
        "eight",
        "nine",
        "ten",
        "eleven",
        "twelve",
        "thirteen",
        "fourteen",
        "fifteen",
        "sixteen",
        "seventeen",
        "eighteen",
        "nineteen",
        "twenty",
        "thirty",
        "forty",
        "fifty",
        "sixty",
        "seventy",
        "eighty",
        "ninety",
    ] {
        set.insert(word.to_string());
    }
    for word in ORDINAL_ATOM.split('|') {
        set.insert(word.to_string());
    }
    set
}

fn normalize_ordinals(text: &str) -> String {
    if search_range(&re_new(&format!(r"(?i)\b(?:{ORDINAL_ATOM})\b")), text).is_none() {
        return text.to_string();
    }
    let pattern = re_new(&format!(
        r"(?i)(?<![\w-])(?P<ordinal>{})(?![\w-])",
        ordinal_phrase()
    ));
    let followers = ordinal_non_noun_followers();

    fn context_ok(
        text: &str,
        start: usize,
        end: usize,
        first_word: &str,
        followers: &HashSet<String>,
    ) -> bool {
        let following = &text[end..];
        let prior = &text[..start];
        let determiner = first_capture(&re_new(r"(?i)\b([A-Za-z]+)\s+$"), prior);
        let follower = match_at_start(&re_new(r"\s+([A-Za-z][A-Za-z'-]*)\b"), following);
        if let Some(f) = &follower {
            let pair = (first_word, py_casefold(&group_idx(f, 1)));
            if ORDINAL_FIXED_COMPOUNDS.contains(&(pair.0, pair.1.as_str())) {
                return false;
            }
        }
        let determined_quantity = determiner.is_some()
            && ORDINAL_DETERMINERS.contains(
                &py_casefold(&group_idx(determiner.as_ref().expect("checked"), 1)).as_str(),
            )
            && follower.is_some()
            && !followers.contains(&py_casefold(&group_idx(
                follower.as_ref().expect("checked"),
                1,
            )))
            && !group_idx(follower.as_ref().expect("checked"), 1)
                .chars()
                .next()
                .map(|c| c.is_uppercase())
                .unwrap_or(false);
        let conservative_fallback = match_at_start(
            &re_new(r"(?i)(?:\s+[A-Za-z]+){0,2}\s+(?:place|time|position|shipment|truck|attempt|row|item|proof|page|week|order|line|century)\b"),
            following,
        )
        .is_some()
            || match_at_start(&re_new(r"(?i)\s+of\b"), following).is_some()
            || (search_range(&re_new(r"(?i)\bby(?:\s+the)?\s*$"), prior).is_some()
                && match_at_start(&re_new(r"\s*(?:[.,!?]|$)"), following).is_some());
        determined_quantity || conservative_fallback
    }

    let current = text.to_string();
    let followers_ref = &followers;
    let ordinal = |caps: &Captures<'_>| -> Option<String> {
        let whole = caps.get(0).expect("group 0");
        if current[whole.end()..].trim_start().starts_with(',') {
            return None;
        }
        if match_at_start(&re_new(r"[ \t]+(?:oh\b|\d)"), &current[whole.end()..]).is_some() {
            return None;
        }
        let ordinal_text = group_str(caps, "ordinal");
        let first_word = py_casefold(&ordinal_text)
            .replace('-', " ")
            .split_whitespace()
            .next()
            .unwrap_or("")
            .to_string();
        if !context_ok(
            &current,
            whole.start(),
            whole.end(),
            &first_word,
            followers_ref,
        ) {
            return None;
        }
        ordinal_value(&ordinal_text).map(ordinal_render)
    };
    let compound = re_new(&format!(
        r"(?i)(?<![\w-])(?P<cardinal>{})\s+(?:and\s+)?(?P<unit>first|second|third|fourth|fifth|sixth|seventh|eighth|ninth)(?![\w-])",
        number_phrase()
    ));
    let compound_ordinal = |caps: &Captures<'_>| -> Option<String> {
        let whole = caps.get(0).expect("group 0");
        if current[whole.end()..].trim_start().starts_with(',') {
            return None;
        }
        let words = split_number_words(&group_str(caps, "cardinal"));
        let base = parse_integer_words(&words)?;
        if base % 100 != 0 || !(100..=900).contains(&base) {
            return None;
        }
        if !context_ok(
            &current,
            whole.start(),
            whole.end(),
            &py_casefold(&group_str(caps, "unit")),
            followers_ref,
        ) {
            return None;
        }
        Some(ordinal_render(
            base + numbers::ordinals(&py_casefold(&group_str(caps, "unit")))?,
        ))
    };
    let text = &replace_matches(text, &compound, compound_ordinal);
    replace_matches(text, &pattern, ordinal)
}

// ---------------------------------------------------------------------------
// Class years, decades, years
// ---------------------------------------------------------------------------

const YEAR_TAIL_FUNCTION_WORDS: [&str; 24] = [
    "the", "a", "an", "to", "from", "in", "on", "at", "was", "were", "is", "are", "it", "this",
    "that", "and", "or", "but", "when", "then", "we", "they", "he", "she",
];

fn normalize_class_years(text: &str) -> String {
    if !py_casefold(text).contains("class of") {
        return text.to_string();
    }
    let pattern = re_new(&format!(
        r"(?i)\b(?P<cue>class\s+of)\s+(?P<year>{})\b",
        number_phrase()
    ));
    let current = text.to_string();
    let class_year = |caps: &Captures<'_>| -> Option<String> {
        let words = split_number_words(&group_str(caps, "year"));
        let value = parse_year(&group_str(caps, "year"))?;
        if words.len() >= 2
            && words[0] == "two"
            && words[1] == "thousand"
            && !words.iter().any(|w| w == "and")
        {
            let tail_words: Vec<String> =
                words[2..].iter().filter(|w| *w != "and").cloned().collect();
            if let Some(tail) = parse_integer_words(&tail_words) {
                if (1..10).contains(&tail) {
                    let whole = caps.get(0).expect("group 0");
                    if let Some(follower) = next_word(&current[whole.end()..]) {
                        if !YEAR_TAIL_FUNCTION_WORDS.contains(&follower.as_str()) {
                            return None;
                        }
                    }
                }
            }
        }
        Some(format!("{} {}", group_str(caps, "cue"), value))
    };
    replace_matches(text, &pattern, class_year)
}

fn normalize_decades(text: &str) -> String {
    if search_range(
        &re_new(r"(?i)\b(?:eighteen|nineteen|twenty)\s+(?:\w+ties|hundreds)\b"),
        text,
    )
    .is_none()
    {
        return text.to_string();
    }
    fn century(word: &str) -> i64 {
        match py_casefold(word).as_str() {
            "eighteen" => 18,
            "nineteen" => 19,
            _ => 20,
        }
    }
    fn decade_value(word: &str) -> i64 {
        match py_casefold(word).as_str() {
            "twenties" => 20,
            "thirties" => 30,
            "forties" => 40,
            "fifties" => 50,
            "sixties" => 60,
            "seventies" => 70,
            "eighties" => 80,
            _ => 90,
        }
    }
    let dec_re = re_new(
        r"(?i)\b(?P<cent>eighteen|nineteen|twenty)\s+(?P<dec>twenties|thirties|forties|fifties|sixties|seventies|eighties|nineties)\b",
    );
    let text = &sub_fn(text, &dec_re, |caps| {
        format!(
            "{}s",
            century(&group_str(caps, "cent")) * 100 + decade_value(&group_str(caps, "dec"))
        )
    });
    let hund_re = re_new(r"(?i)\b(?P<cent>eighteen|nineteen|twenty)\s+hundreds\b");
    sub_fn(text, &hund_re, |caps| {
        format!("{}00s", century(&group_str(caps, "cent")))
    })
}

fn normalize_years(text: &str) -> String {
    if search_range(
        &re_new(r"(?i)\b(?:year|in|from|on|since|until|by|before|after|during)\b"),
        text,
    )
    .is_none()
    {
        return text.to_string();
    }
    let pattern = re_new(&format!(
        r"(?i)\b(?P<cue>year(?:\s+is)?|in|from|on|since|until|by|before|after|during)\s+(?P<year>{})\b",
        number_phrase()
    ));
    let current = text.to_string();
    let year_fn = |caps: &Captures<'_>| -> Option<String> {
        let year_text = group_str(caps, "year");
        let words = split_number_words(&year_text);
        let whole = caps.get(0).expect("group 0");
        let cue = group_str(caps, "cue");
        let value: Option<i64> = if words.len() == 3
            && (words[0] == "nineteen" || words[0] == "twenty")
            && words[1] == "oh"
        {
            let value = parse_year(&year_text)?;
            if py_casefold(&cue).starts_with("year") {
                return Some(format!("{cue} {value}"));
            }
            let follower = next_word(&current[whole.end()..]);
            match follower {
                None => return Some(format!("{cue} {value}")),
                Some(f) if YEAR_TAIL_FUNCTION_WORDS.contains(&f.as_str()) => {
                    return Some(format!("{cue} {value}"));
                }
                _ => return None,
            }
        } else if py_casefold(&cue).starts_with("year") {
            parse_year(&year_text)
        } else if words.len() >= 2 && (words[0] == "nineteen" || words[0] == "twenty") {
            let tail = parse_integer_words(&words[1..]);
            match tail {
                Some(t) if t >= 10 => parse_year(&year_text),
                _ => None,
            }
        } else if let Some(split) = split_year(&words) {
            Some(split)
        } else if words.len() >= 2 && words[0] == "two" && words[1] == "thousand" && {
            let after = &current[whole.end()..];
            let tail_words: Vec<String> =
                words[2..].iter().filter(|w| *w != "and").cloned().collect();
            let tail = parse_integer_words(&tail_words);
            match_at_start(&re_new(r"\s*(?:[.,!?]|$)"), after).is_some()
                || words.iter().any(|w| w == "and")
                || matches!(tail, Some(t) if t >= 10)
                || (matches!(tail, Some(t) if (1..10).contains(&t))
                    && next_word(after)
                        .map(|f| YEAR_TAIL_FUNCTION_WORDS.contains(&f.as_str()))
                        .unwrap_or(false))
        } {
            parse_year(&year_text)
        } else {
            None
        };
        value.map(|v| format!("{cue} {v}"))
    };
    replace_matches(text, &pattern, year_fn)
}

// ---------------------------------------------------------------------------
// Ranges, version/score
// ---------------------------------------------------------------------------

fn normalize_ranges(text: &str) -> String {
    if search_range(&re_new(r"(?i)\b(?:between|to|through|or)\b"), text).is_none() {
        return text.to_string();
    }
    fn pounds_are_weight(text: &str, caps: &Captures<'_>) -> bool {
        let whole = caps.get(0).expect("group 0");
        let prefix = py_casefold(&text[whole.start().saturating_sub(24)..whole.start()]);
        match_at_start(&re_new(r"\s+of\b"), &text[whole.end()..]).is_some()
            || search_range(
                &re_new(r"(?:weigh|weighs|weighed|weight|scale reads)\s*$"),
                &prefix,
            )
            .is_some()
            || search_range(&re_new(r"\bbaby\s+(?:is|was)\s*$"), &prefix).is_some()
    }
    let or_currency = re_new(&format!(
        r"(?i)\b(?P<left>{})\s+or\s+(?P<right>{})\s+(?P<currency>dollars|euros|pounds)\b",
        number_phrase(),
        number_phrase()
    ));
    let current = text.to_string();
    let or_range = |caps: &Captures<'_>| -> Option<String> {
        let (l_start, _) = group_range(caps, "left")?;
        let (_, r_end) = group_range(caps, "right")?;
        if digit_run_before(&current, l_start) || digit_run_after(&current, r_end) {
            return None;
        }
        let left = parse_number(&group_str(caps, "left"))?;
        let right = parse_number(&group_str(caps, "right"))?;
        if py_casefold(&group_str(caps, "currency")) == "pounds"
            && pounds_are_weight(&current, caps)
        {
            return None;
        }
        let symbol = match py_casefold(&group_str(caps, "currency")).as_str() {
            "dollars" => "$",
            "euros" => "€",
            _ => "£",
        };
        Some(format!("{symbol}{left} or {symbol}{right}"))
    };
    let text = &replace_matches(text, &or_currency, or_range);
    let between = re_new(&format!(
        r"(?i)\b(?P<cue>between)\s+(?P<left>{})\s+and\s+(?P<right>{})(?:\s+(?P<currency>dollars|euros|pounds)|\s+(?P<percent>percent|per\s+cent))?\b",
        number_phrase(),
        number_phrase()
    ));
    let current = text.clone();
    let between_range = |caps: &Captures<'_>| -> Option<String> {
        let (l_start, _) = group_range(caps, "left")?;
        let (_, r_end) = group_range(caps, "right")?;
        if digit_run_before(&current, l_start) || digit_run_after(&current, r_end) {
            return None;
        }
        let left = parse_number(&group_str(caps, "left"))?;
        let right = parse_number(&group_str(caps, "right"))?;
        let currency = py_casefold(&group_str(caps, "currency"));
        if !currency.is_empty() {
            if currency == "pounds" && pounds_are_weight(&current, caps) {
                return None;
            }
            let symbol = match currency.as_str() {
                "dollars" => "$",
                "euros" => "€",
                _ => "£",
            };
            return Some(format!(
                "{} {symbol}{left} and {symbol}{right}",
                group_str(caps, "cue")
            ));
        }
        if caps.name("percent").is_some() {
            return Some(format!("{} {left}% and {right}%", group_str(caps, "cue")));
        }
        Some(format!("{} {left} and {right}", group_str(caps, "cue")))
    };
    let text = &replace_matches(text, &between, between_range);
    let pattern = re_new(&format!(
        r"(?i)(?<!\w)(?P<left>{})\s+(?P<connector>to|through)\s+(?P<right>{})(?P<percent>\s+percent)?\b",
        number_phrase(),
        number_phrase()
    ));
    let current = text.clone();
    let value_range = |caps: &Captures<'_>| -> Option<String> {
        let (l_start, _) = group_range(caps, "left")?;
        let (_, r_end) = group_range(caps, "right")?;
        if digit_run_before(&current, l_start) || digit_run_after(&current, r_end) {
            return None;
        }
        let left = parse_number(&group_str(caps, "left"))?;
        let right = parse_number(&group_str(caps, "right"))?;
        if caps.name("percent").is_some() {
            return Some(format!("{left}% {} {right}%", group_str(caps, "connector")));
        }
        if py_casefold(&group_str(caps, "left")).starts_with("two thousand")
            && py_casefold(&group_str(caps, "right")).starts_with("two thousand")
        {
            let whole = caps.get(0).expect("group 0");
            if search_range(
                &re_new(r"(?i)(?:^|\s)(?:in|from|on|year)\s*$"),
                &current[..whole.start()],
            )
            .is_some()
            {
                return Some(format!(
                    "{} {} {}",
                    left.replace(',', ""),
                    group_str(caps, "connector"),
                    right.replace(',', "")
                ));
            }
        }
        Some(format!("{left} {} {right}", group_str(caps, "connector")))
    };
    replace_matches(text, &pattern, value_range)
}

fn normalize_version_score(text: &str) -> String {
    let lowered = py_casefold(text);
    if !lowered.contains("version") && !lowered.contains("score") {
        return text.to_string();
    }
    let version_re = re_new(&format!(
        r"(?i)\b(?P<cue>version)\s+(?P<number>{})\b",
        number_phrase()
    ));
    let current = text.to_string();
    let version = |caps: &Captures<'_>| -> Option<String> {
        let (_, n_end) = group_range(caps, "number")?;
        if digit_run_after(&current, n_end) {
            return None;
        }
        let mut value = parse_number(&group_str(caps, "number"));
        if value.is_none() {
            let _parts: Vec<&str> = py_casefold(&group_str(caps, "number"))
                .split(" point ")
                .collect();
            // Python splits on the regex \s+point\s+; approximate with
            // a whitespace-normalised split (phrases are single-spaced
            // here because the number phrase matched [ -]+ joins).
            let folded = py_casefold(&group_str(caps, "number"));
            let parts: Vec<String> = {
                let re = re_new(r"\s+point\s+");
                let mut out = Vec::new();
                let mut cursor = 0;
                for m in re.find_iter(&folded) {
                    let m = m.expect("find");
                    out.push(folded[cursor..m.start()].to_string());
                    cursor = m.end();
                }
                out.push(folded[cursor..].to_string());
                out
            };
            let _ = parts;
            if parts.len() >= 2 {
                let components: Vec<Option<i64>> = parts
                    .iter()
                    .map(|part| parse_integer_words(&split_number_words(part)))
                    .collect();
                if components.iter().all(|c| c.is_some()) {
                    value = Some(
                        components
                            .iter()
                            .map(|c| c.unwrap().to_string())
                            .collect::<Vec<_>>()
                            .join("."),
                    );
                }
            }
        }
        value.map(|v| format!("{} {}", group_str(caps, "cue"), v))
    };
    let text = &replace_matches(text, &version_re, version);
    let score_re = re_new(&format!(
        r"(?i)\b(?P<cue>score(?:\s+was|\s+is)?)\s+(?P<left>{})\s+to\s+(?P<right>{})\b",
        number_phrase(),
        number_phrase()
    ));
    let current = text.clone();
    let score = |caps: &Captures<'_>| -> Option<String> {
        let (_, l_end) = group_range(caps, "left")?;
        let (_, r_end) = group_range(caps, "right")?;
        if digit_run_after(&current, l_end) || digit_run_after(&current, r_end) {
            return None;
        }
        let left = parse_number(&group_str(caps, "left"))?;
        let right = parse_number(&group_str(caps, "right"))?;
        Some(format!("{} {left} to {right}", group_str(caps, "cue")))
    };
    replace_matches(text, &score_re, score)
}

// ---------------------------------------------------------------------------
// Generic numbers + digit-time re-read + the numbers pipeline
// ---------------------------------------------------------------------------

const INDEFINITE_PATTERNS: &[&str] = &[
    r"\bno one\b",
    r"\bone of\b(?=\s+\w)",
    r"\bon the one hand\b",
    r"\bthe one\b",
    r"\bthis one\b",
    r"\bthat one\b",
    r"\bwhich one\b",
    r"\beach one\b",
    r"\bthe other one\b",
    r"\bone on one\b",
    r"\bone another\b",
    r"\bone day\b(?=\s+(?:I|we|you|they|he|she|it)\s+(?:will|might|may|can|could|would)\b)",
    r"\bone there\b",
    r"\bone-on-one\b",
    r"\bone-off\b",
    r"\bonce upon a time\b",
    r"\bhalf three\b",
    r"\bhalf the\b",
    r"\ba quarter of the\b",
    r"\ba couple of\b",
    r"\bFormula One\b",
    r"\bOne Direction\b",
    r"\bThe Two Towers\b",
    r"\bFirst National Bank\b",
    r"\bTwo Rivers\b",
    r"\b(?:keep|leave|spell out)\b[^.\n]*\bword\s+(?:zero|one|two|three|four|five|six|seven|eight|nine|ten)\b",
];

static INDEFINITE_RE: LazyLock<Regex> = LazyLock::new(|| {
    let joined = INDEFINITE_PATTERNS
        .iter()
        .map(|p| p.replace(' ', r"\s+"))
        .collect::<Vec<_>>()
        .join("|");
    re_new(&format!("(?i)(?:{joined})"))
});
static NUMBER_SEQUENCE_RE: LazyLock<Regex> =
    LazyLock::new(|| re_new(&format!(r"(?i)(?<![\w-]){}(?![\w-])", number_phrase())));
static NUMBER_TRIGGER_RE: LazyLock<Regex> = LazyLock::new(|| {
    re_new(&format!(
        r"(?i)(?<!\w)(?:\d+(?:,\d{{3}})*(?:\.\d+)?|zero|nought|one|two|three|four|five|six|seven|eight|nine|ten|eleven|twelve|thirteen|fourteen|fifteen|sixteen|seventeen|eighteen|nineteen|twenty|thirty|forty|fifty|sixty|seventy|eighty|ninety|hundred|thousand|million|billion|{}|half|quarter|quarters|third|thirds|dozen)(?!\w)",
        ordinal_phrase()
    ))
});
static SPOKEN_ADDRESS_RE: LazyLock<Regex> = LazyLock::new(|| {
    re_new(
        r"(?i)(?:^|(?<=[.!?;:\n])\s*)(?:email address|web address)\s*:?\s+[A-Za-z0-9_-]+(?:\s+(?:at|dot|dash|underscore|slash)\s+[A-Za-z0-9_-]+)+(?:\.)?|\b(?:email|website)\s+is\s+[A-Za-z0-9_-]+(?:\s+(?:at|dot|dash|underscore|slash)\s+[A-Za-z0-9_-]+)+(?:\.)?",
    )
});
static SPOKEN_WWW_RE: LazyLock<Regex> = LazyLock::new(|| {
    re_new(
        r"(?i)\bwww\s+dot\s+(?P<run>[A-Za-z0-9_-]+(?:\s+(?:dot|slash|dash|underscore)\s+[A-Za-z0-9_-]+)+)",
    )
});
static SPOKEN_SCHEME_RE: LazyLock<Regex> = LazyLock::new(|| {
    re_new(
        r"(?i)\b(?P<scheme>https?)\s+colon\s+slash\s+slash\s+(?P<run>[A-Za-z0-9_-]+(?:\s+(?:dot|slash|dash|underscore)\s+[A-Za-z0-9_-]+)+)",
    )
});

const FRACTION_FOLLOWERS: [&str; 20] = [
    "half", "halves", "quarter", "quarters", "third", "thirds", "fourth", "fourths", "fifth",
    "fifths", "sixth", "sixths", "seventh", "sevenths", "eighth", "eighths", "ninth", "ninths",
    "tenth", "tenths",
];
const UNIT_ORDINALS: [&str; 9] = [
    "first", "second", "third", "fourth", "fifth", "sixth", "seventh", "eighth", "ninth",
];
const PRONOUN_ONE_DETERMINERS: [&str; 12] = [
    "the", "a", "an", "this", "that", "my", "your", "his", "her", "its", "our", "their",
];
const NON_ADJECTIVE_MIDDLES: [&str; 35] = [
    "as", "of", "in", "on", "at", "to", "for", "with", "by", "from", "and", "or", "is", "are",
    "was", "were", "be", "been", "has", "have", "had", "do", "does", "did", "will", "would", "can",
    "could", "shall", "should", "may", "might", "must", "not", "no",
];

fn normalize_generic_numbers(text: &str) -> String {
    let guards: Ranges = captures_iter(&INDEFINITE_RE, text)
        .iter()
        .map(|caps| {
            let m = caps.get(0).expect("group 0");
            (m.start(), m.end())
        })
        .collect();
    let alpha_re = re_new(r"[A-Za-z]+");
    let mut replacements: Vec<(usize, usize, String)> = Vec::new();
    for caps in captures_iter(&NUMBER_SEQUENCE_RE, text) {
        let whole = caps.get(0).expect("group 0");
        let (m_start, m_end) = (whole.start(), whole.end());
        if overlaps(m_start, m_end, &guards) {
            continue;
        }
        let prior_words = find_all(&alpha_re, &text[..m_start]);
        if let Some(last) = prior_words.last() {
            let folded = py_casefold(last);
            if folded == "oh" || folded == "double" || folded == "triple" {
                continue;
            }
        }
        let following_words = find_all(&alpha_re, &text[m_end..]);
        if let Some(first) = following_words.first() {
            let folded = py_casefold(first);
            if folded == "oh"
                || folded == "double"
                || folded == "triple"
                || FRACTION_FOLLOWERS.contains(&folded.as_str())
            {
                continue;
            }
        }
        let mut phrase = whole.as_str().to_string();
        if let Some(first) = following_words.first() {
            if UNIT_ORDINALS.contains(&py_casefold(first).as_str()) {
                let last_word = py_casefold(
                    phrase
                        .replace('-', " ")
                        .split_whitespace()
                        .last()
                        .unwrap_or(""),
                );
                if tens(&last_word).is_some() || last_word == "hundred" || last_word == "thousand" {
                    continue;
                }
            }
        }
        if match_at_start(&re_new(r"\s*\d+(?:st|nd|rd|th)\b"), &text[m_end..]).is_some()
            && search_range(
                &re_new(r"(?i)\b(?:hundred|thousand|million|billion|point|negative|minus)\b"),
                &phrase,
            )
            .is_none()
        {
            continue;
        }
        if py_casefold(&phrase) == "one"
            && prior_words.len() >= 2
            && PRONOUN_ONE_DETERMINERS
                .contains(&py_casefold(&prior_words[prior_words.len() - 2]).as_str())
            && !NON_ADJECTIVE_MIDDLES
                .contains(&py_casefold(&prior_words[prior_words.len() - 1]).as_str())
        {
            continue;
        }
        let mut start = m_start;
        if py_casefold(&phrase).starts_with("and ") {
            start += 4;
            phrase = phrase[4..].to_string();
        }
        let mut value = parse_number(&phrase);
        if value.is_none() {
            let split_re = re_new(&format!(
                r"(?i)^({})\s+and\s+({})$",
                number_phrase(),
                number_phrase()
            ));
            if let Some(split) = match_at_start(&split_re, &phrase) {
                if search_range(
                    &re_new(r"(?i)\b(?:hundred|thousand|million|billion|point|negative|minus)\b"),
                    &phrase,
                )
                .is_none()
                {
                    let left = parse_number(&group_idx(&split, 1));
                    let right = parse_number(&group_idx(&split, 2));
                    if let (Some(left), Some(right)) = (left, right) {
                        value = Some(format!("{left} and {right}"));
                    }
                }
            }
        }
        if let Some(value) = value {
            replacements.push((start, m_end, value));
        }
    }
    let mut text = text.to_string();
    for (start, end, value) in replacements.iter().rev() {
        text = format!("{}{}{}", &text[..*start], value, &text[*end..]);
    }
    text
}

static DIGIT_TIME_RE: LazyLock<Regex> =
    LazyLock::new(|| re_new(r"(?<!\w)(?P<hour>\d{1,2})\.(?P<minute>\d{2})(?!\w)"));

fn reread_digit_times(text: &str, protected: &[(usize, usize)]) -> String {
    let current = text.to_string();
    sub_fn(text, &DIGIT_TIME_RE, |caps| {
        let whole = caps.get(0).expect("group 0");
        let original = whole.as_str().to_string();
        if overlaps(whole.start(), whole.end(), protected) {
            return original;
        }
        let hour: i64 = group_str(caps, "hour").parse().unwrap_or(0);
        let minute: i64 = group_str(caps, "minute").parse().unwrap_or(0);
        if !(1..=12).contains(&hour) || minute > 59 {
            return original;
        }
        if search_range(&re_new(r"\$\s*$"), &current[..whole.start()]).is_some() {
            return original;
        }
        if !time_licence(&current, whole.start()) {
            return original;
        }
        format!("{hour}:{minute:02}")
    })
}

fn normalize_numbers(
    text: &str,
    vocabulary: &[String],
    names: &[String],
    finder: Option<&ProtectionCache>,
) -> String {
    if !is_match(&NUMBER_TRIGGER_RE, text) {
        return text.to_string();
    }
    let mut protected: Ranges = match finder {
        Some(cache) => cache.find(text, false).as_ref().clone(),
        None => protected_ranges(text, vocabulary, names, false),
    };
    for re in [&SPOKEN_ADDRESS_RE, &SPOKEN_WWW_RE, &SPOKEN_SCHEME_RE] {
        protected.extend(
            captures_iter(re, text)
                .iter()
                .map(|caps| {
                    let m = caps.get(0).expect("group 0");
                    (m.start(), m.end())
                })
                .collect::<Vec<_>>(),
        );
    }
    protected.extend(
        captures_iter(
            &re_new(r"(?i)(?<!account )(?<!phone )(?<!reference )(?<!serial )\bnumber (?:one|two|three|four|five|six|seven|eight|nine|ten)\b"),
            text,
        )
        .iter()
        .map(|caps| {
            let m = caps.get(0).expect("group 0");
            (m.start(), m.end())
        })
        .collect::<Vec<_>>(),
    );
    let score_before = re_new(r"(?i)\bscore\b[^.!?\n]*$");
    protected.extend(
        captures_iter(&UNSUPPORTED_CLOCK_RE, text)
            .iter()
            .filter(|caps| {
                let m = caps.get(0).expect("group 0");
                search_range(&score_before, &text[..m.start()]).is_none()
            })
            .map(|caps| {
                let m = caps.get(0).expect("group 0");
                (m.start(), m.end())
            })
            .collect::<Vec<_>>(),
    );
    protected.extend(
        captures_iter(
            &re_new(&format!(
                r"(?im)^[ \t]*(?:[-•]|\d+\.)[ \t]+(?:{}\b)?",
                ordinal_phrase()
            )),
            text,
        )
        .iter()
        .map(|caps| {
            let m = caps.get(0).expect("group 0");
            (m.start(), m.end())
        })
        .collect::<Vec<_>>(),
    );
    let text = &reread_digit_times(text, &merge_ranges(&protected));
    let (masked, values) = mask(text, &merge_ranges(&protected));
    if !is_match(&NUMBER_TRIGGER_RE, &masked) {
        return text.clone();
    }
    let masked = &normalize_dates(&masked);
    let rejected_re = re_new(&format!(
        r"(?i)\b(?:{})\s+(?:{}|{})(?:\s+(?:{}|\d{{4}}))?\b",
        MONTH_PATTERN,
        ordinal_phrase(),
        number_phrase(),
        number_phrase()
    ));
    let rejected: Ranges = captures_iter(&rejected_re, masked)
        .iter()
        .map(|caps| {
            let m = caps.get(0).expect("group 0");
            (m.start(), m.end())
        })
        .collect();
    let (mut masked, rejected_values) = mask(masked, &rejected);
    masked = normalize_identifiers(&masked);
    masked = normalize_times(&masked);
    masked = normalize_ranges(&masked);
    masked = normalize_money_units(&masked);
    masked = normalize_version_score(&masked);
    masked = normalize_class_years(&masked);
    masked = normalize_decades(&masked);
    masked = normalize_years(&masked);
    masked = normalize_ordinals(&masked);
    masked = normalize_generic_numbers(&masked);
    let masked = unmask(&masked, &rejected_values);
    unmask(&masked, &values)
}

// ---------------------------------------------------------------------------
// Self-correction (clock form, else the shared cleanup rule)
// ---------------------------------------------------------------------------

fn self_correction(text: &str, commands: bool) -> String {
    if !commands {
        return text.to_string();
    }
    let small = r"(?:\d{1,2}|zero|one|two|three|four|five|six|seven|eight|nine|ten|eleven|twelve|thirteen|fourteen|fifteen|sixteen|seventeen|eighteen|nineteen|twenty(?:[ -](?:one|two|three|four|five|six|seven|eight|nine))?|thirty(?:[ -](?:one|two|three|four|five|six|seven|eight|nine))?|forty(?:[ -](?:one|two|three|four|five|six|seven|eight|nine))?|fifty(?:[ -](?:one|two|three|four|five|six|seven|eight|nine))?)";
    let suffix = r"(?:\s+(?:a\.?m\.?|p\.?m\.?))?";
    let pattern = re_new(&format!(
        r"(?i)\bat\s+(?P<first>{small})(?P<suffix1>{suffix}),\s*(?:no|I mean),\s*(?P<second>{small})(?P<suffix2>{suffix})"
    ));
    let matches = captures_iter(&pattern, text);
    if matches.len() != 1 {
        return apply_self_correction(text);
    }
    let m = &matches[0];
    let whole = m.get(0).expect("group 0");
    if search_range(&re_new(r"(?i),\s*(?:no|I mean),"), &text[whole.end()..]).is_some() {
        return apply_self_correction(text);
    }
    let left = small_number(&group_str(m, "first"));
    let right = small_number(&group_str(m, "second"));
    let strip_suffix =
        |s: &str| py_casefold(&s.replace('.', "").replace(|c: char| c.is_whitespace(), ""));
    let left_suffix = strip_suffix(&group_str(m, "suffix1"));
    let right_suffix = strip_suffix(&group_str(m, "suffix2"));
    if left.is_none() || right.is_none() || left_suffix != right_suffix {
        return apply_self_correction(text);
    }
    let surviving = format!("{}{}", group_str(m, "second"), group_str(m, "suffix2"));
    format!(
        "{}at {}{}",
        &text[..whole.start()],
        surviving,
        &text[whole.end()..]
    )
}

// ---------------------------------------------------------------------------
// Command formatting ("period", "new line", brackets, quotes)
// ---------------------------------------------------------------------------

fn tighten_command_brackets(text: &str) -> String {
    let mut text = sub_template(text, &re_new(r"\(\s+"), "(");
    text = sub_template(&text, &re_new(r"\s+\)"), ")");
    text = sub_template(&text, &re_new(r"\[\s+"), "[");
    text = sub_template(&text, &re_new(r"\s+\]"), "]");
    text = sub_template(&text, &re_new(r"\{\s+"), "{");
    text = sub_template(&text, &re_new(r"\s+\}"), "}");
    text
}

fn tighten_command_quotes(text: &str) -> String {
    let chars: Vec<char> = text.chars().collect();
    let mut out: Vec<char> = Vec::new();
    let mut in_quote = false;
    let mut index = 0usize;
    while index < chars.len() {
        let ch = chars[index];
        if ch == '"' {
            if in_quote {
                while matches!(out.last(), Some(' ') | Some('\t')) {
                    out.pop();
                }
                in_quote = false;
            } else {
                in_quote = true;
            }
            out.push(ch);
            index += 1;
            if in_quote {
                while index < chars.len() && (chars[index] == ' ' || chars[index] == '\t') {
                    index += 1;
                }
            }
            continue;
        }
        out.push(ch);
        index += 1;
    }
    out.into_iter().collect()
}

fn command_output(phrase: &str) -> &'static str {
    match phrase {
        "question mark" => "?",
        "exclamation mark" | "exclamation point" => "!",
        "full stop" | "period" => ".",
        "semicolon" | "semi colon" => ";",
        "ellipsis" | "dot dot dot" => "...",
        "colon" => ":",
        "comma" => ",",
        "new paragraph" => "\n\n",
        "new line" => "\n",
        "open parenthesis" => "(",
        "close parenthesis" => ")",
        "open bracket" => "[",
        "close bracket" => "]",
        "open brace" => "{",
        "close brace" => "}",
        "open quote" | "close quote" => "\"",
        _ => "",
    }
}

fn command_format(
    text: &str,
    commands: bool,
    safe_multiline: bool,
    vocabulary: &[String],
    names: &[String],
    finder: Option<&ProtectionCache>,
) -> (String, bool) {
    if !commands || !is_match(&COMMAND_TRIGGER_RE, text) {
        return (text.to_string(), false);
    }
    let ranges = match finder {
        Some(cache) => cache.find(text, false).as_ref().clone(),
        None => protected_ranges(text, vocabulary, names, false),
    };
    let (text, protected_values) = mask(text, &ranges);
    let text = &text;
    let mut explicit_stop = false;
    let pair_of: HashMap<&str, &str> = [
        ("open parenthesis", "close parenthesis"),
        ("close parenthesis", "open parenthesis"),
        ("open bracket", "close bracket"),
        ("close bracket", "open bracket"),
        ("open brace", "close brace"),
        ("close brace", "open brace"),
        ("open quote", "close quote"),
        ("close quote", "open quote"),
    ]
    .into_iter()
    .collect();
    let present: HashSet<String> = captures_iter(&ALL_COMMAND_RE, text)
        .iter()
        .map(|caps| py_casefold(&group_idx(caps, 0)))
        .collect();
    let mut paired: HashSet<&str> = HashSet::new();
    for (phrase, partner) in &pair_of {
        if present.contains(*phrase) && present.contains(*partner) {
            paired.insert(phrase);
        }
    }
    let mut output: Vec<String> = Vec::new();
    let mut cursor = 0usize;
    let mut previous_command_end: i64 = -1;
    for caps in captures_iter(&ALL_COMMAND_RE, text) {
        let whole = caps.get(0).expect("group 0");
        let (m_start, m_end) = (whole.start(), whole.end());
        let phrase = py_casefold(whole.as_str());
        if (phrase == "new line" || phrase == "new paragraph") && !safe_multiline {
            continue;
        }
        let before_full = &text[..m_start];
        let before = before_full.trim_end_matches([' ', '\t']);
        let after_full = &text[m_end..];
        let after = after_full.trim_start_matches([' ', '\t']);
        let left_char: Option<char> = before.chars().last();
        let follows_command = previous_command_end >= 0
            && text[previous_command_end as usize..m_start]
                .trim_matches(|c| c == ' ' || c == '\t')
                .is_empty();
        let left_boundary = !before.is_empty()
            && left_char
                .map(|c| ".,;:?!\r\n\u{2028}\u{2029}".contains(c))
                .unwrap_or(false);
        let right_boundary = after.is_empty()
            || after
                .chars()
                .next()
                .map(|c| ".,;:?!\r\n\u{2028}\u{2029}".contains(c))
                .unwrap_or(false)
            || match_at_start(&ALL_COMMAND_RE, after).is_some();
        let pair_licensed = paired.contains(phrase.as_str());
        if !(left_boundary
            || follows_command
            || (before.is_empty() && right_boundary)
            || pair_licensed)
        {
            continue;
        }
        let mut start = m_start;
        let mut consumed_boundary = false;
        if follows_command {
            start = previous_command_end as usize;
        } else if left_boundary {
            if left_char
                .map(|c| "\r\n\u{2028}\u{2029}".contains(c))
                .unwrap_or(false)
            {
                start = before.len();
            } else {
                start = before.len() - left_char.expect("boundary char").len_utf8();
                consumed_boundary = true;
            }
        }
        let mut end = m_end;
        if let Some(ch) = text[end..].chars().next() {
            if ".,;:?!".contains(ch) {
                end += ch.len_utf8();
            }
        }
        output.push(text[cursor..start.max(cursor)].to_string());
        let mut value = command_output(&phrase).to_string();
        if (phrase == "new line" || phrase == "new paragraph")
            && left_boundary
            && !follows_command
            && matches!(left_char, Some('.') | Some('?') | Some('!'))
        {
            value = format!("{}{}", left_char.expect("char"), value);
        }
        if matches!(
            phrase.as_str(),
            "open parenthesis" | "open bracket" | "open brace" | "open quote"
        ) && consumed_boundary
        {
            value = format!(" {value}");
        }
        output.push(value);
        cursor = end;
        previous_command_end = end as i64;
        explicit_stop = explicit_stop || phrase == "period" || phrase == "full stop";
    }
    output.push(text[cursor..].to_string());
    let joined = sub_template(&output.concat(), &re_new(r"\n{3,}"), "\n\n");
    let joined = tighten_command_brackets(&joined);
    let joined = tighten_command_quotes(&joined);
    (unmask(&joined, &protected_values), explicit_stop)
}

// ---------------------------------------------------------------------------
// Lists and enumerations
// ---------------------------------------------------------------------------

fn capitalize_item(text: &str) -> String {
    let re = re_new(r"[A-Za-z]");
    match first_capture(&re, text) {
        Some(caps) => {
            let m = caps.get(0).expect("group 0");
            let ch = m.as_str().chars().next().expect("letter");
            if ch.is_lowercase() {
                format!(
                    "{}{}{}",
                    &text[..m.start()],
                    ch.to_uppercase().collect::<String>(),
                    &text[m.end()..]
                )
            } else {
                text.to_string()
            }
        }
        None => text.to_string(),
    }
}

/// (items, per-marker (separator, number-word)) — Python's
/// `(items, matches)` pair from `_list_parts`, reduced to the two
/// fields the callers read.
type ListParts = (Vec<String>, Vec<(String, String)>);

fn list_parts(tail: &str, marker: &Regex) -> Option<ListParts> {
    let matches = captures_iter(marker, tail);
    if matches.is_empty() {
        return None;
    }
    let mut items: Vec<String> = Vec::new();
    let mut cursor = 0usize;
    let mut meta: Vec<(String, String)> = Vec::new();
    for caps in &matches {
        let whole = caps.get(0).expect("group 0");
        let separator = group_str(caps, "separator");
        let mut item = tail[cursor..whole.start()]
            .trim_end_matches([' ', '\t'])
            .to_string();
        if separator == "." || separator == "?" || separator == "!" {
            item.push_str(&separator);
        } else {
            item = item.trim_end_matches([',', ';', ':']).to_string();
        }
        if item.trim().is_empty() {
            return None;
        }
        items.push(item.trim().to_string());
        meta.push((separator, group_str(caps, "number")));
        cursor = whole.end();
    }
    let last = tail[cursor..].trim();
    if last.is_empty() {
        return None;
    }
    items.push(last.to_string());
    Some((items, meta))
}

fn lists_unprotected(text: &str, context: &str, commands: bool, safe_multiline: bool) -> String {
    if !commands || !safe_multiline || context == "unknown" || context == "leave_alone" {
        return text.to_string();
    }
    if let Some(opener) = first_capture(&BULLET_OPENER_RE, text) {
        let whole = opener.get(0).expect("group 0");
        let prefix = text[..whole.start()].trim_end_matches([' ', '\t']);
        let tail = &text[whole.end()..];
        if let Some((items, _)) = list_parts(tail, &BULLET_MARKER_RE) {
            let bullet = if context == "ai_prompt" { "-" } else { "•" };
            let body = items
                .iter()
                .map(|item| format!("{bullet} {}", capitalize_item(item)))
                .collect::<Vec<_>>()
                .join("\n");
            return format!(
                "{prefix}{}{body}",
                if prefix.is_empty() || prefix.ends_with('\n') {
                    ""
                } else {
                    "\n"
                }
            );
        }
    }
    if let Some(opener) = first_capture(&NUMBERED_OPENER_RE, text) {
        let whole = opener.get(0).expect("group 0");
        let prefix = text[..whole.start()].trim_end_matches([' ', '\t']);
        let tail = &text[whole.end()..];
        if let Some((items, meta)) = list_parts(tail, &NUMBERED_MARKER_RE) {
            let names = [
                "one", "two", "three", "four", "five", "six", "seven", "eight", "nine", "ten",
            ];
            let numbers: Vec<String> = meta.iter().map(|(_, n)| py_casefold(n)).collect();
            let expected: Vec<String> = names[1..meta.len() + 1]
                .iter()
                .map(|s| s.to_string())
                .collect();
            if numbers == expected {
                let body = items
                    .iter()
                    .enumerate()
                    .map(|(index, item)| format!("{}. {}", index + 1, capitalize_item(item)))
                    .collect::<Vec<_>>()
                    .join("\n");
                return format!(
                    "{prefix}{}{body}",
                    if prefix.is_empty() || prefix.ends_with('\n') {
                        ""
                    } else {
                        "\n"
                    }
                );
            }
        }
    }
    text.to_string()
}

fn lists(
    text: &str,
    context: &str,
    commands: bool,
    safe_multiline: bool,
    vocabulary: &[String],
    names: &[String],
    finder: Option<&ProtectionCache>,
) -> String {
    if !commands
        || !safe_multiline
        || context == "unknown"
        || context == "leave_alone"
        || !is_match(&LIST_TRIGGER_RE, text)
    {
        return text.to_string();
    }
    let ranges = match finder {
        Some(cache) => cache.find(text, false).as_ref().clone(),
        None => protected_ranges(text, vocabulary, names, false),
    };
    let (masked, values) = mask(text, &ranges);
    let formatted = lists_unprotected(&masked, context, commands, safe_multiline);
    unmask(&formatted, &values)
}

fn enumeration(text: &str, context: &str, commands: bool, safe_multiline: bool) -> String {
    if !commands || !safe_multiline || !["ai_prompt", "email", "notes"].contains(&context) {
        return text.to_string();
    }
    let lead_re = re_new(r"(?is)(Steps|Checklist|To do):[ \t]*(.+)");
    let lead = match match_at_start(&lead_re, text) {
        Some(caps) if caps.get(0).expect("group 0").end() == text.len() => caps,
        _ => return text.to_string(),
    };
    let group2 = group_idx(&lead, 2);
    let trailing = if group2.ends_with('.') { "." } else { "" };
    let body = group2.strip_suffix('.').unwrap_or(&group2);
    let parts: Vec<&str> = re_new(r"[ \t]*;[ \t]*")
        .split(body)
        .map(|part| part.expect("regex split failed"))
        .collect();
    if !(3..=5).contains(&parts.len()) {
        return text.to_string();
    }
    let ordinals = ["first", "second", "third", "fourth", "fifth"];
    let actions = "(?:buy|call|check|compare|draft|open|pack|review|send|write)";
    let mut items: Vec<String> = Vec::new();
    for (index, part) in parts.iter().enumerate() {
        let part_re = re_new(&format!(
            r"(?i){}[ \t]+(?P<item>{actions}[ \t]+\S.*)",
            ordinals[index]
        ));
        match match_at_start(&part_re, part) {
            Some(caps) if caps.get(0).expect("group 0").end() == part.len() => {
                items.push(capitalize_item(&group_str(&caps, "item")));
            }
            _ => return text.to_string(),
        }
    }
    let mut lines: Vec<String> = items
        .iter()
        .enumerate()
        .map(|(index, item)| format!("{}. {item}", index + 1))
        .collect();
    if let Some(last) = lines.last_mut() {
        *last = format!("{last}{trailing}");
    }
    format!("{}:\n{}", group_idx(&lead, 1), lines.join("\n"))
}

// ---------------------------------------------------------------------------
// Spoken addresses, www/scheme URLs, email layout
// ---------------------------------------------------------------------------

const SPOKEN_RUN_OPERATORS: [(&str, &str); 4] = [
    ("dash", "-"),
    ("underscore", "_"),
    ("dot", "."),
    ("slash", "/"),
];

fn render_spoken_run(run: &str) -> Option<String> {
    let words: Vec<&str> = run.split_whitespace().collect();
    if words.len() < 3 || words.len().is_multiple_of(2) {
        return None;
    }
    let mut parts: Vec<String> = Vec::new();
    let mut saw_dot = false;
    for (index, word) in words.iter().enumerate() {
        let folded = py_casefold(word);
        if index % 2 == 0 {
            if SPOKEN_RUN_OPERATORS.iter().any(|(name, _)| *name == folded) || folded == "at" {
                return None;
            }
            parts.push(word.to_string());
        } else {
            let operator = SPOKEN_RUN_OPERATORS
                .iter()
                .find(|(name, _)| *name == folded)
                .map(|(_, op)| *op)?;
            saw_dot = saw_dot || folded == "dot";
            parts.push(operator.to_string());
        }
    }
    if !saw_dot {
        return None;
    }
    Some(parts.concat())
}

fn spoken_www_address(text: &str, context: &str) -> String {
    if context == "unknown" || context == "leave_alone" {
        return text.to_string();
    }
    replace_matches(text, &SPOKEN_WWW_RE, |caps| {
        render_spoken_run(&group_str(caps, "run")).map(|rendered| format!("www.{rendered}"))
    })
}

fn spoken_scheme_url(text: &str, context: &str) -> String {
    if context == "unknown" || context == "leave_alone" {
        return text.to_string();
    }
    replace_matches(text, &SPOKEN_SCHEME_RE, |caps| {
        render_spoken_run(&group_str(caps, "run"))
            .map(|rendered| format!("{}://{}", py_casefold(&group_str(caps, "scheme")), rendered))
    })
}

fn spoken_address(text: &str, context: &str) -> String {
    if context == "unknown" || context == "leave_alone" {
        return text.to_string();
    }
    let pattern = re_new(
        r"(?i)(?:^|[.,;:?!\n][ \t]*|\b(?:my|his|her|their|our|your|the)\s+)(?:email address|web address|email|website)(?::[ \t]*|[ \t]+)(?P<payload>[^\n]+)$",
    );
    let caps = match first_capture(&pattern, text) {
        Some(c) => c,
        None => return text.to_string(),
    };
    let (p_start, _) = match group_range(&caps, "payload") {
        Some(r) => r,
        None => return text.to_string(),
    };
    let whole = caps.get(0).expect("group 0");
    let label = py_casefold(&text[whole.start()..p_start]);
    let payload = group_str(&caps, "payload");
    let terminal = if payload.ends_with('.') { "." } else { "" };
    let stripped = payload.strip_suffix('.').unwrap_or(&payload);
    let words: Vec<String> = stripped.split_whitespace().map(|s| s.to_string()).collect();
    let operators: HashMap<&str, &str> = SPOKEN_RUN_OPERATORS.iter().cloned().collect();
    let word_re = re_new(r"^[A-Za-z0-9]+$");
    if words.iter().any(|word| {
        !(is_match(&word_re, word)
            || ["dash", "underscore", "dot", "slash", "at"].contains(&py_casefold(word).as_str()))
    }) {
        return text.to_string();
    }
    let mut words = words;
    let mut is_word = String::new();
    if !words.is_empty() && py_casefold(&words[0]) == "is" {
        is_word = format!("{} ", words[0]);
        words.remove(0);
        if words.is_empty() {
            return text.to_string();
        }
    }
    let dot_positions: Vec<usize> = words
        .iter()
        .enumerate()
        .filter(|(_, w)| py_casefold(w) == "dot")
        .map(|(i, _)| i)
        .collect();
    if let Some(last_dot) = dot_positions.last() {
        let mut bare_after = 0usize;
        let mut previous = String::new();
        for word in &words[*last_dot + 1..] {
            let folded = py_casefold(word);
            if operators.contains_key(folded.as_str()) {
                previous = folded;
                continue;
            }
            if !operators.contains_key(previous.as_str()) {
                bare_after += 1;
            }
            previous = folded;
        }
        if bare_after > 1 {
            return text.to_string();
        }
    }
    let rendered = if label.contains("email") {
        if words.iter().filter(|w| py_casefold(w) == "at").count() != 1 {
            return text.to_string();
        }
        let at = words
            .iter()
            .position(|w| py_casefold(w) == "at")
            .expect("one at");
        if at == 0 || at == words.len() - 1 {
            return text.to_string();
        }
        let render = |slice: &[String]| -> String {
            slice
                .iter()
                .map(|w| {
                    operators
                        .get(py_casefold(w).as_str())
                        .map(|s| s.to_string())
                        .unwrap_or_else(|| w.clone())
                })
                .collect()
        };
        let local = render(&words[..at]);
        let domain = render(&words[at + 1..]);
        if !domain.contains('.') || (local.clone() + &domain).contains('/') {
            return text.to_string();
        }
        if local.starts_with('.')
            || local.ends_with('.')
            || local.contains("..")
            || domain.starts_with('.')
            || domain.ends_with('.')
            || domain.contains("..")
        {
            return text.to_string();
        }
        format!("{local}@{domain}")
    } else {
        if words.iter().any(|w| py_casefold(w) == "at") {
            return text.to_string();
        }
        let rendered: String = words
            .iter()
            .map(|w| {
                operators
                    .get(py_casefold(w).as_str())
                    .map(|s| s.to_string())
                    .unwrap_or_else(|| w.clone())
            })
            .collect();
        if !rendered.contains('.') {
            return text.to_string();
        }
        let host = rendered.split('/').next().unwrap_or("");
        if host.starts_with('.') || host.ends_with('.') || host.contains("..") {
            return text.to_string();
        }
        rendered
    };
    format!("{}{}{}{}", &text[..p_start], is_word, rendered, terminal)
}

fn email_layout(text: &str, context: &str) -> String {
    if context != "email" || text.starts_with('"') || text.starts_with('\'') {
        return text.to_string();
    }
    let greeting_re = re_new(
        r"(?i)^(?P<hello>Hi|Hello|Dear) (?P<name>[A-Za-z-]+(?: [A-Za-z-]+){0,2}),[ \t]+(?P<body>.+)$",
    );
    let greeting = match match_at_start(&greeting_re, text) {
        Some(c) => c,
        None => return text.to_string(),
    };
    let body = group_str(&greeting, "body");
    let greeting_line = format!(
        "{} {},",
        group_str(&greeting, "hello"),
        group_str(&greeting, "name")
    );
    let signoff_re = re_new(
        r"(?is)[ \t]+(?P<close>Thanks|Best|Regards),[ \t]+(?P<name>[A-Za-z-]+(?: [A-Za-z-]+){0,2})(?P<punct>[.!]?)$",
    );
    match first_capture(&signoff_re, &body) {
        None => format!("{greeting_line}\n\n{body}"),
        Some(signoff) => {
            let whole = signoff.get(0).expect("group 0");
            let sentence = body[..whole.start()].trim_end();
            if search_range(&re_new(r"[.!?]"), sentence).is_none() {
                return text.to_string();
            }
            format!(
                "{greeting_line}\n\n{sentence}\n\n{},\n{}{}",
                group_str(&signoff, "close"),
                group_str(&signoff, "name"),
                group_str(&signoff, "punct")
            )
        }
    }
}

// ---------------------------------------------------------------------------
// Spacing, capitalization, caret join, casual stop
// ---------------------------------------------------------------------------

fn spacing(
    text: &str,
    vocabulary: &[String],
    names: &[String],
    finder: Option<&ProtectionCache>,
) -> String {
    fn normalize(value: &str) -> String {
        let mut lines: Vec<String> = Vec::new();
        for line in value.split('\n') {
            let mut line = sub_template(line, &re_new(r"[ \t]+"), " ");
            line = line.trim_matches(|c| c == ' ' || c == '\t').to_string();
            line = sub_template(&line, &re_new(r"[ \t]+([,.;:?!])"), r"\1");
            line = sub_template(&line, &re_new(r"([,;:?!])(?=[A-Za-z])"), r"\1 ");
            line = sub_template(&line, &re_new(r"(?<=[A-Za-z])\.(?=[A-Za-z])"), ". ");
            lines.push(line);
        }
        lines.join("\n")
    }
    outside_protected(text, &normalize, vocabulary, names, true, finder)
}

fn capitalize(
    text: &str,
    context: &str,
    vocabulary: &[String],
    names: &[String],
    sentence_start: bool,
    finder: Option<&ProtectionCache>,
) -> String {
    if context == "unknown" {
        return text.to_string();
    }
    let ranges = match finder {
        Some(cache) => cache.find(text, false).as_ref().clone(),
        None => protected_ranges(text, vocabulary, names, false),
    };
    let mut chars: Vec<char> = text.chars().collect();
    let byte_to_char = |byte: usize| -> usize { text[..byte].chars().count() };
    // Python iterates `re.finditer(r"(?:^|\n)([^\n]*)", text)`: after
    // an empty match it retries at the same position, so a line that
    // follows a newline is always yielded (group 1 = the line's text,
    // its start = the byte after the newline). Manual segmentation
    // reproduces exactly those (line_text, line_start) pairs.
    let mut line_starts: Vec<(usize, &str)> = Vec::new();
    {
        let mut start = 0usize;
        loop {
            let end = text[start..]
                .find('\n')
                .map(|i| start + i)
                .unwrap_or(text.len());
            line_starts.push((start, &text[start..end]));
            if end == text.len() {
                break;
            }
            start = end + 1;
        }
    }
    for (line_start, line_text) in line_starts {
        if line_start == 0 && !sentence_start {
            continue;
        }
        let line_text = line_text.to_string();
        let word_caps = match match_at_start(
            &re_new(r"[ \t]*(?:[-•]|\d+\.)?[ \t]*(?P<word>[A-Za-z]+)"),
            &line_text,
        ) {
            Some(c) => c,
            None => continue,
        };
        let (w_start, w_end) = match group_range(&word_caps, "word") {
            Some(r) => r,
            None => continue,
        };
        let start = line_start + w_start;
        let word = &line_text[w_start..w_end];
        if line_start > 0
            && search_range(
                &re_new(r"(?i)(?:Thanks|Best|Regards),\n$"),
                &text[..line_start],
            )
            .is_some()
        {
            continue;
        }
        if overlaps(start, start + word.len(), &ranges) {
            continue;
        }
        let first = word.chars().next().expect("word char");
        if first.is_lowercase() && !word[1..].chars().any(|c| c.is_uppercase()) {
            let ci = byte_to_char(start);
            chars[ci] = chars[ci].to_uppercase().next().expect("upper");
        }
    }
    chars.into_iter().collect()
}

fn before_sentence_state(before: Option<&str>) -> (bool, bool) {
    let before = match before {
        None => return (true, false),
        Some(b) => b,
    };
    let needs_space = !before.is_empty()
        && !before
            .chars()
            .last()
            .map(|c| c.is_whitespace())
            .unwrap_or(false);
    let stripped = before.trim_end_matches([' ', '\t']);
    if stripped.is_empty() || stripped.ends_with('\n') {
        return (true, needs_space);
    }
    if stripped.ends_with('?') || stripped.ends_with('!') {
        return (true, needs_space);
    }
    if stripped.ends_with("...") {
        return (false, needs_space);
    }
    if stripped.ends_with('.') {
        if let Some(word) = first_capture(&re_new(r"([A-Za-z]+)\.$"), stripped) {
            if ABBREVIATIONS.contains(&py_casefold(&group_idx(&word, 1)).as_str()) {
                return (false, needs_space);
            }
        }
        if search_range(&re_new(r"(?:\b[A-Za-z]\.){2,}$"), stripped).is_some() {
            return (false, needs_space);
        }
        return (true, needs_space);
    }
    (false, needs_space)
}

fn caret_join(
    text: &str,
    before: Option<&str>,
    after: Option<&str>,
    context: &str,
    vocabulary: &[String],
    names: &[String],
    finder: Option<&ProtectionCache>,
) -> String {
    let (sentence_start, needs_leading) = before_sentence_state(before);
    let mut text = capitalize(text, context, vocabulary, names, sentence_start, finder);
    if before.is_some() && !sentence_start && context != "unknown" {
        if let Some(caps) = match_at_start(&re_new(r"[ \t]*(?P<word>[A-Za-z]+)"), &text) {
            let word = group_str(&caps, "word");
            let (start, _) = group_range(&caps, "word").expect("word group");
            let ranges = match finder {
                Some(cache) => cache.find(&text, false).as_ref().clone(),
                None => protected_ranges(&text, vocabulary, names, false),
            };
            if LOWERCASE_STARTERS.contains(&py_casefold(&word).as_str())
                && word != "I"
                && !word[1..].chars().any(|c| c.is_uppercase())
                && !overlaps(start, start + word.len(), &ranges)
            {
                let first = word.chars().next().expect("char");
                let lowered = first.to_lowercase().collect::<String>();
                text = format!(
                    "{}{}{}",
                    &text[..start],
                    lowered,
                    &text[start + first.len_utf8()..]
                );
            }
        }
    }
    if needs_leading && !text.starts_with([' ', '\t', '\n']) {
        text = format!(" {text}");
    }
    if let Some(after) = after {
        if after
            .chars()
            .next()
            .map(|c| c.is_alphanumeric())
            .unwrap_or(false)
            && !text.is_empty()
            && !text
                .chars()
                .last()
                .map(|c| c.is_whitespace())
                .unwrap_or(false)
        {
            text.push(' ');
        }
    }
    text
}

fn casual_stop(text: &str, explicit_stop: bool, protected: &[(usize, usize)]) -> String {
    if explicit_stop || text.contains('\n') || !(1..=8).contains(&text.split_whitespace().count()) {
        return text.to_string();
    }
    if search_range(&re_new(r"[A-Za-z]\.$"), text).is_none()
        || search_range(&re_new(r"[.!?].*[.!?]"), text).is_some()
    {
        return text.to_string();
    }
    if let Some(final_caps) =
        first_capture(&re_new(r"([A-Za-z]+(?:['\u{2019}][A-Za-z]+)?)\.$"), text)
    {
        let word = group_idx(&final_caps, 1);
        if word.chars().count() == 1 || ABBREVIATIONS.contains(&py_casefold(&word).as_str()) {
            return text.to_string();
        }
    }
    let last_char_len = text.chars().last().map(|c| c.len_utf8()).unwrap_or(0);
    if overlaps(text.len() - last_char_len, text.len(), protected) {
        return text.to_string();
    }
    if search_range(
        &re_new(r#"(?i)\d|https?://|www\.|["\u{201c}\u{201d}]"#),
        text,
    )
    .is_some()
    {
        return text.to_string();
    }
    if search_range(
        &re_new(r#"(?<!\w)'[^'\n]+'(?!\w)|\u{2018}[^\u{2019}\n]+\u{2019}"#),
        text,
    )
    .is_some()
    {
        return text.to_string();
    }
    if match_at_start(&re_new(r"[ \t]*(?:[-\u{2022}]|\d+\.)[ \t]+"), text).is_some() {
        return text.to_string();
    }
    text[..text.len() - last_char_len].to_string()
}

// ---------------------------------------------------------------------------
// Polish, summary, vocabulary, legacy cleanup
// ---------------------------------------------------------------------------

fn polish(
    formatted: &str,
    context: &str,
    settings: &FormatSettings,
    vocabulary: &[String],
    names: &[String],
) -> (String, String) {
    let candidate = match &settings.polish_candidate {
        Some(c) => c,
        None => return (formatted.to_string(), String::new()),
    };
    let elapsed = match settings.polish_elapsed_ms {
        Some(e) => e,
        None => return (formatted.to_string(), String::new()),
    };
    if context == "unknown"
        || !settings.polish
        || !settings.model_available
        || (elapsed as i64) >= 4000
        || !(settings.grammar || settings.spelling || settings.flow)
    {
        return (formatted.to_string(), String::new());
    }
    let mut proposed = formatted.to_string();
    let mut changes: Vec<&str> = Vec::new();
    if settings.grammar {
        let mut subjects = vec!["she".to_string(), "he".to_string(), "it".to_string()];
        subjects.extend(names.iter().map(|name| regex::escape(name)));
        let grammar_re = re_new(&format!(r"(?i)\b({})\s+have\b", subjects.join("|")));
        let changed = outside_protected(
            &proposed,
            &|value| {
                sub_fn(value, &grammar_re, |caps| {
                    format!("{} has", group_idx(caps, 1))
                })
            },
            vocabulary,
            &[],
            true,
            None,
        );
        if changed != proposed {
            changes.push("grammar");
            proposed = changed;
        }
    }
    if settings.spelling {
        let changed = outside_protected(
            &proposed,
            &|value| sub_template(value, &re_new(r"(?i)\battachement\b"), "attachment"),
            vocabulary,
            names,
            true,
            None,
        );
        if changed != proposed {
            changes.push("spelling");
            proposed = changed;
        }
    }
    if settings.flow {
        let changed = outside_protected(
            &proposed,
            &|value| {
                sub_template(
                    value,
                    &re_new(r"(?i)\bI think that we should\b"),
                    "I think we should",
                )
            },
            vocabulary,
            names,
            true,
            None,
        );
        if changed != proposed {
            changes.push("flow");
            proposed = changed;
        }
    }
    if proposed != *candidate || changes.is_empty() {
        return (formatted.to_string(), String::new());
    }
    if !meaning_word_tripwire(formatted, candidate) {
        return (formatted.to_string(), String::new());
    }
    (candidate.clone(), "Polished words".to_string())
}

fn summary(before: &str, after: &str, polish_summary: &str) -> String {
    if !polish_summary.is_empty() {
        return polish_summary.to_string();
    }
    if before == after {
        return String::new();
    }
    if after.matches('\n').count() > before.matches('\n').count() {
        if search_range(&re_new(r"(?:^|\n)(?:-|•|\d+\.) "), after).is_some() {
            return "List layout".to_string();
        }
        return "Line breaks".to_string();
    }
    let collapse = |value: &str| sub_template(value, &re_new(r"\s+"), " ").trim().to_string();
    if collapse(before) == collapse(after) {
        return "Spacing".to_string();
    }
    "Text formatted".to_string()
}

fn vocabulary_parts(
    vocabulary: Option<&VocabularyInput>,
    settings: &FormatSettings,
) -> (Vec<String>, Vec<(String, String)>) {
    let source: Option<&VocabularyInput> = vocabulary.or(settings.vocabulary.as_ref());
    let mut protected: Vec<String> = Vec::new();
    let mut replacements: Vec<(String, String)> = Vec::new();
    let mut set_replacement = |key: String, value: String| {
        if let Some(existing) = replacements.iter_mut().find(|(k, _)| *k == key) {
            existing.1 = value;
        } else {
            replacements.push((key, value));
        }
    };
    match source {
        Some(VocabularyInput::Mapping(pairs)) => {
            for (key, value) in pairs {
                set_replacement(key.clone(), value.clone());
                protected.push(value.clone());
            }
        }
        Some(VocabularyInput::Terms(items)) => {
            for item in items {
                match item {
                    VocabItem::Term(term) => protected.push(term.clone()),
                    VocabItem::Entry {
                        spoken,
                        written,
                        from,
                        to,
                    } => {
                        let spoken = spoken
                            .clone()
                            .filter(|s| !s.is_empty())
                            .or_else(|| from.clone().filter(|s| !s.is_empty()));
                        let written = written
                            .clone()
                            .filter(|s| !s.is_empty())
                            .or_else(|| to.clone().filter(|s| !s.is_empty()));
                        if let (Some(spoken), Some(written)) = (spoken, written) {
                            protected.push(written.clone());
                            set_replacement(spoken, written);
                        }
                    }
                }
            }
        }
        None => {}
    }
    if let Some(extra) = &settings.vocabulary_replacements {
        for (key, value) in extra {
            set_replacement(key.clone(), value.clone());
            protected.push(value.clone());
        }
    }
    let mut deduped: Vec<String> = Vec::new();
    for item in protected {
        if !deduped.contains(&item) {
            deduped.push(item);
        }
    }
    (deduped, replacements)
}

fn apply_vocabulary(text: &str, replacements: &[(String, String)]) -> String {
    if replacements.is_empty() {
        return text.to_string();
    }
    let mut sorted: Vec<&(String, String)> = replacements.iter().collect();
    sorted.sort_by_key(|(key, _)| std::cmp::Reverse(key.len()));
    let pattern = re_new(&format!(
        r"(?i)(?<!\w)({})(?!\w)",
        sorted
            .iter()
            .map(|(key, _)| escape_re(key))
            .collect::<Vec<_>>()
            .join("|")
    ));
    let folded: HashMap<String, String> = replacements
        .iter()
        .map(|(k, v)| (py_casefold(k), v.clone()))
        .collect();
    let replace = |caps: &Captures<'_>| -> String {
        let heard = group_idx(caps, 0);
        let canonical = folded
            .get(&py_casefold(&heard))
            .cloned()
            .unwrap_or_default();
        let letters: Vec<char> = canonical.chars().filter(|c| c.is_alphabetic()).collect();
        let mixed = letters.iter().any(|c| c.is_uppercase())
            && letters.iter().skip(1).any(|c| c.is_uppercase());
        if mixed {
            return canonical;
        }
        let heard_letters: Vec<char> = heard.chars().filter(|c| c.is_alphabetic()).collect();
        if !heard_letters.is_empty() && heard_letters.iter().all(|c| c.is_uppercase()) {
            return canonical.to_uppercase();
        }
        if heard
            .chars()
            .next()
            .map(|c| c.is_uppercase())
            .unwrap_or(false)
        {
            let mut out: String = canonical
                .chars()
                .next()
                .map(|c| c.to_uppercase().collect())
                .unwrap_or_default();
            out.push_str(&canonical[canonical.chars().next().map(|c| c.len_utf8()).unwrap_or(0)..]);
            return out;
        }
        canonical
    };
    let (masked, values) = mask(text, &protected_ranges(text, &[], &[], false));
    let masked = sub_fn(&masked, &pattern, replace);
    unmask(&masked, &values)
}

fn legacy_cleanup(text: &str, vocabulary: &[String], names: &[String]) -> String {
    let (masked, values) = mask(text, &protected_ranges(text, vocabulary, names, false));
    let mut proposed = sub_template(&masked, &LEGACY_LINE_FILLER_RE, "");
    loop {
        let changed = sub_fn(&proposed, &LEGACY_DISCOURSE_RE, |caps| group_idx(caps, 1));
        if changed == proposed {
            break;
        }
        proposed = changed;
    }
    let current = proposed.clone();
    let remove_inline_filler = |caps: &Captures<'_>| -> String {
        let whole = caps.get(0).expect("group 0");
        let before_part = &current[..whole.start()];
        let trimmed = before_part.trim_end_matches([' ', '\t']);
        let previous: Option<char> = trimmed.chars().last();
        let next_character: Option<char> = current[whole.end()..].chars().next();
        let group0 = whole.as_str();
        let dot_is_part_of_token = previous == Some('.')
            && !group0
                .chars()
                .next()
                .map(|c| c.is_whitespace())
                .unwrap_or(false);
        let isolated_sentence_filler =
            previous == Some('.') && matches!(next_character, Some('.') | Some('!') | Some('?'));
        let filler_at_line_end =
            next_character.is_none() || matches!(next_character, Some('\r') | Some('\n'));
        if previous.map(|c| c.is_numeric()).unwrap_or(false)
            || dot_is_part_of_token
            || previous == Some('$')
        {
            return group0.to_string();
        }
        if isolated_sentence_filler {
            return group0.to_string();
        }
        if filler_at_line_end
            || matches!(
                next_character,
                Some('.') | Some('!') | Some('?') | Some(';') | Some(':')
            )
        {
            return String::new();
        }
        " ".to_string()
    };
    proposed = sub_fn(&proposed, &LEGACY_INLINE_FILLER_RE, remove_inline_filler);
    proposed = sub_fn(&proposed, &LEGACY_CUTOFF_REPEAT_RE, |caps| {
        group_idx(caps, 3)
    });
    proposed = sub_fn(&proposed, &LEGACY_REPEATED_PHRASE_RE, |caps| {
        group_idx(caps, 2)
    });
    loop {
        let current_loop = proposed.clone();
        let collapse_function_repeat = |caps: &Captures<'_>| -> String {
            let whole = caps.get(0).expect("group 0");
            if py_casefold(&group_idx(caps, 1)) == "is" {
                let before = find_all(&re_new(r"[A-Za-z']+"), &current_loop[..whole.start()]);
                let last_two = &before[before.len().saturating_sub(2)..];
                if last_two.iter().any(|token| py_casefold(token) == "what") {
                    return whole.as_str().to_string();
                }
            }
            group_idx(caps, 1)
        };
        let changed = sub_fn(
            &proposed,
            &LEGACY_FUNCTION_REPEAT_RE,
            collapse_function_repeat,
        );
        if changed == proposed {
            break;
        }
        proposed = changed;
    }
    proposed = sub_template(&proposed, &re_new(r"[ \t]+([,.;:!?])"), r"\1");
    proposed = sub_template(&proposed, &re_new(r"[ \t]{2,}"), " ");
    let proposed = unmask(&proposed, &values);
    if meaning_word_tripwire(text, &proposed) {
        proposed
    } else {
        text.to_string()
    }
}

// ---------------------------------------------------------------------------
// The pipeline
// ---------------------------------------------------------------------------

/// Format one frozen transcript and report safe insertion disposition.
pub fn format_transcript(
    raw: &str,
    context: &str,
    field: Option<Field>,
    settings: Option<FormatSettings>,
    vocabulary: Option<VocabularyInput>,
) -> FormatResult {
    let field_data = field.unwrap_or_default();
    let setting_data = settings.unwrap_or_default();
    let (vocab, replacements) = vocabulary_parts(vocabulary.as_ref(), &setting_data);
    let names = setting_data.protected_names.clone();
    let cache = ProtectionCache::new(vocab.clone(), names.clone());
    let before = setting_data.text_before.as_deref();
    let after = setting_data.text_after.as_deref();
    let kind = field_data.kind.as_str();
    let safe_multiline = kind != "single_line" && field_data.safe_multiline;
    if BLOCKED.contains(&kind) {
        return FormatResult {
            text: raw.to_string(),
            disposition: "blocked".to_string(),
            summary: String::new(),
        };
    }
    if !field_data.target_unchanged {
        return FormatResult {
            text: raw.to_string(),
            disposition: "review_only".to_string(),
            summary: "The field changed. Your words are saved.".to_string(),
        };
    }
    if !safe_multiline && raw.chars().any(is_break_char) {
        return FormatResult {
            text: raw.to_string(),
            disposition: "review_only".to_string(),
            summary: "This field needs one line. Review your words.".to_string(),
        };
    }
    let literal = LITERAL.contains(&kind) || context == "leave_alone";
    if !literal && VOCABULARY_ONLY.contains(&kind) {
        let replaced = apply_vocabulary(raw, &replacements);
        if !safe_multiline && replaced.chars().any(is_break_char) {
            return FormatResult {
                text: replaced,
                disposition: "review_only".to_string(),
                summary: "This field needs one line. Review your words.".to_string(),
            };
        }
        let s = summary(raw, &replaced, "");
        return FormatResult {
            text: replaced,
            disposition: "insert".to_string(),
            summary: s,
        };
    }
    let formatting = setting_data.formatting;
    let mut base = if literal {
        raw.to_string()
    } else {
        apply_vocabulary(raw, &replacements)
    };
    if !literal && setting_data.legacy_cleanup {
        base = legacy_cleanup(&base, &vocab, &names);
    }
    let (formatted, _explicit_stop) = if literal || !formatting {
        (base, false)
    } else {
        let commands = setting_data.commands;
        let (mut formatted, explicit_stop) = command_format(
            &base,
            commands,
            safe_multiline,
            &vocab,
            &names,
            Some(&cache),
        );
        formatted = lists(
            &formatted,
            context,
            commands,
            safe_multiline,
            &vocab,
            &names,
            Some(&cache),
        );
        formatted = enumeration(&formatted, context, commands, safe_multiline);
        if context != "unknown" && commands && is_match(&SELF_CORRECTION_TRIGGER_RE, &formatted) {
            formatted = outside_protected(
                &formatted,
                &|value: &str| self_correction(value, commands),
                &vocab,
                &names,
                false,
                Some(&cache),
            );
        }
        if context != "unknown" && commands && is_match(&SPOKEN_EDIT_TRIGGER_RE, &formatted) {
            formatted = outside_protected(
                &formatted,
                &|value: &str| apply_spoken_edits(value, safe_multiline),
                &vocab,
                &names,
                false,
                Some(&cache),
            );
        }
        formatted = normalize_numbers(&formatted, &vocab, &names, Some(&cache));
        formatted = capitalise_months(&formatted);
        formatted = capitalise_weekdays(&formatted);
        if context != "unknown" {
            formatted = outside_protected(
                &formatted,
                &|value: &str| capitalise_pronoun_i(value),
                &vocab,
                &names,
                false,
                Some(&cache),
            );
        }
        formatted = spoken_address(&formatted, context);
        formatted = spoken_www_address(&formatted, context);
        formatted = spoken_scheme_url(&formatted, context);
        formatted = email_layout(&formatted, context);
        formatted = spacing(&formatted, &vocab, &names, Some(&cache));
        formatted = caret_join(
            &formatted,
            before,
            after,
            context,
            &vocab,
            &names,
            Some(&cache),
        );
        if context == "chat" && setting_data.whole_message && before.is_none() && after.is_none() {
            let protected = cache.find(&formatted, false);
            formatted = casual_stop(&formatted, explicit_stop, &protected);
        }
        (formatted, explicit_stop)
    };
    let (final_text, polish_summary) = if literal {
        (formatted, String::new())
    } else {
        polish(&formatted, context, &setting_data, &vocab, &names)
    };
    if !safe_multiline && final_text.chars().any(is_break_char) {
        return FormatResult {
            text: final_text,
            disposition: "review_only".to_string(),
            summary: "This field needs one line. Review your words.".to_string(),
        };
    }
    let s = summary(raw, &final_text, &polish_summary);
    FormatResult {
        text: final_text,
        disposition: "insert".to_string(),
        summary: s,
    }
}

/// Short public alias for [`format_transcript`].
pub fn format(
    raw: &str,
    context: &str,
    field: Option<Field>,
    settings: Option<FormatSettings>,
    vocabulary: Option<VocabularyInput>,
) -> FormatResult {
    format_transcript(raw, context, field, settings, vocabulary)
}
