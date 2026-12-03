// Integration tests of the Go SDK against real services. An own module, so pgx stays out of
// the SDK's go.mod and this directory out of its zip.
module github.com/benouarets-dev/opngw-sdk/integration

go 1.25.0

require (
	github.com/benouarets-dev/opngw-sdk v0.0.0
	github.com/jackc/pgx/v5 v5.13.0
)

require (
	github.com/jackc/pgpassfile v1.0.0 // indirect
	github.com/jackc/pgservicefile v0.0.0-20240606120523-5a60cdf6a761 // indirect
	github.com/jackc/puddle/v2 v2.2.3 // indirect
	golang.org/x/sync v0.22.0 // indirect
	golang.org/x/text v0.41.0 // indirect
)

replace github.com/benouarets-dev/opngw-sdk => ../
