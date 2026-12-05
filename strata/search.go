package strata

import (
	"fmt"
	"regexp"
	"strconv"
	"strings"
	"unicode"
)

// Full-text search, as in Strata's TypeScript runtime (src/search.ts in opngw-strata; keep the
// SQL of both in step). A search column (tsvector in the schema) is no field of rows:
//
//   - PostgreSQL: a tsvector column, generated from text columns with a text search
//     configuration, with a GIN index; queries use websearch_to_tsquery, ts_rank and ts_headline.
//   - SQLite: an FTS5 table "<table>_<column>_fts" with external content (the table, by its
//     integer primary key), kept in sync by triggers; queries use MATCH, bm25 and snippet.
//
// The query text is web search syntax on both: words, "quoted phrases", or, -word.

// SearchDef describes a search column for the runtime. Generated code fills it in.
type SearchDef struct {
	// Column is the SQL name of the tsvector column.
	Column string
	// Config is the text search configuration (PostgreSQL regconfig): simple, english, …
	Config string
	// Source holds the indexes of the text columns the search column is generated from, in
	// order; nil for a plain tsvector column the application writes (PostgreSQL only).
	Source []int
	// Weights holds one weight letter (A–D) per source column, "" without weights.
	Weights string
}

// Search is a search column of a table: Match, Rank and Headline.
type Search struct {
	def    *TableDef
	search SearchDef
}

var searchConfig = regexp.MustCompile(`^[A-Za-z_][A-Za-z0-9_.]*$`)

// NewSearch returns the search column d of a table. It panics on an invalid definition, as
// [Define] does.
func NewSearch(def *TableDef, d SearchDef) Search {
	if !searchConfig.MatchString(d.Config) {
		panic(fmt.Sprintf("strata: table %s: search column %s: invalid config %q", def.Name, d.Column, d.Config))
	}
	for _, i := range d.Source {
		if i < 0 || i >= len(def.Columns) {
			panic(fmt.Sprintf("strata: table %s: search column %s: no column %d", def.Name, d.Column, i))
		}
		switch def.Columns[i].Kind {
		case KindText, KindVarchar, KindEnum:
		default:
			panic(fmt.Sprintf("strata: table %s: search column %s: %s is no text column", def.Name, d.Column, def.Columns[i].Name))
		}
	}
	if d.Weights != "" {
		if len(d.Weights) != len(d.Source) || strings.Trim(d.Weights, "ABCD") != "" {
			panic(fmt.Sprintf("strata: table %s: search column %s: weights %q", def.Name, d.Column, d.Weights))
		}
	}
	return Search{def: def, search: d}
}

// Name returns the search column's SQL name.
func (s Search) Name() string { return s.search.Column }

// Table returns the search column's table.
func (s Search) Table() *TableDef { return s.def }

// Expr is a typed SQL expression over a table: Into selects it ([Select]), Asc and Desc order
// by it.
type Expr[T any] struct {
	def    *TableDef
	render func(b *builder) error
}

// Into selects the expression into dst (Select).
func (e Expr[T]) Into(dst *T) Field { return Field{def: e.def, dest: dst, expr: e.render} }

// Asc orders by the expression, ascending.
func (e Expr[T]) Asc() Order { return Order{def: e.def, expr: e.render} }

// Desc orders by the expression, descending.
func (e Expr[T]) Desc() Order { return Order{def: e.def, expr: e.render, desc: true} }

