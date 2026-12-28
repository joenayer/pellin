//! Spoken-number parsing: the `_parse_*` / `_split_*` machinery and
//! word tables of `flow/formatting/engine.py`, ported function for
//! function. Values are `i64` (Python ints are unbounded; dictated
//! amounts never approach the difference — see PORTING.md).

use crate::pyutil::{fmt_grouped, py_casefold};

pub fn ones(word: &str) -> Option<i64> {
    Some(match word {
        "zero" => 0,
        "nought" => 0,
        "one" => 1,
        "two" => 2,
        "three" => 3,
        "four" => 4,
        "five" => 5,
        "six" => 6,
        "seven" => 7,
        "eight" => 8,
        "nine" => 9,
        "ten" => 10,
        "eleven" => 11,
        "twelve" => 12,
        "thirteen" => 13,
        "fourteen" => 14,
        "fifteen" => 15,
        "sixteen" => 16,
        "seventeen" => 17,
        "eighteen" => 18,
        "nineteen" => 19,
        _ => return None,
    })
}

pub fn tens(word: &str) -> Option<i64> {
    Some(match word {
        "twenty" => 20,
        "thirty" => 30,
        "forty" => 40,
        "fifty" => 50,
        "sixty" => 60,
        "seventy" => 70,
        "eighty" => 80,
        "ninety" => 90,
        _ => return None,
    })
}

pub fn scales(word: &str) -> Option<i64> {
    Some(match word {
        "billion" => 1_000_000_000,
        "million" => 1_000_000,
        "thousand" => 1_000,
        _ => return None,
    })
}

/// `_DIGITS`: the under-ten ones plus `oh` (and `nought` via `ones`).
pub fn digits(word: &str) -> Option<i64> {
    if word == "oh" {
        return Some(0);
    }
    match ones(word) {
        Some(v) if v < 10 => Some(v),
        _ => None,
    }
}

pub fn ordinals(word: &str) -> Option<i64> {
    Some(match word {
        "first" => 1,
        "second" => 2,
        "third" => 3,
        "fourth" => 4,
        "fifth" => 5,
        "sixth" => 6,
        "seventh" => 7,
        "eighth" => 8,
        "ninth" => 9,
        "tenth" => 10,
        "eleventh" => 11,
        "twelfth" => 12,
        "thirteenth" => 13,
        "fourteenth" => 14,
        "fifteenth" => 15,
        "sixteenth" => 16,
        "seventeenth" => 17,
        "eighteenth" => 18,
        "nineteenth" => 19,
        "twentieth" => 20,
        "thirtieth" => 30,
        "fortieth" => 40,
        "fiftieth" => 50,
        "sixtieth" => 60,
        "seventieth" => 70,
        "eightieth" => 80,
        "ninetieth" => 90,
        "hundredth" => 100,
        _ => return None,
    })
}

pub const NUMBER_ATOM: &str = "(?:negative|minus|a|zero|nought|oh|one|two|three|four|five|six|seven|eight|nine|ten|eleven|twelve|thirteen|fourteen|fifteen|sixteen|seventeen|eighteen|nineteen|twenty|thirty|forty|fifty|sixty|seventy|eighty|ninety|hundred|thousand|million|billion|and|point)";

pub const ORDINAL_ATOM: &str = "first|second|third|fourth|fifth|sixth|seventh|eighth|ninth|tenth|eleventh|twelfth|thirteenth|fourteenth|fifteenth|sixteenth|seventeenth|eighteenth|nineteenth|twentieth|thirtieth|fortieth|fiftieth|sixtieth|seventieth|eightieth|ninetieth|hundredth";

pub const UNDER_HUNDRED_PHRASE: &str = "(?:(?:twenty|thirty|forty|fifty|sixty|seventy|eighty|ninety)(?:[ -](?:one|two|three|four|five|six|seven|eight|nine))?|zero|nought|one|two|three|four|five|six|seven|eight|nine|ten|eleven|twelve|thirteen|fourteen|fifteen|sixteen|seventeen|eighteen|nineteen)";

pub const CLOCK_HOUR: &str = "one|two|three|four|five|six|seven|eight|nine|ten|eleven|twelve";

pub fn number_phrase() -> String {
    format!("{NUMBER_ATOM}(?:[ -]+{NUMBER_ATOM})*")
}

pub fn ordinal_phrase() -> String {
    format!(
        "(?:{ORDINAL_ATOM}|(?:twenty|thirty|forty|fifty|sixty|seventy|eighty|ninety)[ -](?:first|second|third|fourth|fifth|sixth|seventh|eighth|ninth))"
    )
}

pub const MONTH_PATTERN: &str =
    "January|February|March|April|May|June|July|August|September|October|November|December";

