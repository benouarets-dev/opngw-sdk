const BOUNDS: [number, number][] = [
  [0, 59],
  [0, 23],
  [1, 31],
  [1, 12],
  [0, 7],
]

function field(text: string, lo: number, hi: number, expression: string): Set<number> {
  const out = new Set<number>()
  for (const part of text.split(",")) {
    const [range = "", stepText] = part.split("/")
    const bad = () => new Error(`cron ${JSON.stringify(expression)}: bad field ${part}`)
    const step = stepText === undefined ? 1 : Number(stepText)
    let start: number
    let end: number
    if (range === "*") {
      start = lo
      end = hi
    } else if (range.includes("-")) {
      const [a, b] = range.split("-")
      start = Number(a)
      end = Number(b)
    } else {
      start = Number(range)
      end = stepText === undefined ? start : hi
    }
    if (![step, start, end].every((n) => Number.isInteger(n)) || step < 1) throw bad()
    if (start > end || start < lo || end > hi) throw bad()
    for (let v = start; v <= end; v += step) out.add(v)
  }
  return out
}

/**
 * A cron expression as opngw evaluates it (opngw ADR-0087): five fields (minute hour
 * day-of-month month day-of-week) with `*`, numbers, lists, ranges and steps; day of week 0 and 7
 * are Sunday; when both day fields are restricted, either matches; in UTC.
 */
export class Cron {
  private readonly sets: Set<number>[]
  private readonly domRestricted: boolean
  private readonly dowRestricted: boolean

  constructor(readonly expression: string) {
    const fields = expression.trim().split(/\s+/)
    if (fields.length !== 5) throw new Error(`cron ${JSON.stringify(expression)}: five fields`)
    this.sets = fields.map((f, i) => field(f, BOUNDS[i]![0], BOUNDS[i]![1], expression))
    if (this.sets[4]!.has(7)) this.sets[4]!.add(0)
    this.domRestricted = fields[2] !== "*"
    this.dowRestricted = fields[4] !== "*"
  }

  private day(t: Date): boolean {
    const dom = this.sets[2]!.has(t.getUTCDate())
    const dow = this.sets[4]!.has(t.getUTCDay())
    return this.domRestricted && this.dowRestricted ? dom || dow : dom && dow
  }

  /** Whether the minute of `t` (UTC) is a fire. */
  matches(t: Date): boolean {
    return (
      this.sets[0]!.has(t.getUTCMinutes()) &&
      this.sets[1]!.has(t.getUTCHours()) &&
      this.sets[3]!.has(t.getUTCMonth() + 1) &&
      this.day(t)
    )
  }

  /** The first fire after `after`, within five years. */
  next(after: Date): Date | undefined {
    const m = new Date(Math.floor(after.getTime() / 60_000) * 60_000 + 60_000)
    const end = m.getTime() + 5 * 366 * 86_400_000
    while (m.getTime() < end) {
      if (!this.sets[3]!.has(m.getUTCMonth() + 1)) {
        m.setUTCMonth(m.getUTCMonth() + 1, 1)
        m.setUTCHours(0, 0, 0, 0)
      } else if (!this.day(m)) {
        m.setUTCDate(m.getUTCDate() + 1)
        m.setUTCHours(0, 0, 0, 0)
      } else if (!this.sets[1]!.has(m.getUTCHours())) {
        m.setUTCHours(m.getUTCHours() + 1, 0, 0, 0)
      } else if (this.sets[0]!.has(m.getUTCMinutes())) {
        return m
      } else {
        m.setTime(m.getTime() + 60_000)
      }
    }
    return undefined
  }
}
