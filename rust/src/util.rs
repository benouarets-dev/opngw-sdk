//! Small helpers kept in the crate instead of pulling in dependencies: percent-encoding, base64,
//! HTTP and ISO 8601 dates, and splitting SQL text into statements.

use std::time::{Duration, SystemTime, UNIX_EPOCH};

/// Percent-encodes every byte but RFC 3986's unreserved characters (`A-Z a-z 0-9 - . _ ~`);
/// bytes in `keep` stay as they are too (e.g. `/` for bucket keys).
pub(crate) fn percent_encode(text: &str, keep: &[u8]) -> String {
    let mut out = String::with_capacity(text.len());
    for &b in text.as_bytes() {
        if b.is_ascii_alphanumeric() || matches!(b, b'-' | b'.' | b'_' | b'~') || keep.contains(&b)
        {
            out.push(b as char);
        } else {
            out.push('%');
            out.push(HEX[(b >> 4) as usize] as char);
            out.push(HEX[(b & 15) as usize] as char);
        }
    }
    out
}

const HEX: &[u8; 16] = b"0123456789ABCDEF";

/// Decodes `%XX` escapes; `None` when the result is not UTF-8 or an escape is broken.
pub(crate) fn percent_decode(text: &str) -> Option<String> {
    let bytes = text.as_bytes();
    let mut out = Vec::with_capacity(bytes.len());
    let mut i = 0;
    while i < bytes.len() {
        if bytes[i] == b'%' {
            let hi = (*bytes.get(i + 1)? as char).to_digit(16)?;
            let lo = (*bytes.get(i + 2)? as char).to_digit(16)?;
            out.push((hi * 16 + lo) as u8);
            i += 3;
        } else {
            out.push(bytes[i]);
            i += 1;
        }
    }
    String::from_utf8(out).ok()
}

/// A query string from pairs (values percent-encoded, empty values left out).
pub(crate) fn query(pairs: &[(&str, Option<String>)]) -> String {
    let parts: Vec<String> = pairs
        .iter()
        .filter_map(|(k, v)| match v {
            Some(v) if !v.is_empty() => Some(format!("{k}={}", percent_encode(v, &[]))),
            _ => None,
        })
        .collect();
    if parts.is_empty() {
        String::new()
    } else {
        format!("?{}", parts.join("&"))
    }
}

const B64: &[u8; 64] = b"ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/";

/// Standard base64 with padding.
pub(crate) fn base64_encode(data: &[u8]) -> String {
    let mut out = String::with_capacity(data.len().div_ceil(3) * 4);
    for chunk in data.chunks(3) {
        let b = [
            chunk[0],
            *chunk.get(1).unwrap_or(&0),
            *chunk.get(2).unwrap_or(&0),
        ];
        let n = (u32::from(b[0]) << 16) | (u32::from(b[1]) << 8) | u32::from(b[2]);
        out.push(B64[(n >> 18) as usize & 63] as char);
        out.push(B64[(n >> 12) as usize & 63] as char);
        out.push(if chunk.len() > 1 {
            B64[(n >> 6) as usize & 63] as char
        } else {
            '='
        });
        out.push(if chunk.len() > 2 {
            B64[n as usize & 63] as char
        } else {
            '='
        });
    }
    out
}

/// Standard base64, padding optional; `None` for anything else.
pub(crate) fn base64_decode(text: &str) -> Option<Vec<u8>> {
    let text = text.trim_end_matches('=');
    let mut out = Vec::with_capacity(text.len() * 3 / 4);
    let mut acc = 0u32;
    let mut bits = 0;
    for c in text.bytes() {
        let v = match c {
            b'A'..=b'Z' => c - b'A',
            b'a'..=b'z' => c - b'a' + 26,
            b'0'..=b'9' => c - b'0' + 52,
            b'+' => 62,
            b'/' => 63,
            _ => return None,
        };
        acc = (acc << 6) | u32::from(v);
        bits += 6;
        if bits >= 8 {
            bits -= 8;
            out.push((acc >> bits) as u8);
        }
    }
    // Leftover bits must be zero padding of at most 4 bits.
    if bits >= 6 || acc & ((1 << bits) - 1) != 0 {
        return None;
    }
    Some(out)
}

// --- dates ------------------------------------------------------------------------------------

