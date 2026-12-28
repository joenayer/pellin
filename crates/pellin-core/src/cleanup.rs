//! Rule-based English transcript cleanup (pure functions, no I/O).
//!
//! Port of `flow/cleanup.py` from the Pellin 2.3.28 tree. Pipeline:
//! strip and collapse whitespace; drop standalone fillers; collapse
//! adjacent duplicate words; remove spaces before ``. , ! ? ; :``;
//! optionally punctuate (capitalize sentence starts, ensure a
//! ``.`` / ``!`` / ``?`` end mark); optionally strip a trailing spoken
//! ``press enter`` and append ``\n``.

use std::collections::HashSet;
use std::sync::LazyLock;

use fancy_regex::{Captures, Regex};

use crate::pyutil::{
    captures_iter, count_matches, first_capture, group_idx, is_match, match_at_start, py_casefold,
    py_isdigit_str, py_lower, re_new, search_range, sub_fn, sub_template,
};

/// The three `flow.config.Settings` fields `clean` reads, with the
/// shipped defaults (`cleanup_fillers=True`, `cleanup_punctuate=True`,
/// `press_enter_phrase=False`).
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct CleanupSettings {
    pub cleanup_fillers: bool,
    pub cleanup_punctuate: bool,
    pub press_enter_phrase: bool,
}

impl Default for CleanupSettings {
    fn default() -> Self {
        CleanupSettings {
            cleanup_fillers: true,
            cleanup_punctuate: true,
            press_enter_phrase: false,
        }
    }
}

static FILLERS: LazyLock<HashSet<&'static str>> = LazyLock::new(|| {
    ["um", "uh", "er", "ah", "umm", "hmm", "erm", "uhm", "uhh"]
        .into_iter()
        .collect()
});

static PRONOUN_I_CONTRACTION_RE: LazyLock<Regex> =
    LazyLock::new(|| re_new(r"\bi(?=['\u{2019}](?:m|ll|ve|d)\b)"));
static PRONOUN_I_RE: LazyLock<Regex> = LazyLock::new(|| re_new(r"(?<![\w.])i(?![\w.])"));
static SPACE_BEFORE_PUNCT_RE: LazyLock<Regex> = LazyLock::new(|| re_new(r"\s+([.,!?;:])"));
static INITIALISM_SPACED_RE: LazyLock<Regex> = LazyLock::new(|| {
    re_new(r"(?<![\w.])(?:(?:[A-Za-z]\.[ ]*){2,}[A-Za-z](?![\w.])|(?:[A-Za-z]\.[ ]*){2,})")
});
static PRESS_ENTER_RE: LazyLock<Regex> = LazyLock::new(|| re_new(r"(?i)(?:^|\s)press\s+enter\s*$"));

const END_MARKS: &str = ".!?";
const FILLER_PUNCT: &str = ".,!?;:\"'()[]{}";

/// Capitalise the standalone pronoun *i* and its contractions.
pub fn capitalise_pronoun_i(text: &str) -> String {
    let text = sub_template(text, &PRONOUN_I_CONTRACTION_RE, "I");
    sub_template(&text, &PRONOUN_I_RE, "I")
}

