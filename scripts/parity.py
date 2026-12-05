#!/usr/bin/env python3
"""Checks parity.toml: every feature of the SDKs exists in every language (opngw-sdk's rule).

For each feature the manifest names, per language (ts, go, py, rs, cs, java), the file and the symbols that
implement it, or a gap. The check fails when

- a feature does not name every language,
- a named symbol is not found in its file (a light parser per language: Python's ast, regular
  expressions for TypeScript, Go, Rust, C# and Java),
- a public name of a language's API is in no feature and not in that language's ignore list
  (so a new export needs a manifest entry, and with it the other languages),
- a feature has a tracked gap, when --strict is given (the release runs strict).

Gaps marked with a `known` reason the manifest lists under [known] are reported and pass. `na`
marks what cannot exist in a language (isolate-only code in Go, Python or Rust), with a reason.

    uv run --no-project --python '>=3.11' scripts/parity.py [--strict] [--list]

--list prints every public name per language with the feature that covers it.
"""

from __future__ import annotations

import ast
import re
import sys
import tomllib
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
LANGS = ("ts", "go", "py", "rs", "cs", "java")


def read(path: str) -> str:
    return (ROOT / path).read_text(encoding="utf-8")


# --- symbol lookup per language ---------------------------------------------------------------


def ts_has(text: str, symbol: str) -> bool:
    owner, _, member = symbol.partition(".")
    decl = rf"(?:export\s+)?(?:declare\s+)?(?:abstract\s+)?(?:class|interface|type|function|async\s+function|const|let|enum)\s+{re.escape(owner)}\b"
    found = re.search(decl, text)
    if not found:
        return False
    if not member:
        return True
    rest = text[found.end() :]
    modifiers = r"(?:(?:public|private|protected|static|async|readonly|get|set|override|abstract)\s+)*"
    member_re = rf"^\s*{modifiers}\*?{re.escape(member)}\s*[?]?\s*[(<:=]"
    return re.search(member_re, rest, re.M) is not None


def go_has(text: str, symbol: str) -> bool:
    owner, _, member = symbol.partition(".")
    if not member:
        patterns = [
            rf"^func {owner}\b",
            rf"^type {owner}\b",
            rf"^(?:var|const) {owner}\b",
            rf"^\t{owner}\b[^\n]*=",  # inside var ( … ) / const ( … )
            rf"^\t{owner}\s*$",  # iota constants
        ]
        return any(re.search(p, text, re.M) for p in patterns)
    if not re.search(rf"^type {owner}\b", text, re.M):
        return False
    method = rf"^func \(\w+ \*?{owner}(?:\[[^\]]*\])?\) {member}\b"
    field = rf"^\t{member}\b"
    return bool(re.search(method, text, re.M) or re.search(field, text, re.M))


def py_has(text: str, symbol: str) -> bool:
    tree = ast.parse(text)
    owner, _, member = symbol.partition(".")
    for node in tree.body:
        names: list[str] = []
        if isinstance(node, (ast.FunctionDef, ast.AsyncFunctionDef, ast.ClassDef)):
            names = [node.name]
        elif isinstance(node, ast.Assign):
            names = [t.id for t in node.targets if isinstance(t, ast.Name)]
        elif isinstance(node, ast.AnnAssign) and isinstance(node.target, ast.Name):
            names = [node.target.id]
        if owner not in names:
            continue
        if not member:
            return True
        if not isinstance(node, ast.ClassDef):
            return False
        for item in node.body:
            if isinstance(item, (ast.FunctionDef, ast.AsyncFunctionDef)) and item.name == member:
                return True
            if isinstance(item, ast.AnnAssign) and isinstance(item.target, ast.Name):
                if item.target.id == member:
                    return True
        return False
    return False


def rs_has(text: str, symbol: str) -> bool:
    owner, _, member = symbol.partition(".")
    decl = rf"\b(?:struct|enum|trait|type|fn|const|static|mod)\s+{re.escape(owner)}\b|macro_rules!\s+{re.escape(owner)}\b"
    if not re.search(decl, text):
        return False
    if not member:
        return True
    patterns = [
        rf"\bfn\s+{re.escape(member)}\b",  # method
        rf"^\s*pub\s+{re.escape(member)}\s*:",  # field
        rf"^\s*{re.escape(member)}\s*[,({{]",  # enum variant
        rf"^\s*type\s+{re.escape(member)}\b",  # associated type
    ]
    return any(re.search(p, text, re.M) for p in patterns)


# C# and Java (opngw ADR-0132): a symbol is `Type` or `Type.Member`; the member is looked for
# after the type's declaration (as for TypeScript): a method, property, field or constant, an enum
# constant, or a component of a record's primary constructor.

