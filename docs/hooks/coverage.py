"""Checks that every public name of effect-core is used in at least one documentation snippet.

Run it from the repository root: python docs/hooks/coverage.py
It exits with status 1 and lists the names that no snippet uses.
"""
import pathlib
import re
import sys

ROOT = pathlib.Path(__file__).resolve().parents[2]
CORE = ROOT / "effect-core" / "src" / "main" / "kotlin"
SNIPPETS = ROOT / "examples" / "src" / "test" / "kotlin" / "docs"
ALLOWED = ROOT / "docs" / "hooks" / "coverage-allowed.txt"

TYPE = re.compile(r"^\s*public\s+(?:(?:data|sealed|value|fun|abstract|open|enum|annotation)\s+)*(?:class|interface|object)\s+(\w+)", re.M)
FUNCTION = re.compile(r"^\s*public\s+(?:(?:inline|infix|operator|override|tailrec)\s+)*fun\s+(?:<[^>]*>\s*)?(?:[\w.<>?, *]+\.)?`?(\w+)`?\s*\(", re.M)
PROPERTY = re.compile(r"^\s*public\s+(?:override\s+)?va[lr]\s+(?:<[^>]*>\s*)?(?:[\w.<>?, *]+\.)?(\w+)\s*[:=]", re.M)
INTERNAL = re.compile(r"@InternalEffectApi\s+public\s+(?:\w+\s+)*(?:class|interface|object|fun)\s+(?:<[^>]*>\s*)?(\w+)")


def public_names() -> dict:
    found = {}
    for path in sorted(CORE.rglob("*.kt")):
        source = path.read_text()
        hidden = set(INTERNAL.findall(source))
        for pattern in (TYPE, FUNCTION, PROPERTY):
            for name in pattern.findall(source):
                if name not in hidden:
                    found.setdefault(name, path.name)
    return found


def main() -> int:
    used = set(re.findall(r"\w+", "\n".join(path.read_text() for path in sorted(SNIPPETS.rglob("*.kt")))))
    allowed = {line.split("#")[0].strip() for line in ALLOWED.read_text().splitlines()} if ALLOWED.exists() else set()
    names = public_names()
    missing = sorted((source, name) for name, source in names.items() if name not in used and name not in allowed)
    for source, name in missing:
        print("%s: %s" % (source, name))
    print("%d public names in effect-core, %d without an example" % (len(names), len(missing)))
    return 1 if missing else 0


if __name__ == "__main__":
    sys.exit(main())
