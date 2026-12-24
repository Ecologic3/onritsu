//! Answers of the Subsonic API. All of them are built as JSON and turned into XML when that is asked.

use axum::Json;
use axum::http::{StatusCode, header};
use axum::response::{IntoResponse, Response};
use serde_json::{Map, Value, json};

/// The last version of the original API, which OpenSubsonic extends.
const PROTOCOL_VERSION: &str = "1.16.1";

/// An error of the API with its number.
#[derive(Debug, PartialEq, Eq)]
pub struct Failure {
    pub code: u32,
    pub message: String,
}

impl Failure {
    pub fn new(code: u32, message: impl Into<String>) -> Self {
        Self { code, message: message.into() }
    }

    pub fn other(message: impl Into<String>) -> Self {
        Self::new(0, message)
    }

    pub fn missing(parameter: &str) -> Self {
        Self::new(10, format!("The parameter '{parameter}' is missing"))
    }

    pub fn forbidden() -> Self {
        Self::new(50, "Not allowed for this user")
    }

    pub fn not_found(what: &str) -> Self {
        Self::new(70, format!("{what} not found"))
    }
}

impl From<rusqlite::Error> for Failure {
    fn from(err: rusqlite::Error) -> Self {
        tracing::error!("subsonic: {err:#}");
        Self::other("Internal error")
    }
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Format {
    Xml,
    Json,
}

/// `Ok` holds the elements of the answer by name.
pub fn respond(format: Format, result: Result<Value, Failure>) -> Response {
    // Errors are answered with 200 as well, apps read the status in the answer.
    let (status, content) = match result {
        Ok(content) => ("ok", content),
        Err(err) => ("failed", json!({ "error": { "code": err.code, "message": err.message } })),
    };
    let mut answer = Map::new();
    answer.insert("status".into(), status.into());
    answer.insert("version".into(), PROTOCOL_VERSION.into());
    answer.insert("type".into(), "onritsu".into());
    answer.insert("serverVersion".into(), env!("CARGO_PKG_VERSION").into());
    answer.insert("openSubsonic".into(), true.into());
    if let Value::Object(content) = content {
        answer.extend(content);
    }

    let no_store = [(header::CACHE_CONTROL, "no-store")];
    match format {
        Format::Json => (no_store, Json(json!({ "subsonic-response": answer }))).into_response(),
        Format::Xml => {
            answer.insert("xmlns".into(), "http://subsonic.org/restapi".into());
            let mut xml = String::from("<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n");
            write_element(&mut xml, "subsonic-response", &Value::Object(answer));
            (StatusCode::OK, no_store, [(header::CONTENT_TYPE, "application/xml; charset=utf-8")], xml).into_response()
        }
    }
}

/// Leaves out what is not known, as both formats do.
pub fn without_nulls(value: Value) -> Value {
    match value {
        Value::Object(fields) => {
            fields.into_iter().filter(|(_, v)| !v.is_null()).map(|(k, v)| (k, without_nulls(v))).collect()
        }
        Value::Array(items) => items.into_iter().map(without_nulls).collect(),
        other => other,
    }
}

/// Simple values are attributes, apart from `value`, which is the text of its element. Lists repeat
/// the element.
fn write_element(out: &mut String, name: &str, value: &Value) {
    let Value::Object(fields) = value else {
        if !value.is_null() {
            out.push_str(&format!("<{name}>"));
            write_text(out, value);
            out.push_str(&format!("</{name}>"));
        }
        return;
    };
    out.push('<');
    out.push_str(name);
    for (key, value) in fields {
        if key != "value" && !matches!(value, Value::Null | Value::Array(_) | Value::Object(_)) {
            out.push_str(&format!(" {key}=\""));
            write_text(out, value);
            out.push('"');
        }
    }
    let start = out.len();
    out.push('>');
    for (key, value) in fields {
        match value {
            Value::Array(items) => items.iter().for_each(|item| write_element(out, key, item)),
            Value::Object(_) => write_element(out, key, value),
            Value::Null => {}
            text if key == "value" => write_text(out, text),
            _ => {}
        }
    }
    if out.len() == start + 1 {
        out.truncate(start);
        out.push_str("/>");
    } else {
        out.push_str(&format!("</{name}>"));
    }
}

fn write_text(out: &mut String, value: &Value) {
    let text = match value {
        Value::String(text) => text.as_str(),
        other => return out.push_str(&other.to_string()),
    };
    for ch in text.chars() {
        match ch {
            '&' => out.push_str("&amp;"),
            '<' => out.push_str("&lt;"),
            '>' => out.push_str("&gt;"),
            '"' => out.push_str("&quot;"),
            '\n' => out.push_str("&#10;"),
            '\r' => out.push_str("&#13;"),
            '\t' => out.push_str("&#9;"),
            // XML has no way to write these, and one of them would make the whole answer unreadable.
            ch if ch < ' ' || matches!(ch, '\u{fffe}' | '\u{ffff}') => {}
            ch => out.push(ch),
        }
    }
}

/// `2026-12-24T21:07:11Z`
pub fn iso_time(unix: i64) -> String {
    // Days since 0000-03-01, so that leap days come last in their year.
    let days = unix.div_euclid(86_400) + 719_468;
    let secs = unix.rem_euclid(86_400);
    let era = days.div_euclid(146_097);
    let day_of_era = days.rem_euclid(146_097);
    let year_of_era = (day_of_era - day_of_era / 1460 + day_of_era / 36_524 - day_of_era / 146_096) / 365;
    let day_of_year = day_of_era - (365 * year_of_era + year_of_era / 4 - year_of_era / 100);
    let shifted_month = (5 * day_of_year + 2) / 153;
    let day = day_of_year - (153 * shifted_month + 2) / 5 + 1;
    let month = if shifted_month < 10 { shifted_month + 3 } else { shifted_month - 9 };
    let year = year_of_era + era * 400 + i64::from(month <= 2);
    format!("{year:04}-{month:02}-{day:02}T{:02}:{:02}:{:02}Z", secs / 3600, secs / 60 % 60, secs % 60)
}

#[cfg(test)]
mod tests {
    use super::*;

