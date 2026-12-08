import { afterEach, describe, expect, it, vi } from "vitest"

import { component, components, ConfigurationError, parseComponents } from "../src/index.js"

const example = JSON.stringify({
  version: 1,
  extra: true,
  components: {
    api: { host: "api", port: 8080, protocol: "http", url: "http://api:8080", weight: 3 },
    rpc: { host: "rpc", port: 9090, protocol: "grpc", url: "https://rpc:9090", tls: true },
    cache: { host: "cache", port: 6379, protocol: "tcp" },
  },
})

describe("parseComponents", () => {
  it("parses http, grpc and tcp entries", () => {
    const all = parseComponents(example)
    expect(Object.keys(all).sort()).toEqual(["api", "cache", "rpc"])
    expect(all.api).toEqual({
      host: "api",
      port: 8080,
      protocol: "http",
      url: "http://api:8080",
      tls: false,
      address: "api:8080",
    })
    expect(all.rpc?.address).toBe("rpc:9090")
    expect(all.rpc?.tls).toBe(true)
    expect(all.rpc?.url).toBe("https://rpc:9090")
    expect(all.cache).toEqual({
      host: "cache",
      port: 6379,
      protocol: "tcp",
      tls: false,
      address: "cache:6379",
    })
    expect(all.cache?.url).toBeUndefined()
  })

  it("gives no components for missing or empty text", () => {
    expect(parseComponents()).toEqual({})
    expect(parseComponents("")).toEqual({})
    expect(parseComponents("  ")).toEqual({})
  })

  it("refuses a newer version", () => {
    expect(() => parseComponents('{"version": 2, "components": {}}')).toThrow(ConfigurationError)
    expect(() => parseComponents('{"version": 2}')).toThrow(/OPNGW_COMPONENTS/)
  })

  it("refuses malformed JSON", () => {
    expect(() => parseComponents("{not json")).toThrow(ConfigurationError)
    expect(() => parseComponents("{not json")).toThrow(/OPNGW_COMPONENTS/)
  })
})

describe("components from process.env", () => {
  afterEach(() => {
    vi.unstubAllEnvs()
  })

  it("reads OPNGW_COMPONENTS", () => {
    vi.stubEnv("OPNGW_COMPONENTS", example)
    expect(Object.keys(components()).sort()).toEqual(["api", "cache", "rpc"])
    expect(component("rpc").address).toBe("rpc:9090")
  })

  it("throws for an unknown name", () => {
    vi.stubEnv("OPNGW_COMPONENTS", example)
    expect(() => component("nope")).toThrow(ConfigurationError)
    expect(() => component("nope")).toThrow(/OPNGW_COMPONENTS/)
  })

  it("has none where the variable is unset", () => {
    vi.stubEnv("OPNGW_COMPONENTS", "")
    expect(components()).toEqual({})
    expect(() => component("api")).toThrow(ConfigurationError)
  })
})