// Match holds for rows whose search column matches the query (web search syntax: words,
// "quoted phrases", or, -word). PostgreSQL: column @@ websearch_to_tsquery(config, query);
// SQLite: the rowid is among the FTS5 table's matches.
func (s Search) Match(query string) Cond {
	return Cond{render: func(b *builder) error {
		if err := s.check(b); err != nil {
			return err
		}
		if b.dialect == Postgres {
			s.writeColumn(b)
			b.sql.WriteString(" @@ ")
			s.writeQuery(b, query)
			return nil
		}
		fts, rowid, err := s.fts()
		if err != nil {
			return err
		}
		q := WebsearchToFTS5(query)
		if q == "" {
			b.sql.WriteString("1 = 0")
			return nil
		}
		if err := b.column(s.def, rowid); err != nil {
			return err
		}
		b.sql.WriteString(" IN (SELECT ")
		b.quote(fts)
		b.sql.WriteString(`."rowid" FROM `)
		b.quote(fts)
		b.sql.WriteString(" WHERE ")
		b.quote(fts)
		b.sql.WriteString(" MATCH ")
		b.param(q)
		b.sql.WriteByte(')')
		return nil
	}}
}

// Rank is how well a row matches the query; higher is better on both databases, so order with
// Rank(q).Desc(). PostgreSQL: ts_rank; SQLite: -bm25 with the source weights (A 1.0, B 0.4,
// C 0.2, D 0.1), 0 for rows that do not match. The scales differ: compare ranks of one query.
func (s Search) Rank(query string) Expr[float64] {
	return Expr[float64]{def: s.def, render: func(b *builder) error {
		if err := s.check(b); err != nil {
			return err
		}
		if b.dialect == Postgres {
			b.sql.WriteString("ts_rank(")
			s.writeColumn(b)
			b.sql.WriteString(", ")
			s.writeQuery(b, query)
			b.sql.WriteByte(')')
			return nil
		}
		fts, rowid, err := s.fts()
		if err != nil {
			return err
		}
		q := WebsearchToFTS5(query)
		if q == "" {
			b.sql.WriteString("0")
			return nil
		}
		b.sql.WriteString("coalesce(")
		s.lookup(b, fts, rowid, q, func() {
			b.sql.WriteString("-bm25(")
			b.quote(fts)
			if s.search.Weights != "" {
				for _, w := range s.search.Weights {
					b.sql.WriteString(", ")
					b.sql.WriteString(strconv.FormatFloat(searchWeights[w], 'g', -1, 64))
				}
			}
			b.sql.WriteByte(')')
		})
		b.sql.WriteString(", 0)")
		return nil
	}}
}

var searchWeights = map[rune]float64{'A': 1, 'B': 0.4, 'C': 0.2, 'D': 0.1}

// HeadlineOptions are the options of [Search.Headline]; zero values take the defaults.
type HeadlineOptions struct {
	// Start is inserted before every match (default "<b>").
	Start string
	// Stop is inserted after every match (default "</b>").
	Stop string
	// Ellipsis marks text left out at a cut start or end (default "…"; SQLite only, ts_headline
	// marks none).
	Ellipsis string
	// MaxWords is the length of the fragment in words (default 35, at most 64).
	MaxWords int
}

