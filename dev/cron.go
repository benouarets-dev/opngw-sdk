package dev

import (
	"fmt"
	"strconv"
	"strings"
	"time"
)

// Cron is a parsed cron expression as opngw evaluates it (opngw ADR-0087): five fields (minute
// hour day-of-month month day-of-week) with *, numbers, lists, ranges and steps; day of week 0
// and 7 are Sunday; when both day fields are restricted, either matches; in UTC.
type Cron struct {
	expr                          string
	minute, hour, dom, month, dow uint64
	domRestricted, dowRestricted  bool
}

// ParseCron parses a cron expression.
func ParseCron(expr string) (*Cron, error) {
	fields := strings.Fields(expr)
	if len(fields) != 5 {
		return nil, fmt.Errorf("dev: cron %q: five fields (minute hour day-of-month month day-of-week)", expr)
	}
	c := &Cron{expr: expr}
	bounds := [5][2]int{{0, 59}, {0, 23}, {1, 31}, {1, 12}, {0, 7}}
	sets := [5]*uint64{&c.minute, &c.hour, &c.dom, &c.month, &c.dow}
	for i, f := range fields {
		set, err := cronField(f, bounds[i][0], bounds[i][1])
		if err != nil {
			return nil, fmt.Errorf("dev: cron %q: %w", expr, err)
		}
		*sets[i] = set
	}
	if c.dow&(1<<7) != 0 {
		c.dow |= 1
	}
	c.domRestricted = fields[2] != "*"
	c.dowRestricted = fields[4] != "*"
	return c, nil
}

func cronField(field string, lo, hi int) (uint64, error) {
	var set uint64
	for _, part := range strings.Split(field, ",") {
		rng, stepText, hasStep := strings.Cut(part, "/")
		step := 1
		if hasStep {
			n, err := strconv.Atoi(stepText)
			if err != nil || n < 1 {
				return 0, fmt.Errorf("bad step in %q", part)
			}
			step = n
		}
		from, to := lo, hi
		switch {
		case rng == "*":
		case strings.Contains(rng, "-"):
			a, b, _ := strings.Cut(rng, "-")
			x, err1 := strconv.Atoi(a)
			y, err2 := strconv.Atoi(b)
			if err1 != nil || err2 != nil || x > y {
				return 0, fmt.Errorf("bad range %q", rng)
			}
			from, to = x, y
		default:
			x, err := strconv.Atoi(rng)
			if err != nil {
				return 0, fmt.Errorf("bad value %q", rng)
			}
			from, to = x, x
			if hasStep {
				to = hi
			}
		}
		if from < lo || to > hi {
			return 0, fmt.Errorf("%q is outside %d-%d", part, lo, hi)
		}
		for v := from; v <= to; v += step {
			set |= 1 << v
		}
	}
	return set, nil
}

// String returns the expression as it was given.
func (c *Cron) String() string { return c.expr }

// Matches reports whether the minute of t (in UTC) is a fire of the expression.
func (c *Cron) Matches(t time.Time) bool {
	t = t.UTC()
	if c.minute&(1<<t.Minute()) == 0 || c.hour&(1<<t.Hour()) == 0 || c.month&(1<<int(t.Month())) == 0 {
		return false
	}
	return c.dayMatches(t)
}

func (c *Cron) dayMatches(t time.Time) bool {
	dom := c.dom&(1<<t.Day()) != 0
	dow := c.dow&(1<<int(t.Weekday())) != 0
	if c.domRestricted && c.dowRestricted {
		return dom || dow
	}
	return dom && dow
}

// Next returns the first fire after t (at the start of its minute), within five years.
func (c *Cron) Next(t time.Time) (time.Time, bool) {
	m := t.UTC().Truncate(time.Minute).Add(time.Minute)
	end := m.AddDate(5, 0, 0)
	for m.Before(end) {
		if c.month&(1<<int(m.Month())) == 0 {
			m = time.Date(m.Year(), m.Month()+1, 1, 0, 0, 0, 0, time.UTC)
			continue
		}
		if !c.dayMatches(m) {
			m = time.Date(m.Year(), m.Month(), m.Day()+1, 0, 0, 0, 0, time.UTC)
			continue
		}
		if c.Matches(m) {
			return m, true
		}
		if c.hour&(1<<m.Hour()) == 0 {
			m = m.Truncate(time.Hour).Add(time.Hour)
			continue
		}
		m = m.Add(time.Minute)
	}
	return time.Time{}, false
}
