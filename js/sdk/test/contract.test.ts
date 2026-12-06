/**
 * Contract tests against a real bindings proxy: opngw-agent's test-only RPC server
 * (scripts/bindings-rpc-test-server.sh there) in front of a real storage node and database node.
 * Set OPNGW_SDK_TEST_RPC_URL (e.g. http://127.0.0.1:7787); skipped otherwise. The server's
 * bindings: files (bucket), cache (SQLite), gone (SQLite without a database), db (PostgreSQL),
 * payments (a service binding to an echo server), down (a service binding without a target),
 * config (a KV namespace), jobs and jobs-dlq (queues; nothing pushes to consumers there),
 * checkout (a workflow binding to a stand-in of the control plane, whose status answers carry the
 * params and events as the output).
 */
import { describe, expect, test } from "vitest"
import {
  BindingNotFoundError,
  bindingNames,
  bucket,
  email,
  vectorize,
  InstanceExistsError,
  InstanceFinishedError,
  InstanceNotFoundError,
  InvalidRequestError,
  kv,
  loadEnv,
  MessageNotFoundError,
  queue,
  parseConnectionString,
  postgres,
  RangeNotSatisfiableError,
  service,
  sqlite,
  SqliteError,
  TooLargeError,
  UnavailableError,
  workflow,
  WrongKindError,
  type BucketBinding,
  type Env,
} from "../src/index.js"
import { errorFromResponse } from "../src/transport.js"

const url = process.env.OPNGW_SDK_TEST_RPC_URL ?? ""
const run = `ts-${Date.now().toString(36)}-${Math.random().toString(36).slice(2, 6)}`

