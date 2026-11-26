"""Fills `<<< File.kt#name` lines in the pages with code taken from the compiled snippet tests.

`<<< File.kt#some test name` gives the body of the test function with that name.
`<<< File.kt#decl:Name` gives the whole declaration called Name.

Every example on the site is therefore code that compiles and, for a test body, code that passed.
"""
import pathlib
import re
import textwrap

ROOT = pathlib.Path(__file__).resolve().parents[2]
SNIPPETS = ROOT / "examples" / "src" / "test" / "kotlin" / "docs"
DIRECTIVE = re.compile(r"^<<< (?P<file>[\w.]+)#(?P<name>.+?)[ \t]*$", re.M)
DECLARATION = r"^(?P<indent>[ \t]*)(?:(?:private|internal|public|data|sealed|value|fun|abstract|open|enum|override|inline|infix|operator)\s+|@[\w.]+(?:\([^)\n]*\))?\s+|context\([^\n]*\)\s+)*(?:class|interface|object|fun|val|var|typealias)\s+(?:<[^>\n]*>\s*)?(?:[\w.<>?, ]+\.)?`?%s`?(?![\w`])"
CONTINUES = ("." , "?:", "?.", ")", "}", "else", "&&", "||", "+", "->", ":")


def closing(source: str, opening: int) -> int:
    depth = 0
    for index in range(opening, len(source)):
        if source[index] == "{":
            depth += 1
        elif source[index] == "}":
            depth -= 1
            if depth == 0:
                return index
    raise ValueError("unbalanced braces")


def test_body(source: str, name: str) -> str:
    start = source.find("fun `%s`(" % name)
    if start < 0:
        raise LookupError(name)
    opening = source.index("{", source.index(")", start))
    return textwrap.dedent(source[opening + 1:closing(source, opening)].strip("\n")).strip("\n")


def declaration(source: str, name: str) -> str:
    match = re.search(DECLARATION % re.escape(name), source, re.M)
    if match is None:
        raise LookupError(name)
    indent = len(match.group("indent").expandtabs(4))
    lines = source[match.start():].split("\n")
    taken, braces, parens = [], 0, 0
    for number, line in enumerate(lines):
        taken.append(line)
        braces += line.count("{") - line.count("}")
        parens += line.count("(") - line.count(")")
        following = lines[number + 1] if number + 1 < len(lines) else ""
        deeper = len(following) - len(following.lstrip()) > indent and following.strip() != ""
        prefix = line.strip().startswith(("context(", "@")) and not any(word in line for word in (" fun ", " class ", " val "))
        if braces <= 0 and parens <= 0 and not deeper and not prefix and not following.strip().startswith(CONTINUES):
            break
    text = textwrap.dedent("\n".join(taken)).strip("\n")
    return re.sub(r"^private ", "", text)


def render(match: re.Match, page: str) -> str:
    path = SNIPPETS / match.group("file")
    name = match.group("name")
    try:
        source = path.read_text()
        code = declaration(source, name[len("decl:"):]) if name.startswith("decl:") else test_body(source, name)
    except (OSError, LookupError, ValueError) as problem:
        raise SystemExit("%s: no snippet '%s' in %s (%r)" % (page, name, path.name, problem))
    return "```kotlin\n%s\n```" % code


def on_page_markdown(markdown: str, page, **_):
    return DIRECTIVE.sub(lambda match: render(match, page.file.src_path), markdown)
