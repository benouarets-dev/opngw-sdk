/**
 * Service bindings (opngw ADR-0087): `env.<name>.fetch(request)` calls another application's
 * component of the same tenant without a public route, like a Workers service binding. The
 * request goes through the bindings proxy (`/v1/service/{name}/{path}`) and over the gateways to
 * a ready instance of the target, which sees `host: <component>` and `x-opngw-caller:
 * <application id>/<environment>`; its answer comes back unchanged.
 */

/** Sends a request to the target: the path with its query, and the request's init. */
export type ServiceSender = (pathAndQuery: string, init: RequestInit) => Promise<Response>

export class ServiceBinding {
  readonly kind = "service" as const
  readonly name: string
  private readonly send: ServiceSender

  constructor(name: string, send: ServiceSender) {
    this.name = name
    this.send = send
  }

  /**
   * Sends a request to the bound component, as `fetch` does. Only the path and query of the URL
   * count (`"/charges"`, `"http://payments/charges"` and a `Request` for any host are the same);
   * method, headers and body are passed on, redirects come back as they are. Throws
   * `BindingNotFoundError`, `WrongKindError` or `UnavailableError` (no ready instance of the
   * target within 30 s) for failures of the binding; the target's own answers, errors included,
   * are returned.
   */
  async fetch(input: RequestInfo | URL, init?: RequestInit): Promise<Response> {
    const request =
      input instanceof Request && init === undefined
        ? input
        : new Request(
            input instanceof Request ? input : new URL(String(input), `http://${this.name}`),
            init,
          )
    const url = new URL(request.url)
    const hasBody = request.body !== null && request.method !== "GET" && request.method !== "HEAD"
    return this.send(url.pathname + url.search, {
      method: request.method,
      headers: request.headers,
      redirect: "manual",
      signal: request.signal,
      ...(hasBody ? { body: request.body, duplex: "half" } : {}),
    })
  }
}
