//! Finds the artists in names like "A, B & C" or "A feat. B". The Android app does the same in
//! `Artists.kt`, and `web/src/lib/artists.vectors.json` keeps the two alike: change all three.

use crate::routes::tracks::in_clause;
use rusqlite::{Connection, params_from_iter};
use std::collections::{BTreeMap, HashMap, HashSet};
use unicode_normalization::UnicodeNormalization;

/// Acts with a separator in their name.
const ACTS: [&str; 34] = [
    "above & beyond",
    "aly & aj",
    "angus & julia stone",
    "ashford & simpson",
    "belle & sebastian",
    "blood, sweat & tears",
    "brooks & dunn",
    "captain & tennille",
    "chloe x halle",
    "coheed & cambria",
    "crosby, stills & nash",
    "crosby, stills, nash & young",
    "dan + shay",
    "daryl hall & john oates",
    "dimitri vegas & like mike",
    "earth, wind & fire",
    "emerson, lake & palmer",
    "hall & oates",
    "ike & tina turner",
    "iron & wine",
    "loggins & messina",
    "macklemore & ryan lewis",
    "medeski, martin & wood",
    "mumford & sons",
    "now, now",
    "peaches & herb",
    "peter, paul & mary",
    "peter, paul and mary",
    "sam & dave",
    "seals & crofts",
    "simon & garfunkel",
    "sonny & cher",
    "tyler, the creator",
    "years & years",
];

const FEATURING: [&str; 5] = ["featuring ", "feat.", "feat ", "ft.", "ft "];
/// "X & The Y" is one act, and "X, Jr." one person.
const NEVER_ALONE: [&str; 8] = ["the", "jr", "jr.", "sr", "sr.", "friends", "sons", "company"];
const NEVER_FIRST: [&str; 4] = ["the ", "his ", "her ", "their "];
/// With this many songs under one name it is an act of its own.
const ACT_SONGS: usize = 3;
/// The same for lists with commas, which are hardly ever an act.
const LIST_ACT_SONGS: usize = 5;

/// One spelling for names that differ in case, width or spaces.
pub fn artist_key(name: &str) -> String {
    let folded = name.nfkc().collect::<String>().to_lowercase();
    folded.split_whitespace().collect::<Vec<_>>().join(" ")
}

#[derive(Clone, Copy, PartialEq)]
enum Before {
    /// Nothing, or a separator that is never part of a name.
    Sure,
    Featuring,
    List,
}

struct Part<'a> {
    text: &'a str,
    before: Before,
}

/// Where the names of [`ACTS`] stand in `lower`.
fn acts_in(lower: &str) -> Vec<(usize, usize)> {
    let mut found = Vec::new();
    for act in ACTS {
        for (start, _) in lower.match_indices(act) {
            let end = start + act.len();
            let opens = start == 0 || matches!(lower.as_bytes()[start - 1], b' ' | b'(' | b'[' | b';');
            let closes = end == lower.len() || matches!(lower.as_bytes()[end], b' ' | b',' | b')' | b']' | b';');
            if opens && closes {
                found.push((start, end));
            }
        }
    }
    found
}

/// The length of the separator at the start of `rest`, and what it says about the name behind it.
fn separator(rest: &str) -> Option<(usize, Before)> {
    for (text, before) in [(";", Before::Sure), (" / ", Before::Sure), (" x ", Before::Sure), (" × ", Before::Sure), (", ", Before::List)] {
        if rest.starts_with(text) {
            return Some((text.len(), before));
        }
    }
    let word = rest.strip_prefix(' ')?;
    let word = word.strip_prefix(['(', '[']).unwrap_or(word);
    let featuring = FEATURING.iter().find(|f| word.starts_with(**f))?;
    Some((rest.len() - word.len() + featuring.len(), Before::Featuring))
}

/// Cuts `name` at everything but "&" and "+".
fn parts(name: &str) -> Vec<Part<'_>> {
    let lower = name.to_ascii_lowercase();
    let acts = acts_in(&lower);
    let mut out = Vec::new();
    let (mut start, mut before) = (0, Before::Sure);
    let mut at = 0;
    while at < name.len() {
        let free = name.is_char_boundary(at) && !acts.iter().any(|(from, to)| (*from..*to).contains(&at));
        // Only a small x stands between names, "TOMORROW X TOGETHER" is one.
        let found = separator(&lower[at..]).filter(|_| free && !name[at..].starts_with(" X "));
        if let Some((len, next)) = found {
            out.push(Part { text: &name[start..at], before });
            (start, before) = (at + len, next);
            at += len;
        } else {
            at += name[at..].chars().next().map_or(1, char::len_utf8);
        }
    }
    out.push(Part { text: &name[start..], before });
    for part in &mut out {
        part.text = part.text.trim();
        // What is left of "(feat. X)".
        for (open, close) in [('(', ')'), ('[', ']')] {
            if part.text.ends_with(close) && !part.text.contains(open) {
                part.text = part.text[..part.text.len() - 1].trim_end();
            }
        }
    }
    out.retain(|part| !part.text.is_empty());
    out
}