CS_MODIFIERS = r"(?:(?:public|internal|protected|private|static|async|override|virtual|abstract|sealed|readonly|required|new|const|partial|unsafe|extern|volatile|implicit|explicit|operator)\s+)*"
JAVA_MODIFIERS = r"(?:(?:public|protected|private|static|final|abstract|default|synchronized|native|sealed|non-sealed|strictfp|transient|volatile)\s+|@\w+(?:\([^)]*\))?\s+)*"


def _record_components(text: str, start: int) -> str:
    """The parameter list of a record declared at `start`, or "" for none."""
    open_paren = text.find("(", start)
    brace = text.find("{", start)
    semi = text.find(";", start)
    ends = [i for i in (brace, semi) if i != -1]
    if open_paren == -1 or (ends and open_paren > min(ends)):
        return ""
    depth = 0
    for i in range(open_paren, len(text)):
        if text[i] == "(":
            depth += 1
        elif text[i] == ")":
            depth -= 1
            if depth == 0:
                return text[open_paren + 1 : i]
    return ""


def _typed_has(text: str, symbol: str, kinds: str, modifiers: str) -> bool:
    owner, _, member = symbol.partition(".")
    decl = re.search(rf"\b(?:{kinds})\s+{re.escape(owner)}\b", text)
    if not decl:
        return False
    if not member:
        return True
    rest = text[decl.start() :]
    if decl.group(0).startswith("record") and re.search(
        rf"\b{re.escape(member)}\s*(?:[,)=]|$)", _record_components(text, decl.end()), re.M
    ):
        return True
    m = re.escape(member)
    patterns = [
        # method, property, field, constant: `<modifiers> <type> Member(` / `{` / `=` / `;` / `=>`
        rf"^\s*{modifiers}(?:<[^>\n]*>\s+)?[\w<>\[\]?,.\s]*?\b{m}\s*(?:<[^>\n]*>)?\s*(?:\(|\{{|=>|=|;)",
        # enum constant
        rf"^\s*{m}\s*(?:\([^)\n]*\))?\s*(?:=\s*[^,\n]+)?\s*[,;]?\s*(?://.*)?$",
    ]
    return any(re.search(p, rest, re.M) for p in patterns)


def cs_has(text: str, symbol: str) -> bool:
    return _typed_has(text, symbol, r"class|record\s+struct|record\s+class|record|struct|interface|enum|delegate\s+[\w<>?\[\], .]+?", CS_MODIFIERS)


def java_has(text: str, symbol: str) -> bool:
    return _typed_has(text, symbol, r"class|record|interface|enum|@interface", JAVA_MODIFIERS)


HAS = {"ts": ts_has, "go": go_has, "py": py_has, "rs": rs_has, "cs": cs_has, "java": java_has}


# --- public names per language ------------------------------------------------------------------


def ts_public() -> set[str]:
    names: set[str] = set()
    for path in (
        "js/sdk/src/index.ts",
        "js/sdk/src/testing/index.ts",
        "js/sdk/src/workers.ts",
        "js/sdk/src/dev/index.ts",
    ):
        text = read(path)
        for block in re.findall(r"export\s*\{([^}]*)\}", text):
            for item in block.split(","):
                item = item.strip()
                if item and not item.startswith("type "):
                    names.add(item.split(" as ")[-1].strip())
        names.update(re.findall(r"^export (?:async )?(?:function|const|class) (\w+)", text, re.M))
    return names


def go_public() -> set[str]:
    names: set[str] = set()
    for path in sorted(ROOT.glob("*.go")):
        if path.name.endswith("_test.go"):
            continue
        text = path.read_text(encoding="utf-8")
        names.update(re.findall(r"^func ([A-Z]\w*)", text, re.M))
        names.update(re.findall(r"^type ([A-Z]\w*)", text, re.M))
        names.update(re.findall(r"^\t(Err[A-Z]\w*)\s*=", text, re.M))
    return names


def py_public() -> set[str]:
    tree = ast.parse(read("python/src/opngw/__init__.py"))
    for node in tree.body:
        if isinstance(node, ast.Assign) and any(
            isinstance(t, ast.Name) and t.id == "__all__" for t in node.targets
        ):
            return {e.value for e in node.value.elts if isinstance(e, ast.Constant)}  # type: ignore[attr-defined]
    return set()


def rs_public() -> set[str]:
    names: set[str] = set()
    for path in sorted((ROOT / "rust/src").glob("*.rs")):
        text = path.read_text(encoding="utf-8")
        text = text.split("#[cfg(test)]")[0]
        names.update(
            re.findall(r"^pub (?:async )?(?:fn|struct|enum|trait|type|const) (\w+)", text, re.M)
        )
        names.update(re.findall(r"#\[macro_export\]\s*macro_rules!\s+(\w+)", text))
    return names