/// Days since 1970-01-01 to (year, month, day) in the proleptic Gregorian calendar.
fn civil_from_days(days: i64) -> (i64, u32, u32) {
    let z = days + 719_468;
    let era = z.div_euclid(146_097);
    let doe = z.rem_euclid(146_097);
    let yoe = (doe - doe / 1460 + doe / 36_524 - doe / 146_096) / 365;
    let doy = doe - (365 * yoe + yoe / 4 - yoe / 100);
    let mp = (5 * doy + 2) / 153;
    let d = (doy - (153 * mp + 2) / 5 + 1) as u32;
    let m = if mp < 10 { mp + 3 } else { mp - 9 } as u32;
    let y = yoe + era * 400 + i64::from(m <= 2);
    (y, m, d)
}

/// (year, month, day) to days since 1970-01-01.
fn days_from_civil(y: i64, m: u32, d: u32) -> i64 {
    let y = if m <= 2 { y - 1 } else { y };
    let era = y.div_euclid(400);
    let yoe = y.rem_euclid(400);
    let m = i64::from(m);
    let doy = (153 * (if m > 2 { m - 3 } else { m + 9 }) + 2) / 5 + i64::from(d) - 1;
    let doe = yoe * 365 + yoe / 4 - yoe / 100 + doy;
    era * 146_097 + doe - 719_468
}

/// Milliseconds since the epoch (negative before it).
pub(crate) fn unix_millis(t: SystemTime) -> i64 {
    match t.duration_since(UNIX_EPOCH) {
        Ok(d) => d.as_millis() as i64,
        Err(e) => -(e.duration().as_millis() as i64),
    }
}

pub(crate) fn from_unix_millis(ms: i64) -> SystemTime {
    if ms >= 0 {
        UNIX_EPOCH + Duration::from_millis(ms as u64)
    } else {
        UNIX_EPOCH - Duration::from_millis(ms.unsigned_abs())
    }
}

pub(crate) fn from_unix_secs(s: i64) -> SystemTime {
    from_unix_millis(s.saturating_mul(1000))
}

pub(crate) fn unix_secs(t: SystemTime) -> i64 {
    unix_millis(t).div_euclid(1000)
}

const DAYS: [&str; 7] = ["Thu", "Fri", "Sat", "Sun", "Mon", "Tue", "Wed"];
const MONTHS: [&str; 12] = [
    "Jan", "Feb", "Mar", "Apr", "May", "Jun", "Jul", "Aug", "Sep", "Oct", "Nov", "Dec",
];

/// An IMF-fixdate (`Sun, 06 Nov 1994 08:49:37 GMT`), to the second.
pub(crate) fn http_date(t: SystemTime) -> String {
    let secs = unix_secs(t);
    let days = secs.div_euclid(86_400);
    let rest = secs.rem_euclid(86_400);
    let (y, m, d) = civil_from_days(days);
    format!(
        "{}, {:02} {} {:04} {:02}:{:02}:{:02} GMT",
        DAYS[days.rem_euclid(7) as usize],
        d,
        MONTHS[m as usize - 1],
        y,
        rest / 3600,
        rest / 60 % 60,
        rest % 60
    )
}

/// Reads an IMF-fixdate; `None` for other forms.
pub(crate) fn parse_http_date(text: &str) -> Option<SystemTime> {
    // "Sun, 06 Nov 1994 08:49:37 GMT"
    let rest = text.trim().split_once(", ")?.1;
    let parts: Vec<&str> = rest.split(' ').collect();
    if parts.len() != 5 || parts[4] != "GMT" {
        return None;
    }
    let d: u32 = parts[0].parse().ok()?;
    let m = MONTHS.iter().position(|x| *x == parts[1])? as u32 + 1;
    let y: i64 = parts[2].parse().ok()?;
    let secs = clock(parts[3])?;
    Some(from_unix_secs(days_from_civil(y, m, d) * 86_400 + secs))
}

fn clock(text: &str) -> Option<i64> {
    let mut it = text.split(':');
    let h: i64 = it.next()?.parse().ok()?;
    let mi: i64 = it.next()?.parse().ok()?;
    let s: i64 = it.next()?.parse().ok()?;
    if it.next().is_some() || h > 23 || mi > 59 || s > 60 {
        return None;
    }
    Some(h * 3600 + mi * 60 + s)
}

