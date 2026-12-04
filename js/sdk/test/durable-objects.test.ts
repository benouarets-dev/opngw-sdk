import { describe, expect, expectTypeOf, it } from "vitest"
import type {
  DurableObjectId,
  DurableObjectNamespace,
  DurableObjectState,
  DurableObjectStub,
} from "../src/durable-objects.js"
import { DurableObjectClient } from "../src/durable-objects.js"
import { bindingNames, createEnv, durableObject, kv } from "../src/env.js"
import {
  ConfigurationError,
  InvalidRequestError,
  UnavailableError,
  UnsupportedError,
  WrongKindError,
} from "../src/errors.js"
import { decodeValue, encodeValue } from "../src/rpc-value.js"

const BINDINGS = JSON.stringify({
  rooms: {
    kind: "durable_object",
    class_name: "Counter",
    component: "api",
    runtime: "container",
    unique_key: "app1-production-C",
  },
  old: { kind: "durable_object", class_name: "ChatRoom", component: "chat" },
  cache: { kind: "kv" },
})

/** Looks like workerd's native namespace binding: its own class, no `kind`. */
class DurableObjectNamespaceFake {
  readonly calls: string[] = []
  idFromName(name: string) {
    this.calls.push(`idFromName ${name}`)
    return { name, toString: () => "ab".repeat(32), equals: () => true }
  }
  idFromString(id: string) {
    return { toString: () => id, equals: () => true }
  }
  newUniqueId() {
    return this.idFromString("cd".repeat(32))
  }
  get(id: DurableObjectId) {
    return { id, fetch: () => Promise.resolve(new Response("ok")) }
  }
  getByName(name: string) {
    return this.get(this.idFromName(name))
  }
  jurisdiction() {
    return this
  }
}
Object.defineProperty(DurableObjectNamespaceFake, "name", { value: "DurableObjectNamespace" })

/** A fake bindings proxy: records requests, answers with `answer`. */
function proxy(answer: (url: URL, request: Request) => Response | Promise<Response>) {
  const requests: { url: URL; request: Request; body: string }[] = []
  const fetch = async (input: RequestInfo | URL, init?: RequestInit) => {
    const request = new Request(input, init)
    const body = await request.clone().text()
    const url = new URL(request.url)
    requests.push({ url, request, body })
    return answer(url, request)
  }
  return { fetch, requests }
}