/// Return a polished transcript. Pure: no I/O.
pub fn clean(text: &str, settings: &CleanupSettings) -> String {
    let mut text = text.split_whitespace().collect::<Vec<_>>().join(" ");
    if text.is_empty() {
        return String::new();
    }

    text = apply_self_correction(&text);
    text = apply_spoken_edits(&text, false);
    if settings.cleanup_fillers {
        text = drop_fillers(&text);
    }
    text = collapse_duplicate_words(&text);
    text = sub_template(&text, &SPACE_BEFORE_PUNCT_RE, r"\1");
    // R13: a decimal point the recognizer spaced out ("5 . 30") is one
    // number, and a currency symbol hugs its amount ("$ 5" -> "$5").
    text = sub_template(&text, &re_new(r"(\d)\s+\.\s*(\d)"), r"\1.\2");
    text = sub_template(&text, &re_new(r"(\d)\.\s+(\d)"), r"\1.\2");
    text = sub_template(&text, &re_new(r"([$£€])\s+(\d)"), r"\1\2");
    // R13 wave-2: percent hugging, digit colons, bracket hugging.
    text = sub_template(&text, &re_new(r"(\d)\s+%"), r"\1%");
    text = sub_template(&text, &re_new(r"(\d)\s+:\s*(\d)"), r"\1:\2");
    text = sub_template(&text, &re_new(r"(\d):\s+(\d)"), r"\1:\2");
    text = sub_template(&text, &re_new(r"\(\s+"), "(");
    text = sub_template(&text, &re_new(r"\s+\)"), ")");
    text = sub_template(&text, &re_new(r"\[\s+"), "[");
    text = sub_template(&text, &re_new(r"\s+\]"), "]");
    // R13 wave-2 (item 15): spaced-out contractions rejoin.
    text = sub_template(
        &text,
        &re_new(r"(?i)\b([a-z]+)\s*'\s*(t|s|m|d|re|ve|ll)\b"),
        r"\1'\2",
    );
    // R13 wave-2 (item 16): punctuation glued to the next word.
    text = sub_template(&text, &re_new(r"([,;:!?])([A-Za-z])"), r"\1 \2");
    // R13 wave-2 RSI: spaced-out initialisms join whole.
    text = sub_fn(&text, &INITIALISM_SPACED_RE, |caps| {
        join_initialism(&group_idx(caps, 0))
    });
    text = text.trim().to_string();

    let mut add_newline = false;
    if settings.press_enter_phrase {
        let (stripped, found) = strip_press_enter(&text);
        text = stripped;
        add_newline = found;
    }

    if settings.cleanup_punctuate {
        text = punctuate(&text);
        // R13 recovery: pronoun capitalisation belongs to the
        // punctuating polish pass.
        text = capitalise_pronoun_i(&text);
    }

    if add_newline {
        text.push('\n');
    }
    text
}

fn join_initialism(whole: &str) -> String {
    let stripped = whole.trim();
    if !stripped.ends_with('.') {
        if let Some(last) = stripped.chars().last() {
            let folded = py_casefold(&last.to_string());
            if folded == "a" || folded == "i" {
                return whole.to_string();
            }
        }
    }
    let compact: String = whole.chars().filter(|c| !c.is_whitespace()).collect();
    if whole.ends_with(' ') {
        format!("{compact} ")
    } else {
        compact
    }
}

// -- Self-correction (D-062) ------------------------------------------------

static SCRATCH_THAT_RE: LazyLock<Regex> =
    LazyLock::new(|| re_new(r"(?i)\b(?:wait,\s*|wait\s+)?scratch\s+that\b"));
static SCRATCH_ORDINARY_AFTER_RE: LazyLock<Regex> =
    LazyLock::new(|| re_new(r"(?i)(?:idea|thought|proposal|plan|from|off)\b"));
static NO_OR_I_MEAN_RE: LazyLock<Regex> = LazyLock::new(|| {
    re_new(r"(?i)(?:(?:,\s*(?:no|I mean|no wait|wait))+\s*,\s*|\bno wait\b[ \t]*,?[ \t]*)")
});
static WORD_TOKEN_RE: LazyLock<Regex> =
    LazyLock::new(|| re_new(r"[A-Za-z0-9][A-Za-z0-9'\u{2019}-]*"));

static CORRECTION_VERBS: LazyLock<HashSet<&'static str>> = LazyLock::new(|| {
    "need needs want wants buy buys get gets bring brings take takes \
     give gives send sends meet meets call calls use uses like likes \
     pick picks choose chooses add adds put puts show shows tell tells \
     said says say go goes come comes"
        .split_whitespace()
        .collect()
});
static PHRASE_STOP_WORDS: LazyLock<HashSet<&'static str>> = LazyLock::new(|| {
    "i we you he she it they me him her us them \
     is are was were be been am \
     need needs want wants buy buys get gets bring brings take takes \
     give gives send sends meet meets call calls use uses like likes \
     pick picks choose chooses add adds put puts show shows tell tells \
     said says say go goes come comes \
     on in at for to with from by of"
        .split_whitespace()
        .collect()
});
static PHRASE_FOLLOW_WORDS: LazyLock<HashSet<&'static str>> = LazyLock::new(|| {
    "for to with on in at from by and but or please"
        .split_whitespace()
        .collect()
});
static DETERMINERS: LazyLock<HashSet<&'static str>> = LazyLock::new(|| {
    "the a an my your his her their our this that"
        .split_whitespace()
        .collect()
});
static PRONOUN_HEADS: LazyLock<HashSet<&'static str>> = LazyLock::new(|| {
    ["i", "you", "he", "she", "we", "they"]
        .into_iter()
        .collect()
});