/// ISO 8601 in UTC with milliseconds (`2026-12-04T10:00:00.000Z`), like JavaScript's
/// `toISOString`.
pub(crate) fn iso_millis(t: SystemTime) -> String {
    let ms = unix_millis(t);
    let secs = ms.div_euclid(1000);
    let days = secs.div_euclid(86_400);
    let rest = secs.rem_euclid(86_400);
    let (y, m, d) = civil_from_days(days);
    format!(
        "{y:04}-{m:02}-{d:02}T{:02}:{:02}:{:02}.{:03}Z",
        rest / 3600,
        rest / 60 % 60,
        rest % 60,
        ms.rem_euclid(1000)
    )
}

/// Reads ISO 8601 / RFC 3339 date-times: `YYYY-MM-DDTHH:MM:SS[.fff…](Z|±HH:MM)`; also a space
/// instead of `T`. `None` for anything else.
pub(crate) fn parse_iso(text: &str) -> Option<SystemTime> {
    let t = text.trim();
    if t.len() < 19 || !t.is_char_boundary(10) || !t.is_char_boundary(19) {
        return None;
    }
    let (date, rest) = t.split_at(10);
    let sep = rest.as_bytes()[0];
    if sep != b'T' && sep != b't' && sep != b' ' {
        return None;
    }
    let mut dp = date.split('-');
    let y: i64 = dp.next()?.parse().ok()?;
    let m: u32 = dp.next()?.parse().ok()?;
    let d: u32 = dp.next()?.parse().ok()?;
    if !(1..=12).contains(&m) || !(1..=31).contains(&d) {
        return None;
    }
    let secs = clock(&rest[1..9])?;
    let mut tail = &rest[9..];
    let mut nanos: u64 = 0;
    if let Some(frac) = tail.strip_prefix('.') {
        let n = frac.bytes().take_while(u8::is_ascii_digit).count();
        if n == 0 {
            return None;
        }
        let digits = &frac[..n.min(9)];
        nanos = digits.parse::<u64>().ok()? * 10u64.pow(9 - digits.len() as u32);
        tail = &frac[n..];
    }
    let offset = match tail {
        "Z" | "z" => 0,
        _ => {
            let sign = match tail.as_bytes().first()? {
                b'+' => 1,
                b'-' => -1,
                _ => return None,
            };
            let (h, mi) = tail[1..].split_once(':')?;
            sign * (h.parse::<i64>().ok()? * 3600 + mi.parse::<i64>().ok()? * 60)
        }
    };
    let total = days_from_civil(y, m, d) * 86_400 + secs - offset;
    Some(from_unix_secs(total) + Duration::from_nanos(nanos))
}

// --- SQL ----------------------------------------------------------------------------------------

/// Splits SQL text at top-level semicolons, respecting quotes (`'…'`, `"…"`, `` `…` ``, `[…]`),
/// comments and PostgreSQL dollar quotes. Empty statements and pure comments are dropped.
/// `CREATE TRIGGER … BEGIN …; END` bodies are not recognized (like the other SDKs).
pub(crate) fn split_statements(text: &str) -> Vec<String> {
    let b = text.as_bytes();
    let n = b.len();
    let mut out = Vec::new();
    let (mut start, mut i) = (0, 0);
    let mut meaningful = false;
    let push = |out: &mut Vec<String>, start: usize, end: usize, meaningful: bool| {
        let stmt = text[start..end].trim();
        if meaningful && !stmt.is_empty() {
            out.push(stmt.to_string());
        }
    };
    while i < n {
        let c = b[i];
        let next = b.get(i + 1).copied().unwrap_or(0);
        if c == b'-' && next == b'-' {
            i = text[i..].find('\n').map_or(n, |nl| i + nl + 1);
            continue;
        }
        if c == b'/' && next == b'*' {
            i = text[i + 2..].find("*/").map_or(n, |end| i + 2 + end + 2);
            continue;
        }
        if matches!(c, b'\'' | b'"' | b'`' | b'[') {
            let closing = if c == b'[' { b']' } else { c };
            let mut j = i + 1;
            while j < n {
                if b[j] == closing {
                    if closing != b']' && j + 1 < n && b[j + 1] == closing {
                        j += 2;
                        continue;
                    }
                    break;
                }
                j += 1;
            }
            meaningful = true;
            i = j + 1;
            continue;
        }
        if c == b'$' {
            if let Some(len) = dollar_tag(&b[i..]) {
                let tag = &text[i..i + len];
                meaningful = true;
                i = text[i + len..]
                    .find(tag)
                    .map_or(n, |end| i + len + end + len);
                continue;
            }
        }
        if c == b';' {
            push(&mut out, start, i, meaningful);
            meaningful = false;
            start = i + 1;
            i += 1;
            continue;
        }
        if !c.is_ascii_whitespace() {
            meaningful = true;
        }
        i += 1;
    }
    push(&mut out, start, n.max(start), meaningful);
    out
}

