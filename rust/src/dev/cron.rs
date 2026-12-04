//! Cron expressions as opngw evaluates them (opngw ADR-0087).

use std::fmt;
use std::time::SystemTime;

use crate::error::{Error, Result};
use crate::util;

/// A parsed cron expression as opngw evaluates it (opngw ADR-0087): five fields (minute hour
/// day-of-month month day-of-week) with `*`, numbers, lists, ranges and steps; day of week 0
/// and 7 are Sunday; when both day fields are restricted, either matches; in UTC.
#[derive(Clone, PartialEq, Eq)]
pub struct Cron {
    expr: String,
    minute: u64,
    hour: u64,
    dom: u64,
    month: u64,
    dow: u64,
    dom_restricted: bool,
    dow_restricted: bool,
}

impl fmt::Debug for Cron {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        write!(f, "Cron({:?})", self.expr)
    }
}

impl fmt::Display for Cron {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.write_str(&self.expr)
    }
}

/// A minute in UTC, broken down.
#[derive(Clone, Copy)]
struct Tm {
    year: i64,
    month: u32,
    day: u32,
    hour: u32,
    minute: u32,
}

impl Tm {
    fn of(secs: i64) -> Self {
        let days = secs.div_euclid(86_400);
        let rest = secs.rem_euclid(86_400);
        let (year, month, day) = util::civil_from_days(days);
        Self {
            year,
            month,
            day,
            hour: (rest / 3600) as u32,
            minute: (rest / 60 % 60) as u32,
        }
    }

    fn secs(self) -> i64 {
        util::days_from_civil(self.year, self.month, self.day) * 86_400
            + i64::from(self.hour) * 3600
            + i64::from(self.minute) * 60
    }

    /// 0 is Sunday.
    fn weekday(self) -> u32 {
        (util::days_from_civil(self.year, self.month, self.day) + 4).rem_euclid(7) as u32
    }

    fn date(year: i64, month: u32, day: u32) -> Self {
        Self {
            year,
            month,
            day,
            hour: 0,
            minute: 0,
        }
    }
}

fn field(text: &str, lo: u32, hi: u32) -> std::result::Result<u64, String> {
    let mut set = 0u64;
    for part in text.split(',') {
        let (range, step) = match part.split_once('/') {
            Some((r, s)) => match s.parse::<u32>() {
                Ok(n) if n >= 1 => (r, Some(n)),
                _ => return Err(format!("bad step in {part:?}")),
            },
            None => (part, None),
        };
        let num = |s: &str| {
            if !s.is_empty() && s.bytes().all(|b| b.is_ascii_digit()) {
                s.parse::<u32>().ok()
            } else {
                None
            }
        };
        let (from, to) = if range == "*" {
            (lo, hi)
        } else if let Some((a, b)) = range.split_once('-') {
            match (num(a), num(b)) {
                (Some(x), Some(y)) if x <= y => (x, y),
                _ => return Err(format!("bad range {range:?}")),
            }
        } else {
            let x = num(range).ok_or_else(|| format!("bad value {range:?}"))?;
            (x, if step.is_some() { hi } else { x })
        };
        if from < lo || to > hi {
            return Err(format!("{part:?} is outside {lo}-{hi}"));
        }
        let mut v = from;
        while v <= to {
            set |= 1 << v;
            v += step.unwrap_or(1);
        }
    }
    Ok(set)
}

impl Cron {
    /// Parses a cron expression; [`ErrorKind::Invalid`](crate::ErrorKind::Invalid) when it is
    /// not one.
    pub fn parse(expr: &str) -> Result<Self> {
        let bad = |m: String| Error::invalid(None, format!("dev: cron {expr:?}: {m}"));
        let fields: Vec<&str> = expr.split_whitespace().collect();
        if fields.len() != 5 {
            return Err(bad(
                "five fields (minute hour day-of-month month day-of-week)".into(),
            ));
        }
        let bounds = [(0, 59), (0, 23), (1, 31), (1, 12), (0, 7)];
        let mut sets = [0u64; 5];
        for (i, f) in fields.iter().enumerate() {
            sets[i] = field(f, bounds[i].0, bounds[i].1).map_err(bad)?;
        }
        let mut dow = sets[4];
        if dow & (1 << 7) != 0 {
            dow |= 1;
        }
        Ok(Self {
            expr: expr.to_string(),
            minute: sets[0],
            hour: sets[1],
            dom: sets[2],
            month: sets[3],
            dow,
            dom_restricted: fields[2] != "*",
            dow_restricted: fields[4] != "*",
        })
    }

    /// The expression as it was given.
    pub fn expr(&self) -> &str {
        &self.expr
    }

    /// Whether the minute of `t` (in UTC) is a fire of the expression.
    pub fn matches(&self, t: SystemTime) -> bool {
        self.matches_tm(Tm::of(util::unix_secs(t)))
    }

    fn matches_tm(&self, t: Tm) -> bool {
        self.minute & (1 << t.minute) != 0
            && self.hour & (1 << t.hour) != 0
            && self.month & (1 << t.month) != 0
            && self.day_matches(t)
    }

    fn day_matches(&self, t: Tm) -> bool {
        let dom = self.dom & (1 << t.day) != 0;
        let dow = self.dow & (1 << t.weekday()) != 0;
        if self.dom_restricted && self.dow_restricted {
            dom || dow
        } else {
            dom && dow
        }
    }

    /// The first fire after `t` (at the start of its minute), within five years.
    pub fn next(&self, t: SystemTime) -> Option<SystemTime> {
        let start = util::unix_secs(t).div_euclid(60) * 60 + 60;
        let s = Tm::of(start);
        let end = Tm {
            year: s.year + 5,
            ..s
        }
        .secs();
        let mut m = start;
        while m < end {
            let tm = Tm::of(m);
            if self.month & (1 << tm.month) == 0 {
                m = if tm.month == 12 {
                    Tm::date(tm.year + 1, 1, 1)
                } else {
                    Tm::date(tm.year, tm.month + 1, 1)
                }
                .secs();
                continue;
            }
            if !self.day_matches(tm) {
                m = Tm::date(tm.year, tm.month, tm.day).secs() + 86_400;
                continue;
            }
            if self.matches_tm(tm) {
                return Some(util::from_unix_secs(m));
            }
            if self.hour & (1 << tm.hour) == 0 {
                m = m.div_euclid(3600) * 3600 + 3600;
                continue;
            }
            m += 60;
        }
        None
    }
}