describe.skipIf(!url)("contract against a real bindings proxy", () => {
  let env: Env
  let files: BucketBinding
  const key = (k: string) => `${run}/${k}`

  test("discovery", async () => {
    env = await loadEnv({ vars: { OPNGW_BINDINGS_URL: url } })
    files = bucket("files", env)
    // mail, vectors, images, browser, stream and media are optional bindings of the test server
    // (email, a vector store, images, stream and media, which opngw serves from the control plane,
    // ADR-0131, headless browsers).
    const optional = new Set(["mail", "vectors", "images", "browser", "stream", "media"])
    expect(
      bindingNames(env)
        .filter((n) => !optional.has(n))
        .sort(),
    ).toEqual([
      "archive",
      "cache",
      "checkout",
      "config",
      "db",
      "down",
      "files",
      "gone",
      "jobs",
      "jobs-dlq",
      "payments",
    ])
    const listing = (await (await fetch(`${url}/v1/bindings`)).json()) as {
      version: number
      bindings: Record<string, Record<string, unknown>>
    }
    expect(listing.version).toBe(1)
    expect(listing.bindings.db).toMatchObject({
      kind: "postgres",
      database: "shop",
      user: "shop_app",
    })
    expect(listing.bindings.db).not.toHaveProperty("password")
  })

  test("bucket versions (ADR-0107)", async () => {
    const archive = bucket("archive", env)
    const key = `${run}/versions/doc`
    const v1 = await archive.put(key, "one")
    const v2 = await archive.put(key, "two")
    expect(v1.version).toBeTruthy()
    expect(v2.version).toBeTruthy()
    expect(v1.version).not.toBe(v2.version)
    expect((await archive.head(key))!.version).toBe(v2.version)
    const old = await archive.get(key, { versionId: v1.version! })
    expect(await old!.text()).toBe("one")
    expect(old!.version).toBe(v1.version)
    expect(await archive.head(key, { versionId: "no-such-version" })).toBeNull()
    await archive.put(`${run}/versions/other`, "x")
    await archive.delete(key)
    expect(await archive.head(key)).toBeNull()
    const page = await archive.listVersions({ prefix: `${run}/versions/`, limit: 1 })
    expect(page.truncated).toBe(true)
    expect(page.versions.map((v) => [v.deleteMarker, v.latest])).toEqual([
      [true, true],
      [false, false],
      [false, false],
    ])
    expect(page.versions.slice(1).map((v) => v.versionId)).toEqual([v2.version, v1.version])
    const marker = page.versions[0]!.versionId
    expect(await archive.head(key, { versionId: marker })).toBeNull()
    const rest = await archive.listVersions({ prefix: `${run}/versions/`, cursor: page.cursor! })
    expect(rest.versions.map((v) => v.key)).toEqual([`${run}/versions/other`])
    await archive.deleteVersion(key, marker)
    expect((await archive.head(key))!.version).toBe(v2.version)
    await archive.deleteVersion(key, v1.version!)
    expect(await archive.get(key, { versionId: v1.version! })).toBeNull()
    const plain = await files.put(`${run}/plain`, "p")
    expect(plain.version).toBeUndefined()
    const listed = await files.listVersions({ prefix: `${run}/plain` })
    expect(listed.versions.map((v) => v.versionId)).toEqual(["null"])
  })

  test("unknown calls and methods", async () => {
    const unknown = await errorFromResponse(await fetch(`${url}/v1/nope`), "c")
    expect(unknown).toMatchObject({ name: "UnknownCallError", code: "unknown_call", status: 404 })
    const method = await errorFromResponse(
      await fetch(`${url}/v1/bindings`, { method: "POST" }),
      "c",
    )
    expect(method).toMatchObject({ name: "MethodNotAllowedError", status: 405, allow: "GET" })
    const head = await fetch(`${url}/v1/buckets/files/objects/${run}`, { method: "PATCH" })
    expect(head.status).toBe(405)
    expect(head.headers.get("x-opngw-error")).toBe("method_not_allowed")
  })

  test("SQLite: rows, 64-bit integers, booleans, errors", async () => {
    const db = sqlite("cache", env)
    const table = `t_${run.replace(/-/g, "_")}`
    await db.exec(
      `CREATE TABLE ${table} (id INTEGER PRIMARY KEY, big INTEGER, flag INTEGER, data BLOB, r REAL)`,
    )
    const max = 2n ** 63n - 1n
    const ins = await db
      .prepare(`INSERT INTO ${table} (id, big, flag, data, r) VALUES (?, ?, ?, ?, ?)`)
      .bind(max, -(2n ** 63n), true, new Uint8Array([0, 255]), 1.5)
      .run()
    expect(ins.meta.changes).toBe(1)
    expect(ins.meta.last_row_id).toBe("9223372036854775807")
    const row = await db.prepare(`SELECT id, big, flag, data, r FROM ${table}`).first()
    expect(row).toEqual({
      id: "9223372036854775807",
      big: "-9223372036854775808",
      flag: 1,
      data: new Uint8Array([0, 255]),
      r: 1.5,
    })
    expect(
      await db
        .prepare("SELECT ? AS v")
        .bind(2 ** 53 - 1)
        .first("v"),
    ).toBe(2 ** 53 - 1)
    expect(await db.prepare("SELECT ? AS v").bind(false).first("v")).toBe(0)
    const err = await db
      .prepare("SELECT * FROM missing_table")
      .all()
      .catch((e: unknown) => e)
    expect(err).toBeInstanceOf(SqliteError)
    expect(err).toMatchObject({ code: "sql", status: 400 })
    await expect(
      db.batch([
        db.prepare(`INSERT INTO ${table} (id) VALUES (1)`),
        db.prepare("INSERT INTO nowhere VALUES (1)"),
      ]),
    ).rejects.toBeInstanceOf(SqliteError)
    expect(await db.prepare(`SELECT count(*) AS n FROM ${table}`).first("n")).toBe(1)
    // Sessions (opngw ADR-0125): servers before read replicas send no bookmark.
    const session = db.withSession("first-primary")
    expect(await session.prepare(`SELECT count(*) AS n FROM ${table}`).first("n")).toBe(1)
    const bookmark = session.getBookmark()
    if (bookmark !== null) expect(bookmark).toMatch(/^[0-9a-f]{16}-[0-9a-f]{16}$/)
    await db.exec(`DROP TABLE ${table}`)
  })

  test("binding errors", async () => {
    const e = await loadEnv({
      vars: { OPNGW_BINDINGS_URL: url },
      bindings: {
        nope: { kind: "sqlite" },
        nobucket: { kind: "bucket" },
        files2: { kind: "sqlite", url },
      },
    })
    await expect(sqlite("nope", e).prepare("SELECT 1").all()).rejects.toBeInstanceOf(
      BindingNotFoundError,
    )
    const wrong = await loadEnv({
      vars: { OPNGW_BINDINGS_URL: url },
      bindings: { files: { kind: "sqlite" } },
    })
    await expect(sqlite("files", wrong).prepare("SELECT 1").all()).rejects.toBeInstanceOf(
      WrongKindError,
    )
    await expect(sqlite("gone", env).prepare("SELECT 1").all()).rejects.toBeInstanceOf(
      UnavailableError,
    )
    const missing = bucket("nobucket", e)
    await expect(missing.get("x")).rejects.toBeInstanceOf(BindingNotFoundError)
    await expect(missing.head("x")).rejects.toBeInstanceOf(BindingNotFoundError)
    await expect(missing.put("x", "y")).rejects.toBeInstanceOf(BindingNotFoundError)
    await expect(missing.delete("x")).rejects.toBeInstanceOf(BindingNotFoundError)
    await expect(missing.list()).rejects.toBeInstanceOf(BindingNotFoundError)
  })

  test("buckets: put, get, head, metadata, ranges", async () => {
    const httpMetadata = {
      contentType: "text/plain; charset=utf-8",
      contentLanguage: "de",
      contentDisposition: 'attachment; filename="a.txt"',
      cacheControl: "max-age=60",
    }
    const put = await files.put(key("a.txt"), "hello world", {
      httpMetadata,
      customMetadata: { Owner: "ada", "trace-id": "1 2 3" },
    })
    expect(put).toMatchObject({ key: key("a.txt"), size: 11 })
    const got = await files.get(key("a.txt"))
    expect(got).toMatchObject({ size: 11, etag: put.etag, httpMetadata })
    expect(got?.customMetadata).toEqual({ owner: "ada", "trace-id": "1 2 3" })
    expect(got?.uploaded.getTime()).toBeGreaterThan(Date.now() - 600_000)
    expect(await got?.text()).toBe("hello world")
    const head = await files.head(key("a.txt"))
    expect(head).toMatchObject({ size: 11, etag: put.etag, httpMetadata })
    const part = await files.get(key("a.txt"), { range: { offset: 6 } })
    expect(part).toMatchObject({ size: 11, range: { offset: 6, length: 5 } })
    expect(await part?.text()).toBe("world")
    const tail = await files.get(key("a.txt"), { range: { suffix: 3 } })
    expect(await tail?.text()).toBe("rld")
    const err = await files
      .get(key("a.txt"), { range: { offset: 50, length: 2 } })
      .catch((e: unknown) => e)
    expect(err).toBeInstanceOf(RangeNotSatisfiableError)
    expect(err).toMatchObject({ code: "range_not_satisfiable", status: 416, size: 11 })
  })

  test("buckets: conditions like R2", async () => {
    const put = await files.put(key("c.txt"), "v1")
    const hit = await files.get(key("c.txt"), { onlyIf: { etagMatches: put.etag } })
    expect(hit && "body" in hit && (await hit.text())).toBe("v1")
    const miss = await files.get(key("c.txt"), { onlyIf: { etagMatches: "nope" } })
    expect(miss).not.toBeNull()
    expect(miss && "body" in miss).toBe(false)
    expect(miss).toMatchObject({ size: 2, etag: put.etag })
    const same = await files.get(key("c.txt"), { onlyIf: { etagDoesNotMatch: put.etag } })
    expect(same && "body" in same).toBe(false)
    expect(same).toMatchObject({ size: 2, etag: put.etag })
    const star = await files.get(key("c.txt"), { onlyIf: new Headers({ "if-none-match": "*" }) })
    expect(star && "body" in star).toBe(false)
    const changed = await files.get(key("c.txt"), { onlyIf: { etagDoesNotMatch: "old" } })
    expect(changed && "body" in changed && (await changed.text())).toBe("v1")
    expect(await files.get(key("none"), { onlyIf: { etagMatches: "x" } })).toBeNull()
  })

  test("buckets: upload dates and conditional uploads", async () => {
    const put = await files.put(key("u.txt"), "v1", { onlyIf: { etagDoesNotMatch: "*" } })
    expect(put).not.toBeNull()
    const uploaded = (await files.head(key("u.txt")))!.uploaded
    const at = uploaded.getTime()
    const hasBody = async (onlyIf: Parameters<BucketBinding["get"]>[1]) => {
      const o = await files.get(key("u.txt"), onlyIf)
      if (o && "body" in o) {
        await o.text()
        return true
      }
      return false
    }
    expect(await hasBody({ onlyIf: { uploadedBefore: new Date(at) } })).toBe(true)
    expect(await hasBody({ onlyIf: { uploadedBefore: new Date(at - 1000) } })).toBe(false)
    expect(await hasBody({ onlyIf: { uploadedAfter: new Date(at - 1000) } })).toBe(true)
    expect(await hasBody({ onlyIf: { uploadedAfter: new Date(at) } })).toBe(false)
    const bad = await fetch(`${url}/v1/buckets/files/objects/${run}/u.txt`, {
      headers: { "if-modified-since": "yesterday" },
    })
    expect(bad.status).toBe(400)

    for (const onlyIf of [
      { etagDoesNotMatch: "*" },
      { etagMatches: "other" },
      { etagDoesNotMatch: put!.etag },
      { uploadedBefore: new Date(at - 1000) },
      { uploadedAfter: new Date(at) },
    ]) {
      expect(await files.put(key("u.txt"), "v2", { onlyIf })).toBeNull()
    }
    expect(await (await files.get(key("u.txt")))?.text()).toBe("v1")
    expect(await files.put(key("u-none"), "x", { onlyIf: { etagMatches: "*" } })).toBeNull()
    expect(await files.head(key("u-none"))).toBeNull()
    const replaced = await files.put(key("u.txt"), "v2", { onlyIf: { etagMatches: put!.etag } })
    expect(replaced?.size).toBe(2)
    // A body in parts: the condition holds or nothing is stored.
    const parts = (n: number) => {
      let sent = 0
      return new ReadableStream<Uint8Array>({
        pull(c) {
          if (sent++ < n) c.enqueue(new Uint8Array(1 << 20).fill(1))
          else c.close()
        },
      })
    }
    expect(
      await files.put(key("u.txt"), parts(9), { onlyIf: { etagMatches: put!.etag } }),
    ).toBeNull()
    const big = await files.put(key("u.txt"), parts(9), { onlyIf: { etagMatches: replaced!.etag } })
    expect(big?.etag).toMatch(/-2$/)
    expect((await files.head(key("u.txt")))?.size).toBe(9 << 20)
  })

  test("buckets: metadata limits", async () => {
    const ok = { a: "x".repeat(1024), b: "y".repeat(1022) }
    await files.put(key("m1"), "x", { customMetadata: ok })
    expect((await files.head(key("m1")))?.customMetadata).toEqual(ok)
    await expect(
      files.put(key("m2"), "x", { customMetadata: { ...ok, b: "y".repeat(1023) } }),
    ).rejects.toBeInstanceOf(TooLargeError)
    // What the SDK refuses, the proxy refuses too.
    const tooLarge = await fetch(`${url}/v1/buckets/files/objects/${run}/m3`, {
      method: "PUT",
      headers: { "x-opngw-meta-a": "x".repeat(1024), "x-opngw-meta-b": "y".repeat(1023) },
      body: "x",
    })
    expect(tooLarge.status).toBe(413)
    expect(tooLarge.headers.get("x-opngw-error")).toBe("too_large")
    await expect(files.put(key("m4"), "x", { customMetadata: { a: "ü" } })).rejects.toBeInstanceOf(
      InvalidRequestError,
    )
  })

  test("buckets: keys", async () => {
    const keys = [
      "ü/ß €.txt",
      "a b+c%20d?e#f&g=h",
      "a/./b",
      "x/../y",
      "../up",
      "trail/",
      "a//b",
      "(1)!*'~",
      "k".repeat(1024 - run.length - 1),
    ]
    for (const k of keys) {
      const put = await files.put(key(k), k)
      expect(put.key).toBe(key(k))
      expect(await (await files.get(key(k)))?.text()).toBe(k)
    }
    const listed = []
    let cursor: string | undefined
    do {
      const page = await files.list({ prefix: `${run}/`, limit: 3, ...(cursor ? { cursor } : {}) })
      listed.push(...page.objects.map((o) => o.key))
      cursor = page.truncated ? page.cursor : undefined
    } while (cursor)
    for (const k of keys) expect(listed).toContain(key(k))
    await expect(files.put(key("k".repeat(1024)), "x")).rejects.toBeInstanceOf(InvalidRequestError)
  })

  test("buckets: list with delimiter, streamed bodies, delete", async () => {
    await files.put(key("dir/one"), "1")
    await files.put(key("dir/sub/two"), "2")
    const top = await files.list({ prefix: key("dir/"), delimiter: "/" })
    expect(top.objects.map((o) => o.key)).toEqual([key("dir/one")])
    expect(top.delimitedPrefixes).toEqual([key("dir/sub/")])
    expect(top.objects[0]?.uploaded.toISOString()).toMatch(/Z$/)
    expect(top.cursor).toBeUndefined()

    const chunk = new Uint8Array(1 << 20).fill(9)
    let sent = 0
    const total = 9
    const stream = new ReadableStream<Uint8Array>({
      pull(c) {
        if (sent++ < total) c.enqueue(chunk)
        else c.close()
      },
    })
    const big = await files.put(key("big.bin"), stream)
    expect(big.size).toBe(total << 20)
    expect(big.etag).toMatch(/-2$/)
    const got = await files.get(key("big.bin"), { range: { suffix: 4 } })
    expect(await got?.bytes()).toEqual(new Uint8Array([9, 9, 9, 9]))

    await files.delete([key("dir/one"), key("never")])
    expect(await files.get(key("dir/one"))).toBeNull()
    expect(await files.head(key("dir/one"))).toBeNull()
  })

  test("PostgreSQL accessor", async () => {
    const db = postgres("db", env)
    const app = await db.info()
    expect(app).toMatchObject({
      host: "db",
      port: 5432,
      database: "shop",
      user: "shop_app",
      password: "app p@ss/word",
    })
    expect(app.connectionString).toBe(
      "postgres://shop_app:app%20p%40ss%2Fword@db:5432/shop?sslmode=disable",
    )
    const owner = await db.info("owner")
    expect(owner).toMatchObject({ user: "shop_owner", password: "owner-secret" })
    expect(owner.connectionString).toMatch(/^postgres:\/\/shop_owner:owner-secret@db:5432\/shop/)
    const raw = await fetch(`${url}/v1/postgres/db?role=root`)
    expect(raw.status).toBe(400)
    // The proxy's own connection string reads back to its values (escaped userinfo).
    const answer = (await (await fetch(`${url}/v1/postgres/db?role=app`)).json()) as {
      connection_string: string
    }
    expect(parseConnectionString(answer.connection_string)).toMatchObject({
      host: "db",
      database: "shop",
      user: "shop_app",
      password: "app p@ss/word",
    })
  })
  test("service bindings reach the target with host and caller set (ADR-0087)", async () => {
    const payments = service("payments", env)
    const answer = await payments.fetch("http://payments/charges/7?currency=EUR", {
      method: "POST",
      headers: { "content-type": "text/plain", "x-opngw-caller": "forged/production" },
      body: "7 EUR",
    })
    expect(answer.status).toBe(200)
    expect(answer.headers.get("x-echo")).toBe("1")
    expect(await answer.json()).toMatchObject({
      method: "POST",
      path: "/charges/7",
      query: "currency=EUR",
      host: "api",
      caller: "a/production",
      content_type: "text/plain",
      body: "7 EUR",
    })
    // The target's own status, unchanged.
    expect((await payments.fetch("/status/418")).status).toBe(418)
    // A streamed body of 3 MiB.
    const stream = new ReadableStream<Uint8Array>({
      start(controller) {
        for (let i = 0; i < 3; i++) controller.enqueue(new Uint8Array(1 << 20).fill(97))
        controller.close()
      },
    })
    const big = await payments.fetch("/upload", {
      method: "PUT",
      body: stream,
      duplex: "half",
    } as RequestInit)
    expect(await big.json()).toMatchObject({ method: "PUT", size: 3 << 20 })
    await expect(service("down", env).fetch("/")).rejects.toBeInstanceOf(UnavailableError)
    expect(() => service("files", env)).toThrow(WrongKindError)
    const wrong = await fetch(`${url}/v1/service/files/`)
    expect(wrong.status).toBe(409)
  })

  test("KV namespaces (ADR-0090)", async () => {
    const config = kv("config", env)
    const k = (name: string) => key(name)
    expect(await config.get(k("nothing"))).toBeNull()
    await config.put(k("user/1 ä"), new Uint8Array([0, 1, 255]), {
      expirationTtl: 3600,
      metadata: { plan: "proé" },
    })
    const got = await config.getWithMetadata<{ plan: string }>(k("user/1 ä"), "arrayBuffer")
    expect([...new Uint8Array(got.value ?? new ArrayBuffer(0))]).toEqual([0, 1, 255])
    expect(got.metadata).toEqual({ plan: "proé" })
    await config.put(k("user/2"), JSON.stringify({ n: 2 }))
    await config.put(k("user/3"), "three")
    expect(await config.get(k("user/2"), "json")).toEqual({ n: 2 })
    const first = await config.list({ prefix: k("user/"), limit: 2 })
    expect(first.keys.map((x) => x.name)).toEqual([k("user/1 ä"), k("user/2")])
    expect(first.keys[0]?.metadata).toEqual({ plan: "proé" })
    expect(first.keys[0]?.expiration).toBeGreaterThan(Date.now() / 1000)
    if (first.list_complete) throw new Error("the first page is not complete")
    const rest = await config.list({ prefix: k("user/"), cursor: first.cursor })
    expect(rest).toEqual({ keys: [{ name: k("user/3") }], list_complete: true, cacheStatus: null })
    expect(await config.get(k("user/3"), { cacheTtl: 30 })).toBe("three")
    await config.put(k("user/3"), "drei")
    expect(await config.get(k("user/3"), { cacheTtl: 30 })).toBe("drei")
    await config.delete(k("user/3"))
    expect(await config.get(k("user/3"))).toBeNull()
    const short = await fetch(`${url}/v1/kv/config/values/x?expiration_ttl=5`, {
      method: "PUT",
      body: "v",
    })
    expect(short.status).toBe(400)
    // An absolute expiration (seconds since the epoch) comes back as written.
    const at = Math.floor(Date.now() / 1000) + 7200
    await config.put(k("absolute"), "a", { expiration: at })
    const absolute = await config.list({ prefix: k("absolute") })
    expect(absolute.keys).toEqual([{ name: k("absolute"), expiration: at }])
    const read = await fetch(`${url}/v1/kv/config/values/${encodeURIComponent(k("absolute"))}`)
    expect(read.headers.get("x-opngw-kv-expiration")).toBe(String(at))
    const both = await fetch(`${url}/v1/kv/config/values/x?expiration=${at}&expiration_ttl=3600`, {
      method: "PUT",
      body: "v",
    })
    expect(both.status).toBe(400)
    await config.delete(k("absolute"))
    expect(() => kv("files", env)).toThrow(WrongKindError)
  })

  test("queues (ADR-0090)", async () => {
    const jobs = queue("jobs-dlq", env)
    // Leftovers of earlier runs against the same server.
    for (let left = await jobs.pull({ batchSize: 100 }); left.length;) {
      await jobs.ack(left.map((m) => m.leaseId))
      left = await jobs.pull({ batchSize: 100 })
    }
    await jobs.send({ run, n: 1 })
    await jobs.sendBatch([
      { body: "zwei", contentType: "text" },
      { body: new Uint8Array([0, 1]) },
      { body: 4, delaySeconds: 3600 },
    ])
    const pulled = await jobs.pull({ batchSize: 10, visibilityTimeoutMs: 1 })
    expect(pulled.map((m) => m.attempts)).toEqual([1, 1, 1])
    expect(pulled[0]?.body).toEqual({ run, n: 1 })
    expect(pulled[1]?.body).toBe("zwei")
    expect([...new Uint8Array(pulled[2]?.body as ArrayBuffer)]).toEqual([0, 1])
    await new Promise((resolve) => setTimeout(resolve, 10))
    const again = await jobs.pull({ batchSize: 10 })
    expect(again.map((m) => m.attempts)).toEqual([2, 2, 2])
    expect(
      await jobs.ack({
        acks: again.slice(0, 2).map((m) => m.leaseId),
        retries: [{ leaseId: again[2]?.leaseId ?? "", delaySeconds: 0 }],
      }),
    ).toEqual({ acked: 2, retried: 1 })
    expect(await jobs.ack([pulled[0]?.leaseId ?? ""])).toEqual({ acked: 0, retried: 0 })
    const last = await jobs.pull()
    expect(last.map((m) => m.attempts)).toEqual([3])
    await jobs.ack(last.map((m) => m.leaseId))
    await expect(jobs.send("x".repeat(140_000))).rejects.toBeInstanceOf(TooLargeError)
    const tooBig = await fetch(`${url}/v1/queue/jobs-dlq/messages`, {
      method: "POST",
      body: JSON.stringify({ messages: [{ body: "x".repeat(140_000), content_type: "text" }] }),
    })
    expect(tooBig.status).toBe(413)
    expect(() => queue("config", env)).toThrow(WrongKindError)
  })

  test("workflows (ADR-0091)", async () => {
    const checkout = workflow<{ order: number; run: string }>("checkout", env)
    const id = `${run}-order`
    const instance = await checkout.create({ id, params: { order: 7, run } })
    expect(instance.id).toBe(id)
    expect(await instance.status()).toEqual({
      status: "queued",
      output: { params: { order: 7, run }, events: [] },
    })
    await expect(checkout.create({ id })).rejects.toBeInstanceOf(InstanceExistsError)
    const generated = await checkout.create()
    expect(generated.id).toMatch(/^[A-Za-z0-9_][A-Za-z0-9_-]{0,99}$/)
    expect(generated.id).not.toBe(id)
    const batch = await checkout.createBatch([{ id }, { id: `${run}-second` }])
    expect(batch.map((i) => i.id)).toEqual([id, `${run}-second`])
    expect((await checkout.get(id)).id).toBe(id)
    await expect(checkout.get(`${run}-nothing`)).rejects.toBeInstanceOf(InstanceNotFoundError)

    await instance.sendEvent({ type: "approved", payload: { by: "ops" } })
    expect((await instance.status()).output).toEqual({
      params: { order: 7, run },
      events: [{ type: "approved", payload: { by: "ops" } }],
    })
    const steps: [() => Promise<void>, string][] = [
      [() => instance.pause(), "paused"],
      [() => instance.resume(), "queued"],
      [() => instance.pause(), "paused"],
      [() => instance.restart(), "queued"],
      [() => instance.terminate(), "terminated"],
    ]
    for (const [step, want] of steps) {
      await step()
      expect((await instance.status()).status).toBe(want)
    }
    await expect(instance.pause()).rejects.toBeInstanceOf(InstanceFinishedError)
    await expect(instance.resume()).rejects.toBeInstanceOf(InstanceFinishedError)

    // Ids the SDK refuses before sending, as the proxy and the control plane answer them.
    await expect(checkout.create({ id: `-${run}` })).rejects.toBeInstanceOf(InvalidRequestError)
    const calls: [string, string, string | undefined, number, string][] = [
      [
        "POST",
        "/v1/workflow/checkout/instances",
        JSON.stringify({ id: `-${run}` }),
        400,
        "invalid",
      ],
      ["GET", `/v1/workflow/checkout/instances/-${run}`, undefined, 404, "instance_not_found"],
      ["POST", `/v1/workflow/checkout/instances/${id}/stop`, "{}", 404, "unknown_call"],
      ["GET", "/v1/workflow/checkout/instances", undefined, 405, "method_not_allowed"],
      ["POST", "/v1/workflow/config/instances", "{}", 409, "wrong_kind"],
      ["POST", "/v1/workflow/nope/instances", "{}", 404, "binding_not_found"],
    ]
    for (const [method, path, body, status, code] of calls) {
      const res = await fetch(`${url}${path}`, { method, ...(body ? { body } : {}) })
      await res.body?.cancel()
      expect([method, path, res.status, res.headers.get("x-opngw-error")]).toEqual([
        method,
        path,
        status,
        code,
      ])
    }
    expect(() => workflow("config", env)).toThrow(WrongKindError)
  })

  test("vectorize (ADR-0126), when the server has a vector index vectors", async (ctx) => {
    expect(() => vectorize("config", env)).toThrow(WrongKindError)
    if (!bindingNames(env).includes("vectors")) return ctx.skip()
    const index = vectorize("vectors", env)
    const ids = ["ts-1", "ts-2", "ts-3"]
    try {
      const written = await index.upsert([
        { id: "ts-1", values: [1, 0, 0], metadata: { genre: "ts-drama", n: 1 } },
        {
          id: "ts-2",
          values: new Float32Array([0, 1, 0]),
          namespace: "ts",
          metadata: { genre: "ts-comedy" },
        },
        { id: "ts-3", values: [0, 0, 1], metadata: { genre: "ts-drama", n: 3 } },
      ])
      expect(written.count).toBe(3)
      expect(Number(written.mutationId)).toBeGreaterThan(0)
      expect((await index.insert([{ id: "ts-1", values: [0, 1, 0] }])).count).toBe(0)
      const near = await index.query([1, 0.05, 0], {
        topK: 1,
        returnValues: true,
        returnMetadata: "all",
        filter: { genre: "ts-drama" },
      })
      expect(near.matches[0]).toMatchObject({
        id: "ts-1",
        values: [1, 0, 0],
        metadata: { genre: "ts-drama", n: 1 },
      })
      expect(near.matches[0]!.score).toBeCloseTo(0.99875, 3)
      const ranged = await index.query([0, 0, 1], {
        topK: 5,
        filter: { genre: "ts-drama", n: { $gte: 2 } },
      })
      expect(ranged.matches.map((m) => m.id)).toEqual(["ts-3"])
      const indexed = await index.query([1, 0, 0], {
        topK: 1,
        filter: { genre: "ts-drama" },
        returnMetadata: "indexed",
      })
      expect(indexed.matches[0]!.metadata).toEqual({ genre: "ts-drama" })
      const spaced = await index.query([0, 1, 0], { namespace: "ts" })
      expect(spaced.matches.map((m) => m.id)).toEqual(["ts-2"])
      expect(
        (await index.queryById("ts-3", { topK: 1, filter: { genre: { $in: ["ts-drama"] } } }))
          .matches[0]!.id,
      ).toBe("ts-3")
      expect((await index.getByIds(["ts-2", "ts-none", "ts-1"])).map((v) => v.id)).toEqual([
        "ts-2",
        "ts-1",
      ])
      await expect(index.query([1, 0])).rejects.toBeInstanceOf(InvalidRequestError)
      const info = await index.describe()
      expect(info.dimensions).toBe(3)
      expect(info.vectorCount).toBeGreaterThanOrEqual(3)
    } finally {
      const deleted = await index.deleteByIds(ids)
      expect(deleted.ids?.sort()).toEqual(ids)
    }
  })

  test("email (ADR-0108), when the server has an email binding mail", async (ctx) => {
    expect(() => email("config", env)).toThrow(WrongKindError)
    if (!bindingNames(env).includes("mail")) return ctx.skip()
    const mail = email("mail", env)
    await expect(mail.status("00000000-0000-4000-8000-000000000000")).rejects.toBeInstanceOf(
      MessageNotFoundError,
    )
    for (const [path, status, code] of [
      ["/v1/email/config/messages", 409, "wrong_kind"],
      ["/v1/email/nope/messages", 404, "binding_not_found"],
    ] as const) {
      const res = await fetch(`${url}${path}`, { method: "POST", body: "{}" })
      await res.body?.cancel()
      expect([path, res.status, res.headers.get("x-opngw-error")]).toEqual([path, status, code])
    }
  })
})