    fn xml(value: Value) -> String {
        let mut out = String::new();
        write_element(&mut out, "a", &value);
        out
    }

    #[test]
    fn xml_has_attributes_text_and_repeated_elements() {
        assert_eq!(xml(json!({})), "<a/>");
        assert_eq!(xml(json!({ "n": 1, "ok": true, "none": null })), r#"<a n="1" ok="true"/>"#);
        assert_eq!(xml(json!({ "b": [{ "id": "1" }, { "id": "2" }] })), r#"<a><b id="1"/><b id="2"/></a>"#);
        assert_eq!(xml(json!({ "b": [1, 2], "name": "x" })), r#"<a name="x"><b>1</b><b>2</b></a>"#);
        assert_eq!(xml(json!({ "songs": 2, "value": "Rock & Roll" })), r#"<a songs="2">Rock &amp; Roll</a>"#);
        assert_eq!(xml(json!({ "value": "" })), "<a/>");
    }

    #[test]
    fn xml_escapes_what_would_break_it() {
        assert_eq!(xml(json!({ "t": "<\"a\">\u{0}\u{1b}\n\u{ffff}漢" })), "<a t=\"&lt;&quot;a&quot;&gt;&#10;漢\"/>");
    }

    #[test]
    fn times_are_utc() {
        for (unix, expected) in [
            (0, "1970-01-01T00:00:00Z"),
            (951_782_399, "2000-02-28T23:59:59Z"),
            (951_782_400, "2000-02-29T00:00:00Z"),
            (1_735_689_599, "2024-12-31T23:59:59Z"),
            (4_107_542_400, "2100-03-01T00:00:00Z"),
            (-1, "1969-12-31T23:59:59Z"),
        ] {
            assert_eq!(iso_time(unix), expected);
        }
    }
}