pub fn month_index(casefolded_name: &str) -> Option<u32> {
    Some(match casefolded_name {
        "january" => 1,
        "february" => 2,
        "march" => 3,
        "april" => 4,
        "may" => 5,
        "june" => 6,
        "july" => 7,
        "august" => 8,
        "september" => 9,
        "october" => 10,
        "november" => 11,
        "december" => 12,
        _ => return None,
    })
}

/// `calendar.monthrange(year, month)[1]`.
pub fn days_in_month(year: i64, month: u32) -> u32 {
    match month {
        1 | 3 | 5 | 7 | 8 | 10 | 12 => 31,
        4 | 6 | 9 | 11 => 30,
        2 => {
            if (year % 4 == 0 && year % 100 != 0) || year % 400 == 0 {
                29
            } else {
                28
            }
        }
        _ => 30,
    }
}

pub fn parse_under_hundred(words: &[String]) -> Option<i64> {
    if words.len() == 1 {
        return ones(&words[0]).or_else(|| tens(&words[0]));
    }
    if words.len() == 2 && tens(&words[0]).is_some() && ones(&words[1]).is_some() {
        let tail = ones(&words[1])?;
        if tail > 0 && tail < 10 {
            return Some(tens(&words[0])? + tail);
        }
    }
    None
}

pub fn parse_group(words: &[String]) -> Option<i64> {
    if words.is_empty() {
        return None;
    }
    if !words.iter().any(|w| w == "hundred") {
        return parse_under_hundred(words);
    }
    if words.iter().filter(|w| *w == "hundred").count() != 1 {
        return None;
    }
    let position = words.iter().position(|w| w == "hundred")?;
    let head = &words[..position];
    let multiplier = if head == ["a"] {
        Some(1)
    } else {
        parse_under_hundred(head)
    };
    let multiplier = multiplier?;
    if multiplier == 0 {
        return None;
    }
    let mut value = multiplier * 100;
    let mut rest: &[String] = &words[position + 1..];
    if rest.first().map(|w| w.as_str()) == Some("and") {
        rest = &rest[1..];
    }
    if rest.iter().any(|w| w == "and") {
        return None;
    }
    if !rest.is_empty() {
        let tail = parse_under_hundred(rest)?;
        if tail == 0 {
            return None;
        }
        value += tail;
    }
    Some(value)
}

pub fn parse_integer_words(words: &[String]) -> Option<i64> {
    if words.is_empty() {
        return None;
    }
    let mut total: i64 = 0;
    let mut group: Vec<String> = Vec::new();
    let mut previous_scale: i64 = 10_i64.pow(15);
    let mut saw_scale = false;
    for word in words {
        if let Some(scale) = scales(word) {
            if scale >= previous_scale || group.is_empty() {
                return None;
            }
            let parsed = if group == ["a"] {
                Some(1)
            } else {
                parse_group(&group)
            };
            let parsed = parsed?;
            if parsed == 0 {
                return None;
            }
            total += parsed * scale;
            group = Vec::new();
            previous_scale = scale;
            saw_scale = true;
        } else {
            group.push(word.clone());
        }
    }
    if !group.is_empty() {
        if group.first().map(|w| w.as_str()) == Some("and") && saw_scale {
            group.remove(0);
        }
        let parsed = parse_group(&group)?;
        total += parsed;
    } else if !saw_scale {
        return None;
    }
    Some(total)
}

/// `_split_number_words`: an empty result signals a malformed phrase.
pub fn split_number_words(phrase: &str) -> Vec<String> {
    let mut result: Vec<String> = Vec::new();
    for token in py_casefold(phrase).split_whitespace() {
        if token.contains('-') {
            let parts: Vec<&str> = token.split('-').collect();
            if parts.len() != 2 || tens(parts[0]).is_none() || digits(parts[1]).is_none() {
                return Vec::new();
            }
            result.push(parts[0].to_string());
            result.push(parts[1].to_string());
        } else {
            result.push(token.to_string());
        }
    }
    result
}