/// One word token with its byte range in the scanned string.
#[derive(Debug, Clone)]
struct Token {
    start: usize,
    end: usize,
    text: String,
}

fn word_tokens(text: &str) -> Vec<Token> {
    captures_iter(&WORD_TOKEN_RE, text)
        .iter()
        .map(|caps| {
            let m = caps.get(0).expect("group 0");
            Token {
                start: m.start(),
                end: m.end(),
                text: m.as_str().to_string(),
            }
        })
        .collect()
}

fn token_words(text: &str) -> Vec<String> {
    word_tokens(text)
        .iter()
        .map(|t| py_lower(&t.text))
        .collect()
}

fn restates_clause(clause: &str, rest: &str) -> bool {
    let clause_words = token_words(clause);
    let rest_words = token_words(rest);
    if clause_words.is_empty() || rest_words.is_empty() {
        return false;
    }
    if rest_words[0] == clause_words[0] {
        return true;
    }
    let verb = clause_words
        .iter()
        .find(|w| CORRECTION_VERBS.contains(w.as_str()));
    let verb = match verb {
        Some(v) => v.clone(),
        None => return false,
    };
    let tail: &[String] = if PRONOUN_HEADS.contains(rest_words[0].as_str()) {
        &rest_words[1..]
    } else {
        &rest_words[..]
    };
    !tail.is_empty() && tail[0] == verb
}

fn scratch_that(text: &str) -> String {
    let matches = captures_iter(&SCRATCH_THAT_RE, text);
    if matches.len() != 1 {
        return text.to_string();
    }
    let m = matches[0].get(0).expect("group 0");
    let before = &text[..m.start()];
    let after = &text[m.end()..];
    let rest = after.trim_start();
    if match_at_start(&SCRATCH_ORDINARY_AFTER_RE, rest).is_some() {
        return text.to_string(); // ordinary prose use, not a correction command
    }
    // The superseded clause starts after the last sentence boundary.
    let mut cut = 0usize;
    for (byte, ch) in before.char_indices() {
        if ".!?\n".contains(ch) {
            cut = byte + ch.len_utf8();
        }
    }
    if !before[cut..].chars().any(|c| c.is_ascii_alphanumeric()) {
        return text.to_string(); // nothing was actually superseded
    }
    let mut rest = rest;
    if let Some(first) = rest.chars().next() {
        if ".!?,;:".contains(first) {
            rest = rest[first.len_utf8()..].trim_start();
        }
    }
    if rest.is_empty() {
        return text.to_string(); // end-of-take standalone marker: inert
    }
    if !restates_clause(&before[cut..], rest) {
        return text.to_string();
    }
    let head = before[..cut].trim();
    let result = if !head.is_empty() {
        format!("{head} {rest}").trim().to_string()
    } else {
        rest.trim().to_string()
    };
    if result.is_empty() {
        text.to_string()
    } else {
        result
    }
}

