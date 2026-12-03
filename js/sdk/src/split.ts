/**
 * Splits SQL text into statements at top-level semicolons, respecting quotes ('…', "…", `…`,
 * […]), comments and PostgreSQL dollar quotes. Empty statements and pure comments are dropped.
 * `CREATE TRIGGER … BEGIN …; END` bodies are not recognized: send those as one statement.
 */
export function splitStatements(text: string): string[] {
  const out: string[] = []
  let start = 0
  let i = 0
  let meaningful = false
  const push = (end: number) => {
    const stmt = text.slice(start, end).trim()
    if (meaningful && stmt) out.push(stmt)
    meaningful = false
  }
  while (i < text.length) {
    const c = text[i]!
    const next = text[i + 1]
    if (c === "-" && next === "-") {
      const nl = text.indexOf("\n", i)
      i = nl === -1 ? text.length : nl + 1
      continue
    }
    if (c === "/" && next === "*") {
      const end = text.indexOf("*/", i + 2)
      i = end === -1 ? text.length : end + 2
      continue
    }
    if (c === "'" || c === '"' || c === "`" || c === "[") {
      const close = c === "[" ? "]" : c
      let j = i + 1
      while (j < text.length) {
        if (text[j] === close) {
          if (close !== "]" && text[j + 1] === close) {
            j += 2
            continue
          }
          break
        }
        j++
      }
      meaningful = true
      i = j + 1
      continue
    }
    if (c === "$") {
      const m = /^\$([A-Za-z_][A-Za-z0-9_]*)?\$/.exec(text.slice(i))
      if (m) {
        const tag = m[0]
        const end = text.indexOf(tag, i + tag.length)
        meaningful = true
        i = end === -1 ? text.length : end + tag.length
        continue
      }
    }
    if (c === ";") {
      push(i)
      start = i + 1
      i++
      continue
    }
    if (!/\s/.test(c)) meaningful = true
    i++
  }
  push(text.length)
  return out
}
