import { describe, expect, expectTypeOf, it } from "vitest"
import type {
  DurableObjectId,
  DurableObjectNamespace,
  DurableObjectState,
  DurableObjectStub,
} from "../src/durable-objects.js"
import { bindingNames, createEnv, durableObject, kv } from "../src/env.js"
import { ConfigurationError, OpngwError, WrongKindError } from "../src/errors.js"

const BINDINGS = JSON.stringify({
  rooms: { kind: "durable_object", class_name: "ChatRoom", component: "chat" },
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

describe("Durable Objects in containers", () => {
  const env = createEnv({ vars: { OPNGW_BINDINGS: BINDINGS } })

  it("describes the namespace", () => {
    const rooms = env.rooms as unknown as { kind: string; name: string; className: string }
    expect(rooms.kind).toBe("durable_object")
    expect(rooms.name).toBe("rooms")
    expect(rooms.className).toBe("ChatRoom")
    expect(bindingNames(env)).toContain("rooms")
    expect(JSON.stringify({ rooms: (rooms as { toJSON?: unknown }).toJSON })).toBe("{}")
  })

  it("throws unsupported_in_containers on every other use", async () => {
    const rooms = durableObject("rooms", env)
    expect(() => rooms.getByName("lobby")).toThrow(ConfigurationError)
    expect(() => rooms.idFromName("lobby")).toThrow(
      expect.objectContaining({ code: "unsupported_in_containers" }),
    )
    try {
      rooms.newUniqueId()
      expect.unreachable()
    } catch (error) {
      expect(error).toBeInstanceOf(OpngwError)
      expect((error as Error).message).toMatch(/isolates \(opngw ADR-0091\)/)
      expect((error as Error).message).toMatch(/chat/)
    }
    // Not a thenable: awaiting the binding does not throw.
    expect((await Promise.resolve(env.rooms)) === env.rooms).toBe(true)
  })

  it("checks kinds both ways", () => {
    expect(() => kv("rooms", env)).toThrow(WrongKindError)
    expect(() => durableObject("cache", env)).toThrow(
      expect.objectContaining({ code: "wrong_kind" }),
    )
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