fn noun_phrase_correction(text: &str) -> String {
    let matches = captures_iter(&NO_OR_I_MEAN_RE, text);
    if matches.len() != 1 {
        return text.to_string();
    }
    let m = matches[0].get(0).expect("group 0");
    let match_text = m.as_str();
    let before = &text[..m.start()];
    let after_full = &text[m.end()..];
    if !match_text.starts_with(',') {
        // F4-16 bare form: ", "-less "no wait" needs the restated-verb
        // evidence before any splice is trusted.
        let tail_words = token_words(after_full);
        let head_words = token_words(before);
        if tail_words.is_empty()
            || (!CORRECTION_VERBS.contains(tail_words[0].as_str())
                && (head_words.is_empty() || tail_words[0] != head_words[0]))
        {
            return text.to_string();
        }
    }
    let head_tokens = word_tokens(before);
    if head_tokens.is_empty() {
        return text.to_string();
    }
    // Scan back over at most four words: stop (exclusively) at a clause
    // anchor, stop (inclusively) at a determiner, which opens the phrase.
    let mut first_start: Option<usize> = None;
    let mut taken = 0usize;
    for token in head_tokens.iter().rev() {
        let word = py_lower(&token.text);
        if PHRASE_STOP_WORDS.contains(word.as_str()) {
            break;
        }
        first_start = Some(token.start);
        taken += 1;
        if DETERMINERS.contains(word.as_str()) || taken >= 4 {
            break;
        }
    }
    let first_start = match first_start {
        Some(s) => s,
        None => return text.to_string(),
    };
    let first_phrase = &before[first_start..];
    if first_phrase.chars().any(|c| ".,;:!?\n".contains(c)) {
        return text.to_string();
    }
    // Skip a restated governing phrase repeated at the replacement's head.
    let prior_tokens = word_tokens(&before[..first_start]);
    let all_tail_tokens = word_tokens(after_full);
    let mut skip = 0usize;
    if !all_tail_tokens.is_empty() {
        let max_skip = prior_tokens.len().min(all_tail_tokens.len() - 1);
        for size in (1..=max_skip).rev() {
            let tail_head: Vec<String> = all_tail_tokens[..size]
                .iter()
                .map(|t| py_lower(&t.text))
                .collect();
            let prior_tail: Vec<String> = prior_tokens[prior_tokens.len() - size..]
                .iter()
                .map(|t| py_lower(&t.text))
                .collect();
            if tail_head == prior_tail {
                skip = size;
                break;
            }
        }
    }
    let after_offset = if skip > 0 {
        all_tail_tokens[skip].start
    } else {
        0
    };
    let after = &after_full[after_offset..];
    let tail_tokens = word_tokens(after);
    let mut second_end: Option<usize> = None;
    let mut taken = 0usize;
    for token in &tail_tokens {
        let word = py_lower(&token.text);
        if taken > 0
            && (PHRASE_FOLLOW_WORDS.contains(word.as_str())
                || PHRASE_STOP_WORDS.contains(word.as_str()))
        {
            break;
        }
        second_end = Some(token.end);
        taken += 1;
        if taken >= 4 {
            break;
        }
    }
    let second_end = match second_end {
        Some(e) => e,
        None => return text.to_string(),
    };
    let second_phrase = &after[..second_end];
    if py_lower(first_phrase.trim()) == py_lower(second_phrase.trim()) {
        return text.to_string();
    }
    // Both sides carry a prepositional phrase: correct the whole
    // object+PP span instead.
    let head_prior = word_tokens(&before[..first_start]);
    if !head_prior.is_empty()
        && PHRASE_FOLLOW_WORDS.contains(py_lower(&head_prior[head_prior.len() - 1].text).as_str())
        && taken < tail_tokens.len()
        && PHRASE_FOLLOW_WORDS.contains(py_lower(&tail_tokens[taken].text).as_str())
    {
        let mut full_end: Option<usize> = None;
        let mut pp_taken = 0usize;
        for token in &tail_tokens[taken + 1..] {
            let word = py_lower(&token.text);
            if PHRASE_FOLLOW_WORDS.contains(word.as_str())
                || PHRASE_STOP_WORDS.contains(word.as_str())
            {
                break;
            }
            full_end = Some(token.end);
            pp_taken += 1;
            if pp_taken >= 4 {
                break;
            }
        }
        if let Some(full_end) = full_end {
            if !after[second_end..full_end]
                .chars()
                .any(|c| ".,;:!?\n".contains(c))
            {
                let mut object_start: Option<usize> = None;
                let mut object_taken = 0usize;
                for token in head_prior[..head_prior.len() - 1].iter().rev() {
                    let word = py_lower(&token.text);
                    if PHRASE_STOP_WORDS.contains(word.as_str()) {
                        break;
                    }
                    object_start = Some(token.start);
                    object_taken += 1;
                    if DETERMINERS.contains(word.as_str()) || object_taken >= 4 {
                        break;
                    }
                }
                let object_start = match object_start {
                    Some(s) => s,
                    None => return text.to_string(),
                };
                let object_phrase = &before[object_start..head_prior[head_prior.len() - 1].start];
                if object_phrase.chars().any(|c| ".,;:!?\n".contains(c)) {
                    return text.to_string();
                }
                return format!(
                    "{}{}{}",
                    &before[..object_start],
                    &after[..full_end],
                    &after[full_end..]
                );
            }
        }
    }
    // "at home, no, at work": a repeated preposition opening the second
    // phrase is the same one, not a second one.
    let prior: Vec<String> = token_words(&before[..first_start]);
    let second_words: Vec<&str> = second_phrase.split_whitespace().collect();
    let mut second_phrase_owned: Option<String> = None;
    if !prior.is_empty()
        && PHRASE_FOLLOW_WORDS.contains(prior[prior.len() - 1].as_str())
        && !second_words.is_empty()
        && py_lower(second_words[0]) == prior[prior.len() - 1]
    {
        let joined = second_words[1..].join(" ");
        if joined.is_empty() {
            return text.to_string();
        }
        second_phrase_owned = Some(joined);
    }
    let second = second_phrase_owned.as_deref().unwrap_or(second_phrase);
    format!(
        "{}{}{}",
        &before[..first_start],
        second,
        &after[second_end..]
    )
}

