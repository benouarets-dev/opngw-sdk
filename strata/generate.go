package strata

import (
	"crypto/rand"
	"encoding/binary"
	"fmt"
	"time"
)

// Generator names a portable default generator (defaultGenerator in the Strata schema).
// Strata's TypeScript runtime implements the same ones.
type Generator string

// The generators of Strata.
const (
	// GenerateUUID is a random version 4 UUID.
	GenerateUUID Generator = "uuid"
	// GenerateUUIDv7 is a time-ordered version 7 UUID (RFC 9562).
	GenerateUUIDv7 Generator = "uuidv7"
	// GenerateULID is a ULID: 26 characters of Crockford base32, time first.
	GenerateULID Generator = "ulid"
	// GenerateNanoID is 21 characters of nanoid's URL-safe alphabet.
	GenerateNanoID Generator = "nanoid"
	// GenerateNow is the current time.
	GenerateNow Generator = "now"
)

// Generate returns a value of the generator: a string, or a time.Time for GenerateNow.
func (g Generator) Generate() (any, error) {
	switch g {
	case GenerateUUID:
		return randomUUID(), nil
	case GenerateUUIDv7:
		return UUIDv7(time.Now()), nil
	case GenerateULID:
		return ULID(time.Now()), nil
	case GenerateNanoID:
		return NanoID(), nil
	case GenerateNow:
		return time.Now().UTC(), nil
	}
	return nil, invalidf("unknown generator %q", string(g))
}

// randomUUID is a version 4 UUID, as crypto.randomUUID() makes on Strata's TypeScript side.
func randomUUID() string {
	var b [16]byte
	_, _ = rand.Read(b[:])
	b[6] = b[6]&0x0f | 0x40
	b[8] = b[8]&0x3f | 0x80
	return formatUUID(b)
}

func formatUUID(b [16]byte) string {
	return fmt.Sprintf("%x-%x-%x-%x-%x", b[0:4], b[4:6], b[6:8], b[8:10], b[10:16])
}

// UUIDv7 returns a version 7 UUID for the time: 48 bits of Unix milliseconds, then random
// bits (RFC 9562).
func UUIDv7(t time.Time) string {
	var b [16]byte
	_, _ = rand.Read(b[:])
	var ms [8]byte
	binary.BigEndian.PutUint64(ms[:], uint64(t.UnixMilli()))
	copy(b[0:6], ms[2:8])
	b[6] = b[6]&0x0f | 0x70
	b[8] = b[8]&0x3f | 0x80
	return formatUUID(b)
}

const crockford = "0123456789ABCDEFGHJKMNPQRSTVWXYZ"

// ULID returns a ULID for the time: 10 characters of Unix milliseconds and 16 of randomness
// (80 bits), Crockford base32.
func ULID(t time.Time) string {
	out := make([]byte, 26)
	ms := uint64(t.UnixMilli())
	for i := 9; i >= 0; i-- {
		out[i] = crockford[ms%32]
		ms /= 32
	}
	var r [10]byte
	_, _ = rand.Read(r[:])
	var value, bits uint
	n := 10
	for _, by := range r {
		value = value<<8 | uint(by)
		bits += 8
		for bits >= 5 {
			bits -= 5
			out[n] = crockford[(value>>bits)&31]
			n++
		}
		value &= 1<<bits - 1
	}
	return string(out)
}

const nanoAlphabet = "useandom-26T198340PX75pxJACKVERYMINDBUSHWOLF_GQZbfghjklqvwyzrict"

// NanoID returns 21 characters of nanoid's URL-safe alphabet (126 random bits).
func NanoID() string {
	var r [21]byte
	_, _ = rand.Read(r[:])
	for i, by := range r {
		r[i] = nanoAlphabet[by&63]
	}
	return string(r[:])
}