fn is_addition(text: &str) -> bool {
    let lower = text.trim().to_ascii_lowercase();
    NEVER_ALONE.contains(&lower.as_str()) || NEVER_FIRST.iter().any(|word| lower.starts_with(word))
}

/// Cuts at every one of `words` that is not inside an act.
fn cut<'a>(text: &'a str, words: &[&str]) -> Vec<&'a str> {
    let lower = text.to_ascii_lowercase();
    let acts = acts_in(&lower);
    let mut at: Vec<(usize, usize)> = words
        .iter()
        .flat_map(|word| lower.match_indices(word).map(|(i, found)| (i, i + found.len())))
        .filter(|(i, _)| !acts.iter().any(|(from, to)| (*from..*to).contains(i)))
        .collect();
    at.sort_unstable();
    let mut out = Vec::new();
    let mut start = 0;
    for (from, to) in at {
        // "A & & B"
        if from < start {
            continue;
        }
        out.push(text[start..from].trim());
        start = to;
    }
    out.push(text[start..].trim());
    out.retain(|part| !part.is_empty());
    out
}

/// False for most names, which saves looking at the others.
pub fn may_be_several(name: &str) -> bool {
    parts(name).len() > 1 || cut(name, &[" & ", " + "]).len() > 1
}

/// The artists of a library, found with what all of its names say together.
#[derive(Default)]
pub struct Artists {
    /// Keys of the artists, by the name on the songs.
    by_name: HashMap<String, Vec<String>>,
    /// The most common spelling, by key.
    spelling: HashMap<String, String>,
}

impl Artists {
    /// `names` holds each name with the number of its songs.
    pub fn new(names: impl IntoIterator<Item = (String, usize)>) -> Self {
        let names: BTreeMap<String, usize> = names.into_iter().collect();
        let mut songs: HashMap<String, usize> = HashMap::new();
        for (name, count) in &names {
            *songs.entry(artist_key(name)).or_default() += count;
        }
        let mut alone: HashSet<String> =
            names.keys().filter(|name| !may_be_several(name)).map(|name| artist_key(name)).collect();
        let sure: Vec<(&String, usize, Vec<String>)> =
            names.iter().map(|(name, count)| (name, *count, sure_artists(name, &alone, &songs))).collect();
        let named: Vec<String> = sure
            .iter()
            .flat_map(|(_, _, found)| found)
            .filter(|part| !may_be_several(part))
            .map(|part| artist_key(part))
            .collect();
        alone.extend(named);

        let mut by_name = HashMap::new();
        let mut spellings: HashMap<String, BTreeMap<String, usize>> = HashMap::new();
        for (name, count, found) in sure {
            let mut keys: Vec<String> = Vec::new();
            for artist in found.iter().flat_map(|part| known_artists(part, &alone, &songs)) {
                let key = artist_key(artist);
                *spellings.entry(key.clone()).or_default().entry(artist.to_string()).or_default() += count;
                if !keys.contains(&key) {
                    keys.push(key);
                }
            }
            by_name.insert(name.clone(), keys);
        }
        let spelling = spellings
            .into_iter()
            .map(|(key, found)| {
                let most = found.values().copied().max().unwrap_or(0);
                let name = found.into_iter().find(|(_, count)| *count == most).map(|(name, _)| name);
                (key, name.unwrap_or_default())
            })
            .collect();
        Self { by_name, spelling }
    }

    pub fn of_libraries(c: &Connection, library_ids: &[String]) -> rusqlite::Result<Self> {
        let sql = format!(
            "SELECT artist, COUNT(*) FROM tracks WHERE missing_since IS NULL AND library_id IN ({}) GROUP BY artist",
            in_clause(library_ids.len())
        );
        let names = c
            .prepare(&sql)?
            .query_map(params_from_iter(library_ids), |r| Ok((r.get(0)?, r.get::<_, i64>(1)?.unsigned_abs() as usize)))?
            .collect::<rusqlite::Result<Vec<_>>>()?;
        Ok(Self::new(names))
    }

    /// The keys of the artists a song with this name is by.
    pub fn keys_of(&self, name: &str) -> &[String] {
        self.by_name.get(name).map_or(&[], Vec::as_slice)
    }

    pub fn name_of<'a>(&'a self, key: &'a str) -> &'a str {
        self.spelling.get(key).map_or(key, String::as_str)
    }

    pub fn names_of(&self, name: &str) -> Vec<String> {
        self.keys_of(name).iter().map(|key| self.name_of(key).to_string()).collect()
    }

    /// The names on the songs of one artist. Also accepts a whole name as it is on the songs.
    pub fn names_with(&self, artist: &str) -> Vec<String> {
        let key = artist_key(artist);
        self.by_name
            .iter()
            .filter(|(name, keys)| keys.contains(&key) || artist_key(name) == key)
            .map(|(name, _)| name.clone())
            .collect()
    }
}