/// Apply the one guarded self-correction in *text*, if there is one.
///
/// Two or more markers, or a marker without clear boundaries, returns
/// the text untouched.
pub fn apply_self_correction(text: &str) -> String {
    let markers = count_matches(&SCRATCH_THAT_RE, text) + count_matches(&NO_OR_I_MEAN_RE, text);
    if markers != 1 {
        return text.to_string();
    }
    if is_match(&SCRATCH_THAT_RE, text) {
        scratch_that(text)
    } else {
        noun_phrase_correction(text)
    }
}

// -- In-take spoken edits (D-077 Part 1) ------------------------------------

static SPOKEN_EDIT_RE: LazyLock<Regex> =
    LazyLock::new(|| re_new(r"(?i)\bdelete\s+last\s+(sentence|word|line)\b"));
static SPOKEN_EDIT_BEFORE_RE: LazyLock<Regex> =
    LazyLock::new(|| re_new(r"(?i)delete\s+last\s+(?:sentence|word|line)$"));
static ALPHA_RUN_RE: LazyLock<Regex> = LazyLock::new(|| re_new(r"[A-Za-z]+"));

static SPOKEN_EDIT_FOLLOW_GUARD: LazyLock<HashSet<&'static str>> =
    LazyLock::new(|| ["of", "from", "in"].into_iter().collect());

fn trim_start_space_tab(s: &str) -> &str {
    s.trim_start_matches([' ', '\t'])
}

fn trim_end_space_tab(s: &str) -> &str {
    s.trim_end_matches([' ', '\t'])
}

fn trim_end_space_tab_nl(s: &str) -> &str {
    s.trim_end_matches([' ', '\t', '\n'])
}

fn spoken_edit_actionable(text: &str, caps: &Captures<'_>, multiline: bool) -> bool {
    let whole = caps.get(0).expect("group 0");
    if group_idx(caps, 1).to_lowercase() == "line" && !multiline {
        return false;
    }
    let rest = trim_start_space_tab(&text[whole.end()..]);
    if let Some(follower) = match_at_start(&ALPHA_RUN_RE, rest) {
        let word = py_lower(&group_idx(&follower, 0));
        if SPOKEN_EDIT_FOLLOW_GUARD.contains(word.as_str()) {
            return false;
        }
    }
    let before = trim_end_space_tab(&text[..whole.start()]);
    if before.is_empty() || before.ends_with(['.', '!', '?', '\n']) {
        return true;
    }
    search_range(&SPOKEN_EDIT_BEFORE_RE, before).is_some()
}

