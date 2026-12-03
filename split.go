package opngw

import (
	"regexp"
	"strings"
	"unicode"
	"unicode/utf8"
)

var dollarTag = regexp.MustCompile(`^\$([A-Za-z_][A-Za-z0-9_]*)?\$`)

// splitStatements splits SQL text into statements at top-level semicolons, respecting quotes
// ('…', "…", `…`, […]), comments and PostgreSQL dollar quotes. Empty statements and pure
// comments are dropped. CREATE TRIGGER … BEGIN …; END bodies are not recognized.
func splitStatements(text string) []string {
	var out []string
	start, i := 0, 0
	meaningful := false
	push := func(end int) {
		stmt := strings.TrimSpace(text[start:end])
		if meaningful && stmt != "" {
			out = append(out, stmt)
		}
		meaningful = false
	}
	for i < len(text) {
		c := text[i]
		var next byte
		if i+1 < len(text) {
			next = text[i+1]
		}
		switch {
		case c == '-' && next == '-':
			if nl := strings.IndexByte(text[i:], '\n'); nl >= 0 {
				i += nl + 1
			} else {
				i = len(text)
			}
			continue
		case c == '/' && next == '*':
			if end := strings.Index(text[i+2:], "*/"); end >= 0 {
				i += 2 + end + 2
			} else {
				i = len(text)
			}
			continue
		case c == '\'' || c == '"' || c == '`' || c == '[':
			closing := c
			if c == '[' {
				closing = ']'
			}
			j := i + 1
			for j < len(text) {
				if text[j] == closing {
					if closing != ']' && j+1 < len(text) && text[j+1] == closing {
						j += 2
						continue
					}
					break
				}
				j++
			}
			meaningful = true
			i = j + 1
			continue
		case c == '$':
			if tag := dollarTag.FindString(text[i:]); tag != "" {
				meaningful = true
				if end := strings.Index(text[i+len(tag):], tag); end >= 0 {
					i += len(tag) + end + len(tag)
				} else {
					i = len(text)
				}
				continue
			}
		case c == ';':
			push(i)
			start = i + 1
			i++
			continue
		}
		r, size := utf8.DecodeRuneInString(text[i:])
		if !unicode.IsSpace(r) {
			meaningful = true
		}
		i += size
	}
	push(len(text))
	return out
}