// Headline is a fragment of a source text column with the matches marked. PostgreSQL:
// ts_headline; SQLite: snippet of the FTS5 table (the whole text for rows that do not match).
// NULL text gives "". The text is not escaped: escape it before rendering it as HTML, except
// for the markers.
func (s Search) Headline(text Column, query string, opts ...HeadlineOptions) Expr[string] {
	var o HeadlineOptions
	if len(opts) > 0 {
		o = opts[0]
	}
	if o.Start == "" {
		o.Start = "<b>"
	}
	if o.Stop == "" {
		o.Stop = "</b>"
	}
	if o.Ellipsis == "" {
		o.Ellipsis = "…"
	}
	if o.MaxWords == 0 {
		o.MaxWords = 35
	}
	textDef, textIndex := text.column()
	return Expr[string]{def: s.def, render: func(b *builder) error {
		if err := s.check(b); err != nil {
			return err
		}
		if o.MaxWords < 2 || o.MaxWords > 64 {
			return invalidf("headline: MaxWords is a whole number from 2 to 64")
		}
		for _, v := range []string{o.Start, o.Stop, o.Ellipsis} {
			if strings.Contains(v, `"`) {
				return invalidf(`headline: markers must not contain "`)
			}
		}
		if textDef != s.def {
			return invalidf("headline: %s.%s is no column of %s", textDef.Name, textDef.Columns[textIndex].Name, s.def.Name)
		}
		source := -1
		for i, c := range s.search.Source {
			if c == textIndex {
				source = i
			}
		}
		if s.search.Source != nil && source < 0 {
			return invalidf("headline: %s.%s is no source of %s.%s", s.def.Name, s.def.Columns[textIndex].Name, s.def.Name, s.search.Column)
		}
		if b.dialect == Postgres {
			minWords := min(15, o.MaxWords/2)
			b.sql.WriteString("ts_headline(")
			s.writeConfig(b)
			b.sql.WriteString(", ")
			if err := b.column(s.def, textIndex); err != nil {
				return err
			}
			b.sql.WriteString(", ")
			s.writeQuery(b, query)
			b.sql.WriteString(", ")
			b.param(fmt.Sprintf(`StartSel="%s", StopSel="%s", MaxWords=%d, MinWords=%d`, o.Start, o.Stop, o.MaxWords, max(1, minWords)))
			b.sql.WriteByte(')')
			return nil
		}
		fts, rowid, err := s.fts()
		if err != nil {
			return err
		}
		q := WebsearchToFTS5(query)
		if q == "" {
			return b.column(s.def, textIndex)
		}
		b.sql.WriteString("coalesce(")
		s.lookup(b, fts, rowid, q, func() {
			b.sql.WriteString("snippet(")
			b.quote(fts)
			fmt.Fprintf(&b.sql, ", %d, ", source)
			b.param(o.Start)
			b.sql.WriteString(", ")
			b.param(o.Stop)
			b.sql.WriteString(", ")
			b.param(o.Ellipsis)
			fmt.Fprintf(&b.sql, ", %d)", o.MaxWords)
		})
		b.sql.WriteString(", ")
		if err := b.column(s.def, textIndex); err != nil {
			return err
		}
		b.sql.WriteByte(')')
		return nil
	}}
}

func (s Search) check(b *builder) error {
	if s.def == nil {
		return invalidf("an empty search column")
	}
	if !b.has(s.def) {
		return invalidf("search column %s.%s in a query on %s", s.def.Name, s.search.Column, b.table.Name)
	}
	return nil
}

// fts returns the FTS5 table and the index of the rowid column on SQLite.
func (s Search) fts() (string, int, error) {
	if s.search.Source == nil {
		return "", 0, fmt.Errorf("%w: %s.%s is a plain tsvector column (PostgreSQL only)", ErrUnsupported, s.def.Name, s.search.Column)
	}
	if len(s.def.pk) != 1 || (s.def.Columns[s.def.pk[0]].Kind != KindInteger && s.def.Columns[s.def.pk[0]].Kind != KindBigint) {
		return "", 0, fmt.Errorf("%w: full-text search on SQLite needs a single integer primary key (%s)", ErrUnsupported, s.def.Name)
	}
	return s.def.Name + "_" + s.search.Column + "_fts", s.def.pk[0], nil
}

// lookup writes a correlated FTS5 subquery: expression for the outer row, when it matches.
func (s Search) lookup(b *builder, fts string, rowid int, query string, expression func()) {
	b.sql.WriteString("(SELECT ")
	expression()
	b.sql.WriteString(" FROM ")
	b.quote(fts)
	b.sql.WriteString(" WHERE ")
	b.quote(fts)
	b.sql.WriteString(" MATCH ")
	b.param(query)
	b.sql.WriteString(" AND ")
	b.quote(fts)
	b.sql.WriteString(`."rowid" = `)
	b.quote(s.def.Name)
	b.sql.WriteByte('.')
	b.quote(s.def.Columns[rowid].Name)
	b.sql.WriteByte(')')
}

func (s Search) writeColumn(b *builder) {
	if b.qualify {
		b.quote(s.def.Name)
		b.sql.WriteByte('.')
	}
	b.quote(s.search.Column)
}

