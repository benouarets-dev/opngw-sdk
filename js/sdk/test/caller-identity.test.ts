import { copyFileSync, mkdtempSync, readFileSync, utimesSync } from "node:fs"
import { tmpdir } from "node:os"
import { join } from "node:path"
import { fileURLToPath } from "node:url"

import { describe, expect, it } from "vitest"

import {
  CallerIdentity,
  isolateCallerToken,
  callerAuthorization,
  ConfigurationError,
  OpngwError,
  parseCallerAuthorization,
  parseCallers,
  RejectedError,
} from "../src/index.js"

const root = fileURLToPath(new URL("../../../testdata/identity/", import.meta.url))

interface Case {
  name: string
  token: string
  expect: "ok" | "unauthorized" | "invalid"
  caller?: string
  callers?: string
  unset_callers?: boolean
  now?: number
  repeat?: boolean
}
interface Vectors {
  now: number
  application: string
  environment: string
  callers: string
  receiver: string
  cases: Case[]
}
const vectors = JSON.parse(readFileSync(join(root, "vectors.json"), "utf8")) as Vectors

const clock = (unix: number) => () => new Date(unix * 1000)

function receiver(c: Partial<Case> = {}): CallerIdentity {
  const env: Record<string, string | undefined> = { OPNGW_CALLERS: c.callers ?? vectors.callers }
  if (c.unset_callers) delete env.OPNGW_CALLERS
  return new CallerIdentity({
    dir: join(root, vectors.receiver),
    now: clock(c.now ?? vectors.now),
    env,
  })
}

function expectOutcome(fn: () => unknown, expected: string, caller?: string): void {
  if (expected === "ok") {
    const got = fn() as { id: string }
    if (caller !== undefined) expect(got.id).toBe(caller)
    return
  }
  let error: unknown
  try {
    fn()
  } catch (e) {
    error = e
  }
  expect(error).toBeInstanceOf(OpngwError)
  expect((error as OpngwError).code).toBe(expected)
  if (expected === "unauthorized") expect(error).toBeInstanceOf(RejectedError)
}

const api = `spiffe://opngw/component/${vectors.application}/production/api`

describe("caller identity vectors", () => {
  for (const c of vectors.cases) {
    it(c.name, () => {
      const r = receiver(c)
      expectOutcome(() => r.verify(c.token), c.expect, c.caller)
      if (c.repeat) expectOutcome(() => r.verify(c.token), "unauthorized")
    })
  }
})

describe("CallerIdentity", () => {
  const signer = new CallerIdentity({ dir: join(root, "api"), now: clock(vectors.now), env: {} })

  it("signs a token the receiver accepts once", () => {
    const token = signer.token("pay")
    const r = receiver()
    expect(r.verify(token)).toEqual({
      id: api,
      application: vectors.application,
      environment: "production",
      component: "api",
    })
    expectOutcome(() => r.verify(token), "unauthorized")
    const header = JSON.parse(Buffer.from(token.split(".")[0]!, "base64url").toString()) as {
      x5c: string[]
    }
    expect(header).toMatchObject({ alg: "ES256", typ: "JWT" })
    expect(header.x5c).toHaveLength(2)
  })

  it("takes a full SPIFFE ID and goes through the Authorization header", () => {
    const token = signer.token(`spiffe://opngw/component/${vectors.application}/production/pay`)
    const parsed = parseCallerAuthorization(callerAuthorization(token))
    expect(parsed).toBe(token)
    expect(receiver().verify(parsed!).id).toBe(api)
  })

  it("refuses to sign past the certificate's notAfter and bad audiences", () => {
    const late = new CallerIdentity({
      dir: join(root, "api"),
      now: clock(vectors.now + 200 * 365 * 86400),
      env: {},
    })
    expect(() => late.token("pay")).toThrow(ConfigurationError)
    for (const bad of ["", "a/b", "spiffe://opngw/component/x/y"]) {
      expect(() => signer.token(bad)).toThrow(ConfigurationError)
    }
  })

  it("names the sibling from OPNGW_APPLICATION and OPNGW_ENVIRONMENT", () => {
    const other = new CallerIdentity({
      dir: join(root, "api"),
      now: clock(vectors.now),
      env: { OPNGW_APPLICATION: "app", OPNGW_ENVIRONMENT: "staging" },
    })
    expect(() => receiver().verify(other.token("pay"))).toThrow(/another component/)
  })

  it("re-reads the files when they change", () => {
    const dir = mkdtempSync(join(tmpdir(), "opngw-identity-"))
    const copy = (from: string) => {
      for (const f of ["tls.crt", "tls.key", "ca.pem"])
        copyFileSync(join(root, from, f), join(dir, f))
    }
    copy("api")
    const id = new CallerIdentity({ dir, now: clock(vectors.now), env: {} })
    expect(id.id()).toBe(api)
    copy("pay")
    const later = new Date(Date.now() + 60_000)
    for (const f of ["tls.crt", "tls.key", "ca.pem"]) utimesSync(join(dir, f), later, later)
    expect(id.id()).toMatch(/\/pay$/)
  })
})

describe("helpers", () => {
  it("parses Authorization values", () => {
    expect(parseCallerAuthorization("Opngw-Identity abc")).toBe("abc")
    expect(parseCallerAuthorization("opngw-identity   abc")).toBe("abc")
    expect(parseCallerAuthorization(" OPNGW-IDENTITY abc ")).toBe("abc")
    for (const bad of ["Bearer abc", "Opngw-Identity", "Opngw-Identity a b", undefined]) {
      expect(parseCallerAuthorization(bad)).toBeUndefined()
    }
  })

  it("parses OPNGW_CALLERS", () => {
    expect(parseCallers("")).toBeUndefined()
    expect(parseCallers('{"version":1,"callers":["a/","b"]}')).toEqual(["a/", "b"])
    for (const bad of ['{"version":2,"callers":[]}', "[", '{"callers":[1]}']) {
      expect(() => parseCallers(bad)).toThrow(ConfigurationError)
    }
  })
})

describe("isolateCallerToken", () => {
  const read = (dir: string, file: string) => readFileSync(join(root, dir, file), "utf8")
  const caller = vectors.receiver === "pay" ? "api" : "pay"
  const env = {
    OPNGW_IDENTITY_CERT: read(caller, "tls.crt"),
    OPNGW_IDENTITY_KEY: read(caller, "tls.key"),
    OPNGW_IDENTITY_CA: read(caller, "ca.pem"),
  }

  it("signs with WebCrypto from the bindings, and the receiver accepts it", async () => {
    const at = new Date(vectors.now * 1000)
    const token = await isolateCallerToken(env, vectors.receiver, at)
    const got = receiver().verify(token)
    expect(got.id).toBe(
      `spiffe://opngw/component/${vectors.application}/${vectors.environment}/${caller}`,
    )
  })

  it("refuses without an identity or after its expiry", async () => {
    await expect(isolateCallerToken({}, vectors.receiver)).rejects.toBeInstanceOf(
      ConfigurationError,
    )
    await expect(
      isolateCallerToken(env, vectors.receiver, new Date(8105961600 * 1000)),
    ).rejects.toThrow(/expired/)
    await expect(isolateCallerToken(env, "a/b")).rejects.toBeInstanceOf(ConfigurationError)
  })
})
