// The runtime module `cloudflare:workers` of workerd, wrangler and Cloudflare, for compiling
// src/workers.ts only: that module gives its exports types of its own, so this declaration is
// not needed by (and not shipped to) applications.
declare module "cloudflare:workers" {
  export const DurableObject: unknown
  export const RpcTarget: unknown
  export const WorkerEntrypoint: unknown
}