fn apply_one_spoken_edit(text: &str, caps: &Captures<'_>) -> String {
    let whole = caps.get(0).expect("group 0");
    let kind = group_idx(caps, 1).to_lowercase();
    let core = &text[..whole.start()];
    let after = &text[whole.end()..];
    let mut tail = trim_start_space_tab(after);
    if tail.starts_with(['.', '!', '?']) {
        // The command was its own sentence; its end mark is not content.
        tail = trim_start_space_tab(&tail[1..]);
    }
    let new_core: String = match kind.as_str() {
        "word" => {
            let stripped = trim_end_space_tab_nl(core).trim_end_matches(['.', '!', '?']);
            let tokens = word_tokens(stripped);
            match tokens.last() {
                Some(last) => trim_end_space_tab(&stripped[..last.start]).to_string(),
                None => stripped.to_string(),
            }
        }
        "sentence" => {
            let stripped = trim_end_space_tab_nl(core);
            if stripped.is_empty() {
                String::new()
            } else if stripped.ends_with(['.', '!', '?']) {
                let inner = &stripped[..stripped.len() - 1];
                let prev = ['.', '!', '?', '\n']
                    .iter()
                    .filter_map(|ch| inner.rfind(*ch).map(|p| p as i64))
                    .max()
                    .unwrap_or(-1);
                let start = if prev >= 0 { (prev + 1) as usize } else { 0 };
                trim_end_space_tab_nl(&stripped[start..]).to_string()
            } else {
                let last = ['.', '!', '?', '\n']
                    .iter()
                    .filter_map(|ch| stripped.rfind(*ch).map(|p| p as i64))
                    .max()
                    .unwrap_or(-1);
                let start = if last >= 0 { (last + 1) as usize } else { 0 };
                trim_end_space_tab_nl(&stripped[start..]).to_string()
            }
        }
        _ => {
            // line
            let stripped = trim_end_space_tab_nl(core);
            match stripped.rfind('\n') {
                Some(cut) => trim_end_space_tab(&stripped[..cut]).to_string(),
                None => String::new(),
            }
        }
    };
    if !new_core.is_empty()
        && !tail.is_empty()
        && !tail.starts_with('\n')
        && !new_core.ends_with('\n')
    {
        format!("{new_core} {tail}")
    } else {
        format!("{new_core}{tail}")
    }
}

/// Apply in-take "delete last sentence/word/line" edits — narrowly.
///
/// The edit fires only when the take IS the command: every phrase
/// match must be actionable and nothing but whitespace and punctuation
/// may remain once the commands are removed.
pub fn apply_spoken_edits(text: &str, multiline: bool) -> String {
    let matches = captures_iter(&SPOKEN_EDIT_RE, text);
    if matches.is_empty() {
        return text.to_string();
    }
    let mut remainder = String::new();
    let mut pos = 0usize;
    for caps in &matches {
        let whole = caps.get(0).expect("group 0");
        if !spoken_edit_actionable(text, caps, multiline) {
            return text.to_string(); // a prose use anywhere keeps the take literal
        }
        remainder.push_str(&text[pos..whole.start()]);
        pos = whole.end();
    }
    remainder.push_str(&text[pos..]);
    if remainder.chars().any(|c| c.is_ascii_alphanumeric()) {
        return text.to_string(); // prose shares the take: phrases are content
    }
    // The take is only commands: apply them (they consume the take).
    let mut text = text.to_string();
    for _ in 0..8 {
        let mut target: Option<Captures<'_>> = None;
        for caps in captures_iter(&SPOKEN_EDIT_RE, &text) {
            if spoken_edit_actionable(&text, &caps, multiline) {
                target = Some(caps);
                break;
            }
        }
        let target = match target {
            Some(t) => t,
            None => return text,
        };
        text = apply_one_spoken_edit(&text, &target);
    }
    text
}

fn word_core(token: &str) -> String {
    py_lower(token.trim_matches(|c| FILLER_PUNCT.contains(c)))
}

fn drop_fillers(text: &str) -> String {
    text.split_whitespace()
        .filter(|tok| !FILLERS.contains(word_core(tok).as_str()))
        .collect::<Vec<_>>()
        .join(" ")
}

static NUMBER_WORDS: LazyLock<HashSet<&'static str>> = LazyLock::new(|| {
    "zero oh nought one two three four five six seven eight nine ten eleven \
     twelve thirteen fourteen fifteen sixteen seventeen eighteen \
     nineteen twenty thirty forty fifty sixty seventy eighty ninety \
     hundred thousand million billion"
        .split_whitespace()
        .collect()
});
static GRAMMATICAL_DOUBLES: LazyLock<HashSet<&'static str>> =
    LazyLock::new(|| ["had", "that", "is"].into_iter().collect());

fn is_number_token(token: &str) -> bool {
    let core = word_core(token);
    NUMBER_WORDS.contains(core.as_str()) || py_isdigit_str(&core)
}