func (s Search) writeConfig(b *builder) {
	b.sql.WriteString("'" + s.search.Config + "'::regconfig")
}

func (s Search) writeQuery(b *builder, query string) {
	b.sql.WriteString("websearch_to_tsquery(")
	s.writeConfig(b)
	b.sql.WriteString(", ")
	b.param(query)
	b.sql.WriteByte(')')
}

// WebsearchToFTS5 translates web search syntax (PostgreSQL's websearch_to_tsquery: words,
// "quoted phrases", or, -word) into an FTS5 query of quoted terms, so user input never is FTS5
// syntax. Words are ANDed, or binds weaker than AND, - excludes. Negations need a positive term
// in their group (FTS5's NOT is binary); terms without letters or digits are dropped. It
// returns "" when no term is left (the query matches nothing).
func WebsearchToFTS5(query string) string {
	type term struct {
		text string
		neg  bool
	}
	var groups [][]term
	groups = append(groups, nil)
	r := []rune(query)
	i := 0
	for i < len(r) {
		if unicode.IsSpace(r[i]) {
			i++
			continue
		}
		neg := false
		if r[i] == '-' {
			neg = true
			i++
		}
		var text string
		phrase := false
		if i < len(r) && r[i] == '"' {
			end := i + 1
			for end < len(r) && r[end] != '"' {
				end++
			}
			text = string(r[i+1 : end])
			i = min(end+1, len(r))
			phrase = true
		} else {
			start := i
			for i < len(r) && !unicode.IsSpace(r[i]) && r[i] != '"' {
				i++
			}
			text = string(r[start:i])
		}
		switch {
		case !neg && !phrase && strings.EqualFold(text, "or"):
			groups = append(groups, nil)
		case strings.IndexFunc(text, func(c rune) bool { return unicode.IsLetter(c) || unicode.IsNumber(c) }) >= 0:
			groups[len(groups)-1] = append(groups[len(groups)-1], term{text, neg})
		}
	}
	quote := func(t term) string { return `"` + strings.ReplaceAll(t.text, `"`, `""`) + `"` }
	var parts []string
	for _, g := range groups {
		var positive, negative []string
		for _, t := range g {
			if t.neg {
				negative = append(negative, quote(t))
			} else {
				positive = append(positive, quote(t))
			}
		}
		if len(positive) == 0 {
			continue
		}
		out := positive[0]
		if len(positive) > 1 {
			out = "(" + strings.Join(positive, " AND ") + ")"
		}
		for _, n := range negative {
			out += " NOT " + n
		}
		parts = append(parts, out)
	}
	switch len(parts) {
	case 0:
		return ""
	case 1:
		return parts[0]
	}
	for i, p := range parts {
		parts[i] = "(" + p + ")"
	}
	return strings.Join(parts, " OR ")
}

// exprScanner scans an expression's value (a rank or a headline) into its destination.
type exprScanner struct{ dest any }

func (s *exprScanner) Scan(src any) error {
	switch d := s.dest.(type) {
	case *float64:
		switch v := src.(type) {
		case nil:
			*d = 0
		case float64:
			*d = v
		case float32:
			*d = float64(v)
		case int64:
			*d = float64(v)
		case []byte:
			return parseFloat(string(v), d)
		case string:
			return parseFloat(v, d)
		default:
			return fmt.Errorf("strata: cannot scan %T into a float64", src)
		}
	case *string:
		switch v := src.(type) {
		case nil:
			*d = ""
		case string:
			*d = v
		case []byte:
			*d = string(v)
		default:
			return fmt.Errorf("strata: cannot scan %T into a string", src)
		}
	default:
		return fmt.Errorf("strata: cannot scan an expression into %T", s.dest)
	}
	return nil
}

func parseFloat(text string, d *float64) error {
	f, err := strconv.ParseFloat(text, 64)
	if err != nil {
		return fmt.Errorf("strata: %w", err)
	}
	*d = f
	return nil
}
