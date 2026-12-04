package testschema

// Prefs is the Go type of the JSON column customers.prefs (goType("Prefs") in the Strata
// schema of opngw-strata's test/fixtures/go/schema.ts).
type Prefs struct {
	Theme string   `json:"theme,omitempty"`
	Langs []string `json:"langs,omitempty"`
}
