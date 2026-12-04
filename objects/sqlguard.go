package objects

import (
	"strings"

	opngw "github.com/benouarets-dev/opngw-sdk"
)

// checkStatement refuses what sql.exec does not run (opngw ADR-0121 §5): a second statement
// after the first, and names of the SDK's own tables (_cf_…, SQLITE_AUTH as workerd). Every SDK
// reads SQL the same way: strings, comments and quoted names are skipped as SQLite reads them.
func checkStatement(query string) error {
	ended := false
	for i := 0; i < len(query); {
		c := query[i]
		switch {
		case c == ' ' || c == '\t' || c == '\n' || c == '\r' || c == '\f':
			i++
			continue
		case c == '-' && i+1 < len(query) && query[i+1] == '-':
			for i < len(query) && query[i] != '\n' {
				i++
			}
			continue
		case c == '/' && i+1 < len(query) && query[i+1] == '*':
			end := strings.Index(query[i+2:], "*/")
			if end < 0 {
				i = len(query)
			} else {
				i += end + 4
			}
			continue
		}
		if ended {
			if c == ';' {
				i++
				continue
			}
			return &opngw.ObjectError{Name: "Error", Message: "sql.exec runs one statement per call"}
		}
		switch {
		case c == ';':
			ended = true
			i++
		case c == '\'':
			i = skipQuoted(query, i, '\'')
		case c == '"' || c == '`' || c == '[':
			closer := c
			if c == '[' {
				closer = ']'
			}
			end := skipQuoted(query, i, closer)
			name := strings.ReplaceAll(query[i+1:max(i+1, end-1)], string([]byte{closer, closer}), string(closer))
			if err := checkName(name); err != nil {
				return err
			}
			i = end
		case isIdentStart(c):
			start := i
			for i < len(query) && isIdentPart(query[i]) {
				i++
			}
			if err := checkName(query[start:i]); err != nil {
				return err
			}
		default:
			i++
		}
	}
	return nil
}

func skipQuoted(query string, i int, closer byte) int {
	i++
	for i < len(query) {
		if query[i] == closer {
			if closer != ']' && i+1 < len(query) && query[i+1] == closer {
				i += 2
				continue
			}
			return i + 1
		}
		i++
	}
	return i
}

func isIdentStart(c byte) bool {
	return c == '_' || c >= 'a' && c <= 'z' || c >= 'A' && c <= 'Z' || c >= 0x80
}

func isIdentPart(c byte) bool { return isIdentStart(c) || c >= '0' && c <= '9' || c == '$' }

func checkName(name string) error {
	if strings.HasPrefix(strings.ToLower(name), "_cf_") {
		return &opngw.ObjectError{Name: "Error", Message: "not authorized: access to " + name + " is prohibited: SQLITE_AUTH"}
	}
	return nil
}