def cs_public() -> set[str]:
    """Public top-level types of the .NET packages (file-scoped namespaces: top level is column 0)."""
    names: set[str] = set()
    for path in sorted((ROOT / "dotnet/src").rglob("*.cs")):
        if {"obj", "bin"} & set(path.relative_to(ROOT).parts):
            continue
        text = path.read_text(encoding="utf-8")
        names.update(
            re.findall(
                r"^public\s+(?:(?:static|sealed|abstract|partial|readonly|ref|unsafe)\s+)*"
                r"(?:class|record\s+struct|record\s+class|record|struct|interface|enum|delegate\s+[\w<>?\[\], .]+?)\s+(\w+)",
                text,
                re.M,
            )
        )
    return names


def java_public() -> set[str]:
    """Public top-level types of the Java modules' exported packages (not `internal`)."""
    names: set[str] = set()
    for path in sorted(ROOT.glob("java/*/src/main/java/**/*.java")):
        if "internal" in path.parts or path.name in ("module-info.java", "package-info.java"):
            continue
        text = path.read_text(encoding="utf-8")
        names.update(
            re.findall(
                r"^public\s+(?:(?:final|abstract|sealed|non-sealed|static|strictfp)\s+)*"
                r"(?:class|record|interface|enum|@interface)\s+(\w+)",
                text,
                re.M,
            )
        )
    return names


PUBLIC = {
    "ts": ts_public,
    "go": go_public,
    "py": py_public,
    "rs": rs_public,
    "cs": cs_public,
    "java": java_public,
}


def main() -> int:
    strict = "--strict" in sys.argv and "--lenient" not in sys.argv
    listing = "--list" in sys.argv
    manifest = tomllib.loads(read("parity.toml"))
    known = manifest.get("known", {})
    features = manifest.get("features", {})
    errors: list[str] = []
    tracked: list[str] = []
    accepted: list[str] = []
    covered: dict[str, dict[str, str]] = {lang: {} for lang in LANGS}

    for name, feature in features.items():
        for lang in LANGS:
            entry = feature.get(lang)
            if entry is None:
                hint = ""
                if lang in ("cs", "java"):
                    reason = "dotnet-in-progress" if lang == "cs" else "java-in-progress"
                    if reason in known:
                        hint = f' (while ADR-0132 builds it: {lang} = {{ gap = "…", known = "{reason}" }})'
                errors.append(f"{name}: no entry for {lang}{hint}")
                continue
            if "gap" in entry:
                reason = entry.get("known")
                if reason:
                    if reason not in known:
                        errors.append(f"{name}/{lang}: known gap {reason!r} is not listed in [known]")
                    accepted.append(f"{name}/{lang}: {reason} — {entry['gap']}")
                else:
                    tracked.append(f"{name}/{lang}: {entry['gap']}")
            if "na" in entry:
                continue
            files = entry.get("files") or ([entry["file"]] if "file" in entry else [])
            symbols = entry.get("symbols", [])
            if "gap" not in entry and (not files or not symbols):
                errors.append(f"{name}/{lang}: names no file and symbols (or gap/na)")
            texts = []
            for f in files:
                if not (ROOT / f).exists():
                    errors.append(f"{name}/{lang}: {f} does not exist")
                else:
                    texts.append(read(f))
            text = "\n".join(texts)
            for symbol in symbols:
                if texts and not HAS[lang](text, symbol):
                    errors.append(f"{name}/{lang}: {symbol} not found in {', '.join(files)}")
                covered[lang].setdefault(symbol.split(".")[0], name)

    for lang in LANGS:
        ignore = manifest.get("coverage", {}).get(lang, {}).get("ignore", {})
        public = PUBLIC[lang]()
        for stale in sorted(set(ignore) - public):
            errors.append(f"coverage/{lang}: ignored name {stale} is not public")
        for item in sorted(public):
            where = covered[lang].get(item) or (f"ignored: {ignore[item]}" if item in ignore else None)
            if listing:
                print(f"{lang} {item}: {where or '-'}")
            if where is None:
                errors.append(f"coverage/{lang}: {item} is public but in no feature of parity.toml")

    print(f"parity: {len(features)} features in {len(LANGS)} languages")
    for line in accepted:
        print(f"  known gap   {line}")
    for line in tracked:
        print(f"  TRACKED GAP {line}")
    if strict and tracked:
        errors.append(f"{len(tracked)} tracked gaps (--strict): close them before a release")
    if errors:
        print("\n".join(f"  error: {e}" for e in errors), file=sys.stderr)
        return 1
    return 0


if __name__ == "__main__":
    sys.exit(main())
