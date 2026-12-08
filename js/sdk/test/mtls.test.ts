import { copyFileSync, mkdtempSync, readFileSync, utimesSync } from "node:fs"
import { request } from "node:https"
import type { AddressInfo } from "node:net"
import { tmpdir } from "node:os"
import { join } from "node:path"
import * as tls from "node:tls"
import { createServer as createHttpsServer } from "node:https"
import { fileURLToPath } from "node:url"
import { X509Certificate } from "node:crypto"

import { describe, expect, it } from "vitest"

import {
  CallerIdentity,
  ConfigurationError,
  RejectedError,
  mtlsMode,
  type Caller,
} from "../src/index.js"

const root = fileURLToPath(new URL("../../../testdata/identity/", import.meta.url))
const dirOf = (name: string) => join(root, "mtls", name)

interface Vectors {
  application: string
  environment: string
  callers: string
  server: {
    name: string
    server: string
    client: string | null
    mode: "optional" | "required"
    expect: "ok" | "refused" | "unauthorized"
    peer?: { kind: "component" | "gateway" | "none"; id?: string }
  }[]
  client: {
    name: string
    server: string
    client: string
    component: string
    expect: "ok" | "refused"
  }[]
  rotation: { server: string; renewed: string; client: string; component: string }
}
const vectors = JSON.parse(readFileSync(join(root, "mtls.json"), "utf8")) as Vectors

const files = (dir: string) => ({
  key: readFileSync(join(dir, "tls.key"), "utf8"),
  cert: readFileSync(join(dir, "tls.crt"), "utf8"),
})

function leafOf(dir: string): Buffer {
  return new X509Certificate(readFileSync(join(dir, "tls.crt"))).raw
}

function listen(server: tls.Server): Promise<number> {
  return new Promise((resolve) =>
    server.listen(0, "127.0.0.1", () => resolve((server.address() as AddressInfo).port)),
  )
}

type Outcome = { kind: "refused" } | { kind: "ok"; socket: tls.TLSSocket }

describe("mTLS server (testdata/identity/mtls.json)", () => {
  for (const c of vectors.server) {
    it(c.name, async () => {
      const identity = new CallerIdentity({
        dir: dirOf(c.server),
        env: { OPNGW_CALLERS: vectors.callers, OPNGW_MTLS: c.mode },
      })
      expect(identity.mtlsMode()).toBe(c.mode)
      const server = identity.secureServer(tls.createServer(identity.serverTlsOptions(c.mode)))
      const outcome = new Promise<Outcome>((resolve) => {
        server.on("tlsClientError", () => resolve({ kind: "refused" }))
        server.on("secureConnection", (socket: tls.TLSSocket) =>
          resolve(socket.destroyed ? { kind: "refused" } : { kind: "ok", socket }),
        )
      })
      const port = await listen(server)
      const client = tls.connect({
        host: "127.0.0.1",
        port,
        rejectUnauthorized: false,
        ...(c.client === null ? {} : files(dirOf(c.client))),
      })
      client.on("error", () => {})
      const got = await outcome
      client.destroy()
      try {
        if (c.expect === "refused") {
          expect(got.kind).toBe("refused")
          return
        }
        expect(got.kind).toBe("ok")
        const socket = (got as { socket: tls.TLSSocket }).socket
        if (c.expect === "unauthorized") {
          let error: unknown
          try {
            identity.peerCaller(socket)
          } catch (e) {
            error = e
          }
          expect(error).toBeInstanceOf(RejectedError)
          expect((error as RejectedError).code).toBe("unauthorized")
          return
        }
        const peer = identity.peerCaller(socket)
        if (c.peer?.kind === "none") {
          expect(peer).toBeUndefined()
        } else {
          expect(peer?.id).toBe(c.peer?.id)
          expect(peer?.isGateway === true).toBe(c.peer?.kind === "gateway")
          if (c.peer?.kind === "component") {
            expect(peer?.application).toBe(vectors.application)
            expect(peer?.environment).toBe(vectors.environment)
          }
        }
        socket.destroy()
      } finally {
        server.close()
      }
    })
  }
})

describe("mTLS client (testdata/identity/mtls.json)", () => {
  for (const c of vectors.client) {
    it(c.name, async () => {
      const server = tls.createServer(files(dirOf(c.server)), (s) => s.end())
      const port = await listen(server)
      const identity = new CallerIdentity({ dir: dirOf(c.client), env: {} })
      const result = await new Promise<"ok" | "refused">((resolve) => {
        const socket = tls.connect({
          host: "127.0.0.1",
          port,
          ...identity.clientTlsOptions(c.component),
        })
        socket.on("secureConnect", () => {
          socket.destroy()
          resolve("ok")
        })
        socket.on("error", () => resolve("refused"))
      })
      server.close()
      expect(result).toBe(c.expect)
    })
  }
})

function copyIdentity(from: string, to: string, mtime: Date): void {
  for (const name of ["tls.crt", "tls.key", "ca.pem"]) {
    copyFileSync(join(from, name), join(to, name))
    utimesSync(join(to, name), mtime, mtime)
  }
}