/// The length of a dollar-quote tag (`$$`, `$body$`) at the start of `b`.
fn dollar_tag(b: &[u8]) -> Option<usize> {
    if b.first() != Some(&b'$') {
        return None;
    }
    let mut j = 1;
    if let Some(&c) = b.get(1) {
        if c.is_ascii_alphabetic() || c == b'_' {
            j = 2;
            while j < b.len() && (b[j].is_ascii_alphanumeric() || b[j] == b'_') {
                j += 1;
            }
        }
    }
    (b.get(j) == Some(&b'$')).then_some(j + 1)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn percent() {
        assert_eq!(percent_encode("a b/ü~.-_", b"/"), "a%20b/%C3%BC~.-_");
        assert_eq!(percent_encode("a/b", &[]), "a%2Fb");
        assert_eq!(
            percent_decode("%7B%22a%22%3A1%7D").as_deref(),
            Some("{\"a\":1}")
        );
        assert_eq!(percent_decode("%C3%BC").as_deref(), Some("ü"));
        assert_eq!(percent_decode("%zz"), None);
        assert_eq!(query(&[("a", Some("x y".into())), ("b", None)]), "?a=x%20y");
        assert_eq!(query(&[("a", Some(String::new()))]), "");
    }

    #[test]
    fn base64() {
        for (raw, enc) in [
            (&b""[..], ""),
            (b"f", "Zg=="),
            (b"fo", "Zm8="),
            (b"foo", "Zm9v"),
            (b"\x00\xff\x10", "AP8Q"),
        ] {
            assert_eq!(base64_encode(raw), enc);
            assert_eq!(base64_decode(enc).as_deref(), Some(raw));
        }
        assert_eq!(base64_decode("Zm8").as_deref(), Some(&b"fo"[..]));
        assert_eq!(base64_decode("Z!=="), None);
        assert_eq!(base64_decode("Zh=="), None); // non-zero padding bits
    }

    #[test]
    fn dates() {
        let t = from_unix_secs(784_111_777);
        assert_eq!(http_date(t), "Sun, 06 Nov 1994 08:49:37 GMT");
        assert_eq!(parse_http_date("Sun, 06 Nov 1994 08:49:37 GMT"), Some(t));
        assert_eq!(parse_http_date("Sunday, 06-Nov-94 08:49:37 GMT"), None);
        let ms = from_unix_millis(1_764_842_400_123);
        assert_eq!(iso_millis(ms), "2025-12-04T10:00:00.123Z");
        assert_eq!(parse_iso("2025-12-04T10:00:00.123Z"), Some(ms));
        assert_eq!(parse_iso("2025-12-04T11:00:00.123+01:00"), Some(ms));
        assert_eq!(
            parse_iso("2025-12-04 10:00:00Z"),
            Some(from_unix_secs(1_764_842_400))
        );
        assert_eq!(parse_iso("2025-12-04"), None);
        assert_eq!(iso_millis(from_unix_millis(-1)), "1969-12-31T23:59:59.999Z");
        assert_eq!(
            iso_millis(from_unix_secs(951_782_400)),
            "2000-02-29T00:00:00.000Z"
        );
        assert_eq!(
            parse_iso("2000-02-29T00:00:00Z"),
            Some(from_unix_secs(951_782_400))
        );
    }

    #[test]
    fn split() {
        assert_eq!(
            split_statements(
                "create table a (x text default ';'); -- c;\n insert into a values ($$;$$);;"
            ),
            vec![
                "create table a (x text default ';')",
                "-- c;\n insert into a values ($$;$$)"
            ]
        );
        assert_eq!(
            split_statements("/* only */ ; -- comment"),
            Vec::<String>::new()
        );
        assert_eq!(
            split_statements("select \"a;b\", [c;d], `e;f`, 'it''s;'"),
            vec!["select \"a;b\", [c;d], `e;f`, 'it''s;'"]
        );
        assert_eq!(
            split_statements("select $tag$ ; $tag$; select 1"),
            vec!["select $tag$ ; $tag$", "select 1"]
        );
        assert_eq!(
            split_statements("select $1; select 2"),
            vec!["select $1", "select 2"]
        );
    }
}