describe("Durable Objects in containers", () => {
  it("computes ids as workerd does", () => {
    const env = createEnv({ url: "http://opngw-bindings", vars: { OPNGW_BINDINGS: BINDINGS } })
    const rooms = durableObject("rooms", env) as unknown as DurableObjectClient
    expect([
      rooms.kind,
      rooms.name,
      rooms.className,
      rooms.component,
      rooms.runtime,
      rooms.uniqueKey,
    ]).toEqual(["durable_object", "rooms", "Counter", "api", "container", "app1-production-C"])
    expect(bindingNames(env)).toContain("rooms")
    const lobby = rooms.idFromName("lobby")
    expect(lobby.toString()).toBe(
      "4dd2a4f679bb2f3737da497b001bd923f5daf66bd8e387fcb2f1fcd4344644db",
    )
    expect(lobby.name).toBe("lobby")
    expect(rooms.idFromName("").toString()).toBe(
      "aed86df77dd95849edc8b86303119dcb3f9114ab4c2114945a7ad55c25e1184f",
    )
    const back = rooms.idFromString(lobby.toString().toUpperCase())
    expect(back.equals(lobby)).toBe(true)
    expect(back.name).toBeUndefined()
    const unique = rooms.newUniqueId()
    expect(unique.toString()).toMatch(/^[0-9a-f]{64}$/)
    expect(rooms.idFromString(unique.toString()).equals(unique)).toBe(true)
    const broken = (unique.toString().startsWith("00") ? "11" : "00") + unique.toString().slice(2)
    for (const bad of [broken, "xyz", unique.toString().slice(2)]) {
      expect(() => rooms.idFromString(bad)).toThrow(InvalidRequestError)
    }
    expect(() => durableObject("old", env)).toThrow(ConfigurationError)
  })

  it("calls RPC methods and fetch through the proxy with name and chain", async () => {
    const { fetch, requests } = proxy((url) => {
      if (url.pathname.endsWith("/rpc/increment")) {
        return Response.json({ result: { $opngw: "bigint", v: "9007199254740993" } })
      }
      if (url.pathname.endsWith("/rpc/fail")) {
        return Response.json({ exception: { name: "RangeError", message: "too far" } })
      }
      if (url.pathname.endsWith("/rpc/busy")) {
        return Response.json(
          { error: { code: "overloaded", message: "busy" } },
          { status: 503, headers: { "x-opngw-error": "overloaded" } },
        )
      }
      return new Response("object says hi", { status: 418, headers: { "x-opngw-error": "teapot" } })
    })
    const env = createEnv({
      url: "http://opngw-bindings",
      vars: { OPNGW_BINDINGS: BINDINGS },
      fetch,
    })
    const rooms = durableObject<{
      increment(by: number, data: Uint8Array): bigint
      fail(): void
      busy(): void
    }>("rooms", env)
    const stub = rooms.getByName("lö bby/1!")
    const chain = Symbol.for("opngw.objectChain")
    ;(globalThis as Record<symbol, unknown>)[chain] = () => "uk/abc"
    try {
      expect(await stub.increment(1, new Uint8Array([120]))).toBe(9007199254740993n)
    } finally {
      delete (globalThis as Record<symbol, unknown>)[chain]
    }
    const call = requests.at(-1)!
    expect(call.request.method).toBe("POST")
    expect(call.url.pathname).toBe(`/v1/objects/rooms/${stub.id.toString()}/rpc/increment`)
    expect(call.body).toBe('{"args":[1,{"$opngw":"bytes","v":"eA=="}]}')
    expect(call.request.headers.get("x-opngw-object-name")).toBe("l%C3%B6%20bby%2F1%21")
    expect(call.request.headers.get("x-opngw-object-chain")).toBe("uk/abc")

    await expect(stub.fail()).rejects.toThrow(
      expect.objectContaining({ name: "RangeError", message: "too far" }),
    )
    expect(requests.at(-1)!.request.headers.get("x-opngw-object-chain")).toBeNull()
    await expect(stub.busy()).rejects.toThrow(UnavailableError)
    await expect(
      (stub as unknown as { x(f: () => void): Promise<void> }).x(() => {}),
    ).rejects.toThrow(UnsupportedError)
    // Not a thenable: awaiting a stub does not call.
    expect((await Promise.resolve(stub)) === stub).toBe(true)

    const unique = rooms.get(rooms.newUniqueId())
    const res = await unique.fetch("http://rooms/a%2Fb/c?x=1", {
      method: "PUT",
      body: "body",
      headers: { authorization: "Bearer user" },
    })
    expect(res.status).toBe(418)
    expect(await res.text()).toBe("object says hi")
    const f = requests.at(-1)!
    expect(f.request.method).toBe("PUT")
    expect(f.url.pathname).toBe(`/v1/objects/rooms/${unique.id.toString()}/fetch/a%2Fb/c`)
    expect(f.url.search).toBe("?x=1")
    expect(f.body).toBe("body")
    expect(f.request.headers.get("authorization")).toBe("Bearer user")
    expect(f.request.headers.get("x-opngw-object-url")).toBe("http://rooms/a%2Fb/c?x=1")
    expect(f.request.headers.get("x-opngw-object-name")).toBeNull()
  })

  it("checks kinds both ways", () => {
    const env = createEnv({ url: "http://x", vars: { OPNGW_BINDINGS: BINDINGS } })
    expect(() => kv("rooms", env)).toThrow(WrongKindError)
    expect(() => durableObject("cache", env)).toThrow(
      expect.objectContaining({ code: "wrong_kind" }),
    )
  })
})