describe("mTLS rotation", () => {
  it("serves the renewed certificate to new connections and keeps the old ones", async () => {
    const r = vectors.rotation
    const dir = mkdtempSync(join(tmpdir(), "opngw-mtls-"))
    copyIdentity(dirOf(r.server), dir, new Date(Date.now() - 3600_000))
    const server = new CallerIdentity({ dir, env: { OPNGW_CALLERS: vectors.callers } })
    const listener = server.secureServer(
      tls.createServer(server.serverTlsOptions("required"), (s) => s.pipe(s)),
    )
    const port = await listen(listener)
    const client = new CallerIdentity({ dir: dirOf(r.client), env: {} })
    const connect = () =>
      new Promise<tls.TLSSocket>((resolve, reject) => {
        const s = tls.connect({ host: "127.0.0.1", port, ...client.clientTlsOptions(r.component) })
        s.once("secureConnect", () => resolve(s))
        s.once("error", reject)
      })
    const echo = (s: tls.TLSSocket, text: string) =>
      new Promise<string>((resolve) => {
        s.once("data", (d: Buffer) => resolve(d.toString()))
        s.write(text)
      })
    const first = await connect()
    expect(Buffer.compare(first.getPeerX509Certificate()!.raw, leafOf(dirOf(r.server)))).toBe(0)
    expect(await echo(first, "before")).toBe("before")
    copyIdentity(dirOf(r.renewed), dir, new Date())
    const second = await connect()
    expect(Buffer.compare(second.getPeerX509Certificate()!.raw, leafOf(dirOf(r.renewed)))).toBe(0)
    expect(await echo(second, "renewed")).toBe("renewed")
    expect(await echo(first, "still open")).toBe("still open")
    first.destroy()
    second.destroy()
    listener.close()
  })

  it("presents the renewed certificate on the agent's next connection", async () => {
    const r = vectors.rotation
    // The client rotates: pay calls api, then pay's files are replaced by pay-renewed.
    const dir = mkdtempSync(join(tmpdir(), "opngw-mtls-"))
    copyIdentity(dirOf(r.server), dir, new Date(Date.now() - 3600_000))
    const server = new CallerIdentity({
      dir: dirOf(r.client),
      env: { OPNGW_CALLERS: vectors.callers },
    })
    let release: () => void = () => {}
    const held = new Promise<void>((resolve) => (release = resolve))
    const https = server.secureServer(
      createHttpsServer(server.serverTlsOptions("required"), (req, res) => {
        const socket = req.socket
        let fingerprint = "none"
        if (socket instanceof tls.TLSSocket) {
          server.peerCaller(socket) // refuses a certificate the server would not accept
          fingerprint = socket.getPeerX509Certificate()?.fingerprint256 ?? "none"
        }
        if (req.url === "/hold") void held.then(() => res.end(fingerprint))
        else res.end(fingerprint)
      }),
    )
    const port = await listen(https)
    const agent = new CallerIdentity({ dir, env: {} }).httpsAgent(r.client)
    const get = (path: string) =>
      new Promise<string>((resolve, reject) => {
        request({ host: "127.0.0.1", port, path, agent }, (res) => {
          let text = ""
          res.on("data", (d: Buffer) => (text += d.toString()))
          res.on("end", () => resolve(text))
        })
          .on("error", reject)
          .end()
      })
    const fingerprintOf = (name: string) =>
      new X509Certificate(readFileSync(join(dirOf(name), "tls.crt"))).fingerprint256
    try {
      expect(await get("/")).toBe(fingerprintOf(r.server))
      const first = get("/hold") // keeps the pooled connection busy
      await new Promise((resolve) => setTimeout(resolve, 50))
      copyIdentity(dirOf(r.renewed), dir, new Date())
      expect(await get("/")).toBe(fingerprintOf(r.renewed)) // a new connection
      release()
      expect(await first).toBe(fingerprintOf(r.server)) // the old connection still works
    } finally {
      agent.destroy()
      https.close()
    }
  })
})

describe("mTLS helpers", () => {
  it("reads OPNGW_MTLS", () => {
    expect(new CallerIdentity({ env: {} }).mtlsMode()).toBeUndefined()
    expect(new CallerIdentity({ env: { OPNGW_MTLS: "required" } }).mtlsMode()).toBe("required")
    expect(() => new CallerIdentity({ env: { OPNGW_MTLS: "sometimes" } }).mtlsMode()).toThrow(
      ConfigurationError,
    )
    const saved = process.env.OPNGW_MTLS
    delete process.env.OPNGW_MTLS
    try {
      expect(mtlsMode()).toBeUndefined()
    } finally {
      if (saved !== undefined) process.env.OPNGW_MTLS = saved
    }
  })

  it("serves HTTPS to a sibling with the agent", async () => {
    const server = new CallerIdentity({
      dir: dirOf("pay"),
      env: { OPNGW_CALLERS: vectors.callers },
    })
    const https = server.secureServer(
      createHttpsServer(server.serverTlsOptions("required"), (req, res) => {
        const peer: Caller | undefined =
          req.socket instanceof tls.TLSSocket ? server.peerCaller(req.socket) : undefined
        res.end(peer?.component ?? "nobody")
      }),
    )
    const port = await listen(https)
    const agent = new CallerIdentity({ dir: dirOf("api"), env: {} }).httpsAgent("pay")
    const body = await new Promise<string>((resolve, reject) => {
      request({ host: "127.0.0.1", port, path: "/", agent }, (res) => {
        let text = ""
        res.on("data", (d: Buffer) => (text += d.toString()))
        res.on("end", () => resolve(text))
      })
        .on("error", reject)
        .end()
    })
    agent.destroy()
    https.close()
    expect(body).toBe("api")
  })
})