fn collapse_duplicate_words(text: &str) -> String {
    let words: Vec<&str> = text.split_whitespace().collect();
    if words.is_empty() {
        return String::new();
    }
    let mut out: Vec<String> = vec![words[0].to_string()];
    for word in &words[1..] {
        let core = word_core(word);
        let prev_core = word_core(out.last().expect("out is non-empty"));
        if core != prev_core || is_number_token(word) || GRAMMATICAL_DOUBLES.contains(core.as_str())
        {
            out.push(word.to_string());
        } else if out
            .last()
            .expect("out is non-empty")
            .trim_end_matches(['"', '\'', '\u{2019}', '\u{201d}', ')', ']', '}'])
            .ends_with(['.', '!', '?'])
        {
            // R13: a repeat across a sentence boundary is a fresh sentence.
            out.push(word.to_string());
        } else if out
            .last()
            .expect("out is non-empty")
            .ends_with([',', ';', ':'])
        {
            // The separator was the pause, not punctuation the speaker keeps.
            let last = out.last_mut().expect("out is non-empty");
            let trimmed = last.trim_end_matches([',', ';', ':']).to_string();
            *last = trimmed;
        }
    }
    out.join(" ")
}

fn strip_press_enter(text: &str) -> (String, bool) {
    match search_range(&PRESS_ENTER_RE, text) {
        None => (text.to_string(), false),
        Some((start, _)) => (text[..start].trim().to_string(), true),
    }
}

// Abbreviations whose full stop does not end a sentence in punctuate.
static NON_SENTENCE_ABBREVIATIONS: LazyLock<HashSet<&'static str>> = LazyLock::new(|| {
    "etc vs fig approx dept est inc ltd"
        .split_whitespace()
        .collect()
});
static INITIALISM_DOT_RE: LazyLock<Regex> = LazyLock::new(|| re_new(r"(?:[A-Za-z]\.){2,}$"));
static TRAILING_WORD_DOT_RE: LazyLock<Regex> = LazyLock::new(|| re_new(r"([A-Za-z]+)\.$"));

fn dot_ends_sentence(chars: &[char], index: usize) -> bool {
    let prev_char = if index > 0 { chars[index - 1] } else { '\0' };
    let next_char = if index + 1 < chars.len() {
        chars[index + 1]
    } else {
        '\0'
    };
    if prev_char.is_numeric() && next_char.is_numeric() {
        return false;
    }
    if prev_char.is_alphabetic() && next_char.is_alphabetic() {
        return false;
    }
    let before: String = chars[..=index].iter().collect();
    if is_match(&INITIALISM_DOT_RE, &before) {
        return false;
    }
    if let Some(caps) = first_capture(&TRAILING_WORD_DOT_RE, &before) {
        let word = py_lower(&group_idx(&caps, 1));
        if NON_SENTENCE_ABBREVIATIONS.contains(word.as_str()) {
            return false;
        }
    }
    true
}

fn punctuate(text: &str) -> String {
    if text.is_empty() {
        return text.to_string();
    }
    let chars: Vec<char> = text.chars().collect();
    let mut pieces: Vec<String> = chars.iter().map(|c| c.to_string()).collect();
    let mut cap_next = true;
    for (i, ch) in chars.iter().enumerate() {
        if cap_next && ch.is_alphabetic() {
            pieces[i] = ch.to_uppercase().collect();
            cap_next = false;
        } else if cap_next && crate::pyutil::py_isdigit_char(*ch) {
            // R13: a sentence opening with a number has begun its word.
            cap_next = false;
        } else if END_MARKS.contains(*ch) {
            if *ch == '.'
                && ((i > 0 && chars[i - 1] == '.') || (i + 1 < chars.len() && chars[i + 1] == '.'))
            {
                // R13: an ellipsis trails off — it does not end the sentence.
                cap_next = false;
            } else {
                cap_next = *ch != '.' || dot_ends_sentence(&chars, i);
            }
        }
    }
    let text = pieces.concat();
    let tchars: Vec<char> = text.chars().collect();
    if !END_MARKS.contains(*tchars.last().expect("text is non-empty")) {
        // R13: a closing quote after the end mark completes the sentence.
        let core: String = text
            .trim_end_matches(['"', '\'', '\u{201d}', '\u{2019}'])
            .to_string();
        if core != text && !core.is_empty() && END_MARKS.contains(core.chars().last().unwrap()) {
            return text;
        }
        if !core.is_empty() && ",;:".contains(core.chars().last().unwrap()) {
            // R13: a trailing fragment mark becomes the period.
            let at = core.chars().count() - 1;
            let mut out: Vec<char> = tchars.clone();
            out[at] = '.';
            return out.into_iter().collect();
        }
        return format!("{text}.");
    }
    text
}
