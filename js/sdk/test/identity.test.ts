import { readFileSync } from "node:fs"
import { describe, expect, it } from "vitest"

import {
  IdentityError,
  identityOf,
  remoteIdentityKeys,
  verifyIdentity,
  type Jwk,
} from "../src/identity.js"

// Shared with the Go, Python and Rust SDKs: minted like opngw's gateway, checked against
// opngw-identity's reference verifier.
const vectors = JSON.parse(
  readFileSync(new URL("../../../testdata/identity.json", import.meta.url), "utf8"),
) as {
  audience: string
  jwks: { keys: Jwk[] }
  cases: {
    name: string
    token: string
    now: number
    expect: string
    identity?: Record<string, unknown>
  }[]
}

const camel = (s: string) => s.replace(/_(\w)/g, (_, c: string) => c.toUpperCase())

describe("verifyIdentity", () => {
  for (const c of vectors.cases) {
    it(c.name, async () => {
      const verify = verifyIdentity(c.token, {
        keys: vectors.jwks,
        audience: vectors.audience,
        now: c.now,
      })
      if (c.expect === "ok") {
        const identity = await verify
        for (const [k, v] of Object.entries(c.identity ?? {})) {
          expect((identity as unknown as Record<string, unknown>)[camel(k)]).toEqual(v)
        }
      } else {
        await expect(verify).rejects.toMatchObject({ reason: c.expect })
      }
    })
  }

  it("a missing header", async () => {
    await expect(identityOf(new Headers(), { keys: [], audience: "a" })).rejects.toBeInstanceOf(
      IdentityError,
    )
  })

  it("fetches the key set again for an unknown kid, at most every refreshGap", async () => {
    let fetches = 0
    let served: Jwk[] = []
    const keys = remoteIdentityKeys("https://gw.example/.well-known/opngw/jwks.json", {
      refreshGap: 60_000,
      fetch: () => {
        fetches++
        return Promise.resolve(Response.json({ keys: served }))
      },
    })
    const ok = vectors.cases[0]!
    const options = { keys, audience: vectors.audience, now: ok.now }
    await expect(verifyIdentity(ok.token, options)).rejects.toMatchObject({ reason: "unknown_key" })
    expect(fetches).toBe(1) // the refresh right after the first fetch is within the gap
    served = vectors.jwks.keys
    await expect(verifyIdentity(ok.token, options)).rejects.toMatchObject({ reason: "unknown_key" })
    expect(fetches).toBe(1)
    const fresh = remoteIdentityKeys("https://gw.example/jwks", {
      refreshGap: 0,
      fetch: () => {
        fetches++
        return Promise.resolve(Response.json({ keys: fetches > 2 ? served : [] }))
      },
    })
    await expect(verifyIdentity(ok.token, { ...options, keys: fresh })).resolves.toMatchObject({
      subject: "key:k_123",
    })
    expect(fetches).toBe(3)
  })
})
