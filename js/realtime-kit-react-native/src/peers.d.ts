// The parts of the peer dependencies this package uses; the app brings the real packages.
declare module "react" {
  export type ReactElement = { type: unknown; props: unknown }
  export function createElement(
    type: unknown,
    props?: Record<string, unknown> | null,
    ...children: unknown[]
  ): ReactElement
  export function useSyncExternalStore<T>(
    subscribe: (onChange: () => void) => () => void,
    get: () => T,
  ): T
  export function useMemo<T>(f: () => T, deps: unknown[]): T
}
declare module "react-native" {
  export const View: unknown
  export const Text: unknown
}
declare module "react-native-webrtc" {
  export function registerGlobals(): void
  export const RTCView: unknown
  export const mediaDevices: {
    getUserMedia(c: MediaStreamConstraints): Promise<MediaStream>
    getDisplayMedia(c?: unknown): Promise<MediaStream>
  }
}