pub fn parse_number(phrase: &str) -> Option<String> {
    let mut words = split_number_words(phrase);
    if words.is_empty() {
        return None;
    }
    let negative = words.first().map(|w| w.as_str()) == Some("negative")
        || words.first().map(|w| w.as_str()) == Some("minus");
    if negative {
        words.remove(0);
    }
    let sign = if negative { "-" } else { "" };
    if words.len() >= 2 && words[0] == "oh" && words[1] == "point" {
        let tail = &words[2..];
        if !tail.is_empty() && tail.iter().all(|w| digits(w).is_some()) {
            let frac: String = tail
                .iter()
                .map(|w| digits(w).unwrap().to_string())
                .collect();
            return Some(format!("{sign}0.{frac}"));
        }
        return None;
    }
    if words.is_empty() || words.iter().any(|w| w == "oh") {
        return None;
    }
    if words[0] == "point" {
        let tail = &words[1..];
        if !tail.is_empty() && tail.iter().all(|w| digits(w).is_some()) {
            let frac: String = tail
                .iter()
                .map(|w| digits(w).unwrap().to_string())
                .collect();
            return Some(format!("{sign}0.{frac}"));
        }
        return None;
    }
    if words.iter().any(|w| w == "point") {
        if words.iter().filter(|w| *w == "point").count() != 1 {
            return None;
        }
        let position = words.iter().position(|w| w == "point")?;
        let whole = parse_integer_words(&words[..position])?;
        let mut tail: Vec<String> = words[position + 1..].to_vec();
        let mut scale = "";
        let mut thousand = false;
        if let Some(last) = tail.last() {
            if last == "million" || last == "billion" {
                scale = if last == "million" {
                    " million"
                } else {
                    " billion"
                };
                tail.pop();
            } else if last == "thousand" {
                thousand = true;
                tail.pop();
            }
        }
        if tail.is_empty() || tail.iter().any(|w| digits(w).is_none()) {
            return None;
        }
        let frac: String = tail
            .iter()
            .map(|w| digits(w).unwrap().to_string())
            .collect();
        if thousand {
            let digits_str = format!("{whole}{frac}");
            let shift = 3i64 - frac.len() as i64;
            let rendered = if shift >= 0 {
                let padded = format!("{}{}", digits_str, "0".repeat(shift as usize));
                fmt_grouped(padded.parse::<i64>().ok()?)
            } else {
                let cut = digits_str.len() - (-shift) as usize;
                let head: i64 = digits_str[..cut].parse().ok()?;
                format!("{}.{}", fmt_grouped(head), &digits_str[cut..])
            };
            return Some(format!("{sign}{rendered}"));
        }
        let rendered = format!("{}.{}", fmt_grouped(whole), frac);
        return Some(format!("{sign}{rendered}{scale}"));
    }
    let value = parse_integer_words(&words)?;
    Some(format!("{sign}{}", fmt_grouped(value)))
}

/// The split year form: two under-hundred groups, no scale word.
pub fn split_year(words: &[String]) -> Option<i64> {
    for split in 1..words.len() {
        let head = parse_under_hundred(&words[..split]);
        let tail = parse_under_hundred(&words[split..]);
        if let (Some(head), Some(tail)) = (head, tail) {
            if head >= 10 {
                let value = head * 100 + tail;
                if (1000..=9999).contains(&value) {
                    return Some(value);
                }
            }
        }
    }
    None
}

pub fn parse_year(phrase: &str) -> Option<i64> {
    let words = split_number_words(phrase);
    if words.len() == 3
        && (words[0] == "nineteen" || words[0] == "twenty")
        && words[1] == "oh"
        && digits(&words[2]).is_some()
    {
        return Some((if words[0] == "nineteen" { 1900 } else { 2000 }) + digits(&words[2])?);
    }
    if words.len() >= 2 && (words[0] == "nineteen" || words[0] == "twenty") {
        if let Some(tail) = parse_integer_words(&words[1..]) {
            if (0..100).contains(&tail) {
                return Some((if words[0] == "nineteen" { 1900 } else { 2000 }) + tail);
            }
        }
    }
    if let Some(split) = split_year(&words) {
        return Some(split);
    }
    match parse_integer_words(&words) {
        Some(value) if (1000..=9999).contains(&value) => Some(value),
        _ => None,
    }
}

pub fn ordinal_value(phrase: &str) -> Option<i64> {
    let folded = py_casefold(phrase).replace('-', " ");
    let words: Vec<&str> = folded.split_whitespace().collect();
    if words.len() == 1 {
        return ordinals(words[0]);
    }
    if words.len() == 2 && tens(words[0]).is_some() && ordinals(words[1]).is_some() {
        let tail = ordinals(words[1])?;
        if tail < 10 {
            return Some(tens(words[0])? + tail);
        }
    }
    None
}

pub fn ordinal_render(value: i64) -> String {
    let suffix = if (10..=20).contains(&(value % 100)) {
        "th"
    } else {
        match value % 10 {
            1 => "st",
            2 => "nd",
            3 => "rd",
            _ => "th",
        }
    };
    format!("{value}{suffix}")
}

/// `_small_number`: a 0–59 value from digits or words.
pub fn small_number(phrase: &str) -> Option<i64> {
    let value = if crate::pyutil::py_isdigit_str(phrase) {
        phrase.parse::<i64>().ok()
    } else {
        parse_integer_words(&split_number_words(phrase))
    };
    match value {
        Some(v) if (0..=59).contains(&v) => Some(v),
        _ => None,
    }
}
