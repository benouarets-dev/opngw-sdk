// Type-checked only (not a test file, never run): src/workers.ts imports `cloudflare:workers`,
// which loads only in workerd. Checks that a Durable Object class written against
// @opngw/sdk/workers compiles and that stubs typed with it expose its RPC methods.
import type { DurableObjectNamespace } from "../src/durable-objects.js"
import { DurableObject, RpcTarget, WorkerEntrypoint } from "../src/workers.js"

interface ChatEnv {
  rooms: DurableObjectNamespace<ChatRoom>
}

export class ChatRoom extends DurableObject<ChatEnv> {
  constructor(ctx: ConstructorParameters<typeof DurableObject>[0], env: ChatEnv) {
    super(ctx, env)
    ctx.storage.sql.exec("CREATE TABLE IF NOT EXISTS messages (text TEXT NOT NULL)")
  }

  post(text: string): number {
    this.ctx.storage.sql.exec("INSERT INTO messages (text) VALUES (?)", text)
    const { n } = this.ctx.storage.sql
      .exec<{ n: number }>("SELECT count(*) AS n FROM messages")
      .one()
    return n
  }

  override async fetch(request: Request): Promise<Response> {
    const pair = new WebSocketPair()
    this.ctx.acceptWebSocket(pair[1], [new URL(request.url).pathname])
    if ((await this.ctx.storage.getAlarm()) === null)
      await this.ctx.storage.setAlarm(Date.now() + 60_000)
    return new Response(null, { status: 101, webSocket: pair[0] } as ResponseInit)
  }

  override webSocketMessage(_ws: WebSocket, message: string | ArrayBuffer): void {
    for (const ws of this.ctx.getWebSockets()) ws.send(message)
  }

  override alarm(): void {
    this.ctx.storage.sql.exec("DELETE FROM messages")
  }
}

declare const WebSocketPair: new () => [WebSocket, WebSocket]

export class Api extends WorkerEntrypoint<ChatEnv> {
  async post(room: string, text: string): Promise<number> {
    return this.env.rooms.getByName(room).post(text)
  }
}

export class Counter extends RpcTarget {
  n = 0
}
