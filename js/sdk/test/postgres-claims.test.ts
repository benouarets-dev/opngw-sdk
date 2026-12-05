import { describe, expect, it } from "vitest"

import { InvalidRequestError } from "../src/errors.js"
import type { Identity } from "../src/identity.js"
import { CLAIMS_SETTING, claimsStatement, identityClaims } from "../src/postgres.js"

describe("postgres claims", () => {
  it("builds the claims of an identity (ADR-0129 §2)", () => {
    const identity: Identity = {
      subject: "u-1",
      authMethod: "oauth",
      issuer: "https://login.example",
      tenant: "acme",
      organization: "org-1",
      clientId: "web",
      scopes: ["orders:read"],
      permissions: ["admin"],
      tokenId: "jti-1",
    }
    expect(identityClaims(identity)).toEqual({
      sub: "u-1",
      role: "authenticated",
      iss: "https://login.example",
      auth_method: "oauth",
      tenant: "acme",
      organization: "org-1",
      scopes: ["orders:read"],
      permissions: ["admin"],
      client_id: "web",
    })
    const key: Identity = {
      subject: "key:k1",
      authMethod: "api_key",
      keyId: "k1",
      scopes: [],
      permissions: [],
    }
    expect(identityClaims(key)).toEqual({
      sub: "key:k1",
      role: "authenticated",
      auth_method: "api_key",
      scopes: [],
      permissions: [],
      key_id: "k1",
    })
  })

  it("builds the statement", () => {
    expect(CLAIMS_SETTING).toBe("request.jwt.claims")
    const { sql, params } = claimsStatement({ sub: "u-1", role: "authenticated" })
    expect(sql).toBe("SELECT set_config('request.jwt.claims', $1, true)")
    expect(params).toEqual(['{"sub":"u-1","role":"authenticated"}'])
    expect(() => claimsStatement([] as unknown as Record<string, unknown>)).toThrow(
      InvalidRequestError,
    )
  })
})