describe("RPC values (ADR-0121 §4)", () => {
  it("round-trips every tagged value", () => {
    const when = new Date(1800000000123)
    const cases: [unknown, unknown][] = [
      [null, null],
      [true, true],
      [42, 42],
      [12345678901234567890n, { $opngw: "bigint", v: "12345678901234567890" }],
      ["hé", "hé"],
      [new Uint8Array([1, 2, 255]), { $opngw: "bytes", v: "AQL/" }],
      [when, { $opngw: "date", v: 1800000000123 }],
      [undefined, { $opngw: "undefined" }],
      [new Map([[1, "a"]]), { $opngw: "map", v: [[1, "a"]] }],
      [new Set(["a", 2]), { $opngw: "set", v: ["a", 2] }],
      [
        { $opngw: "x", a: [1] },
        { $opngw: "object", v: { $opngw: "x", a: [1] } },
      ],
    ]
    for (const [value, wire] of cases) {
      expect(encodeValue(value)).toEqual(wire)
      expect(decodeValue(JSON.parse(JSON.stringify(wire)))).toEqual(value)
    }
    const error = new RangeError("no")
    expect(encodeValue(error)).toEqual({ $opngw: "error", name: "RangeError", message: "no" })
    const back = decodeValue({ $opngw: "error", name: "RangeError", message: "no" }) as Error
    expect([back.name, back.message]).toEqual(["RangeError", "no"])
    expect(encodeValue(new ArrayBuffer(1))).toEqual({ $opngw: "bytes", v: "AA==" })
    for (const bad of [
      () => {},
      Symbol("s"),
      NaN,
      new (class Foo {
        x = 1
      })(),
    ]) {
      expect(() => encodeValue(bad)).toThrow(UnsupportedError)
    }
  })
})

describe("Durable Objects in isolates", () => {
  it("hands out workerd's namespace unchanged", async () => {
    const rooms = new DurableObjectNamespaceFake()
    const env = createEnv({ vars: { rooms, OPNGW_BINDINGS: BINDINGS } })
    expect(env.rooms).toBe(rooms)
    const ns = durableObject("rooms", env)
    expect(ns).toBe(rooms)
    const stub = ns.getByName("lobby")
    expect(await (await stub.fetch("http://do/")).text()).toBe("ok")
    expect(rooms.calls).toEqual(["idFromName lobby"])
  })

  it("recognizes a namespace without OPNGW_BINDINGS", () => {
    const rooms = new DurableObjectNamespaceFake()
    const env = createEnv({ vars: { rooms, other: { idFromName: () => null } } })
    expect(bindingNames(env)).toEqual(["rooms"])
    expect(durableObject("rooms", env)).toBe(rooms)
  })
})

describe("Durable Object typings", () => {
  class ChatRoom {
    protected ctx!: DurableObjectState
    count = 0
    say(text: string, times: number): string {
      return text.repeat(times)
    }
    history(): Promise<string[]> {
      return Promise.resolve([])
    }
    fetch(_request: Request): Response {
      return new Response()
    }
    alarm(): void {}
  }

  it("maps the class's methods to RPC methods returning promises", () => {
    type Stub = DurableObjectStub<ChatRoom>
    expectTypeOf<Stub["say"]>().toEqualTypeOf<(text: string, times: number) => Promise<string>>()
    expectTypeOf<Stub["history"]>().toEqualTypeOf<() => Promise<string[]>>()
    expectTypeOf<Stub["count"]>().toEqualTypeOf<Promise<number>>()
    expectTypeOf<Stub["fetch"]>().returns.toEqualTypeOf<Promise<Response>>()
    expectTypeOf<Stub>().not.toHaveProperty("alarm")
    expectTypeOf<Stub>().not.toHaveProperty("ctx")
    expectTypeOf<Stub["id"]>().toEqualTypeOf<DurableObjectId>()
    expectTypeOf<DurableObjectNamespace<ChatRoom>["getByName"]>().returns.toEqualTypeOf<Stub>()
    // Untyped stubs have fetch only.
    expectTypeOf<DurableObjectStub>().not.toHaveProperty("say")
    expectTypeOf(durableObject<ChatRoom>).returns.toEqualTypeOf<DurableObjectNamespace<ChatRoom>>()
  })
})