/// Everything but "&" and "+" says for itself that there are several artists, or nearly so.
fn sure_artists(name: &str, alone: &HashSet<String>, songs: &HashMap<String, usize>) -> Vec<String> {
    let mut found: Vec<(String, Before)> = Vec::new();
    for part in parts(name) {
        match found.last_mut() {
            Some((last, _)) if part.before == Before::List && is_addition(part.text) && !alone.contains(&artist_key(part.text)) => {
                last.push_str(", ");
                last.push_str(part.text);
            }
            _ => found.push((part.text.to_string(), part.before)),
        }
    }
    let is_list = found.len() > 1 && found.iter().skip(1).all(|(_, before)| *before == Before::List);
    if is_list
        && songs.get(&artist_key(name)).is_some_and(|count| *count >= LIST_ACT_SONGS)
        && !found.iter().any(|(part, _)| alone.contains(&artist_key(part)))
    {
        return vec![name.trim().to_string()];
    }

    let mut out = Vec::new();
    for (i, (part, before)) in found.iter().enumerate() {
        let is_last = found.get(i + 1).is_none_or(|(_, next)| *next != Before::List);
        let words: &[&str] = match before {
            Before::List if is_last => &[" & ", " and "],
            Before::Featuring if is_last => &[" & "],
            _ => &[],
        };
        // "A, B, & C"
        let lower = part.to_ascii_lowercase();
        let skip = ["& ", "and "].iter().find(|word| *before == Before::List && lower.starts_with(**word)).map_or(0, |word| word.len());
        let part = &part[skip..];
        let ends = cut(part, words);
        let is_act = songs.get(&artist_key(part)).is_some_and(|count| *count >= ACT_SONGS);
        if ends.len() > 1 && !is_act && !ends.iter().skip(1).any(|end| is_addition(end) && !alone.contains(&artist_key(end))) {
            out.extend(ends.into_iter().map(str::to_string));
        } else {
            out.push(part.to_string());
        }
    }
    if out.is_empty() { vec![name.trim().to_string()] } else { out }
}

/// "A & B" can be two artists or one act, so other songs have to name one of them alone.
fn known_artists<'a>(name: &'a str, alone: &HashSet<String>, songs: &HashMap<String, usize>) -> Vec<&'a str> {
    let ends = cut(name, &[" & ", " + "]);
    let known: Vec<bool> = ends.iter().map(|end| alone.contains(&artist_key(end))).collect();
    if ends.len() < 2 || known.iter().all(|known| *known) {
        return ends;
    }
    let is_act = songs.get(&artist_key(name)).is_some_and(|count| *count >= ACT_SONGS);
    let has_addition = ends.iter().zip(&known).skip(1).any(|(end, known)| !known && is_addition(end));
    // "Angus & Julia Stone"
    let shares_surname = !known[0] && !ends[0].contains(' ') && ends[1].contains(' ');
    if is_act || has_addition || shares_surname || !known.contains(&true) { vec![name] } else { ends }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn names_are_split_like_in_the_android_app() {
        let vectors: serde_json::Value = serde_json::from_str(include_str!("../../../web/src/lib/artists.vectors.json")).unwrap();
        for vector in vectors.as_array().unwrap() {
            let songs = vector["songs"].as_object().unwrap();
            let artists = Artists::new(songs.iter().map(|(name, count)| (name.clone(), count.as_u64().unwrap() as usize)));
            for (name, expected) in vector["artists"].as_object().unwrap() {
                let expected: Vec<&str> = expected.as_array().unwrap().iter().map(|v| v.as_str().unwrap()).collect();
                assert_eq!(artists.names_of(name), expected, "{name}");
            }
        }
    }

    #[test]
    fn an_artist_is_found_under_every_name() {
        let names = [("Ado", 5), ("ADO", 1), ("Imagine Dragons & Ado", 1), ("Adore", 1)];
        let artists = Artists::new(names.map(|(name, count)| (name.to_string(), count)));
        let mut found = artists.names_with("ado");
        found.sort();
        assert_eq!(found, ["ADO", "Ado", "Imagine Dragons & Ado"]);
        assert_eq!(artists.names_with("Imagine Dragons & Ado"), ["Imagine Dragons & Ado"]);
        assert!(artists.names_with("Nobody").is_empty());
    }

    #[test]
    fn strange_names_do_no_harm() {
        for name in ["", " ", ";", " & ", ", ", "feat.", " feat. ", "(feat. )", "& &", "A & & B", "x", "é feat. ü × 漢字", "İ, ſ & ß", ";;; / / x x ,, "] {
            let artists = Artists::new([(name.to_string(), 1)]);
            assert!(artists.names_of(name).iter().all(|part| part.trim() == part), "{name}");
        }
    }
}
