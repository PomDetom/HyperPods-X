"""Validate the repository's Agent Notes layout, metadata, and local links."""

from datetime import date
from pathlib import Path
import re
import sys
from urllib.parse import unquote


CLASSES = {"feature", "bug-fix", "simplification", "architecture", "process", "testing"}
LIFECYCLES = {"proposed", "implemented", "rejected", "archived"}
NOTE_NAME = re.compile(r"(\d{4}-\d{2}-\d{2})-[a-z0-9]+(?:-[a-z0-9]+)*\.md")
LINK = re.compile(r"\]\(\s*(<[^<>\n]+>|[^)\s]+)(?:[ \t]+[\"'][^\n]*?[\"'])?\s*\)")
SCHEME = re.compile(r"[a-zA-Z][a-zA-Z0-9+.-]*:")
FENCE = re.compile(r"^ {0,3}(`{3,}|~{3,})[^\n]*\n.*?^ {0,3}\1[ \t]*(?:\n|$)", re.MULTILINE | re.DOTALL)


def valid_date(value: str) -> bool:
    try:
        date.fromisoformat(value)
    except ValueError:
        return False
    return True


def link_errors(path: Path, prose: str, repository_root: Path) -> list[str]:
    errors = []
    for match in LINK.finditer(prose):
        target = match.group(1).strip("<>")
        if SCHEME.match(target) or target.startswith(("#", "//")):
            continue
        relative = Path(unquote(target.split("#", 1)[0]))
        destination = (path.parent / relative).resolve()
        if relative.is_absolute() or not destination.is_relative_to(repository_root):
            errors.append(f"Link must use a repository-relative target: {target}")
        elif not destination.exists():
            errors.append(f"Link target does not exist: {target}")
    return errors


def note_errors(relative: Path, markdown: str, prose: str) -> list[str]:
    if len(relative.parts) != 3:
        return ["Expected <lifecycle>/<class>/YYYY-MM-DD-<slug>.md"]
    lifecycle, classification, filename = relative.parts
    if lifecycle not in LIFECYCLES or classification not in CLASSES:
        return [f"Unknown lifecycle or class: {lifecycle}/{classification}"]
    match = NOTE_NAME.fullmatch(filename)
    if match is None or not valid_date(match.group(1)):
        return ["Expected a valid date and lowercase slug in the filename"]

    lines = markdown.splitlines()
    if len(lines) < 3 or re.fullmatch(r"# Agent Note: \S.*", lines[0]) is None or lines[1]:
        return ["Expected '# Agent Note: <title>', a blank line, and a Status line"]

    implemented = lifecycle in {"implemented", "archived"}
    status = "implemented" if implemented else lifecycle
    status_pattern = r"Status: rejected (?:—|-) \S.*" if status == "rejected" else f"Status: {status}"
    errors = []
    if re.fullmatch(status_pattern, lines[2]) is None:
        errors.append(f"Status does not match {lifecycle} lifecycle")

    headings = set(re.findall(r"^## (.+)$", prose, re.MULTILINE))
    required = ("Problem", "Decision", "Alternatives considered", "Consequences") if implemented else (
        "Problem", "Proposal", "Alternatives considered", "Acceptance criteria"
    )
    errors.extend(f"Missing section: {heading}" for heading in required if heading not in headings)
    if implemented and headings.intersection({"Proposal", "Acceptance criteria"}):
        errors.append("Implemented notes must record the decision and its consequences")
    if lifecycle == "archived":
        archived = re.search(r"^Archived: (\d{4}-\d{2}-\d{2})$", prose, re.MULTILINE)
        if archived is None or not valid_date(archived.group(1)):
            errors.append("Archived notes must include 'Archived: YYYY-MM-DD'")
    return errors


def validate_notes(repository_root: Path) -> list[str]:
    repository_root = repository_root.resolve()
    notes_root = repository_root / ".agents" / "notes"
    if not (notes_root / "README.md").is_file():
        return ["Missing .agents/notes/README.md"]

    errors = []
    for path in sorted(notes_root.rglob("*.md")):
        relative = path.relative_to(notes_root)
        try:
            markdown = path.read_text(encoding="utf-8-sig")
        except (OSError, UnicodeError) as error:
            errors.append(f"{path.relative_to(repository_root).as_posix()}: {error}")
            continue
        prose = FENCE.sub("", markdown)
        issues = link_errors(path, prose, repository_root)
        if relative.as_posix() not in {"README.md", "AGENTS.md"}:
            issues.extend(note_errors(relative, markdown, prose))
        errors.extend(f"{path.relative_to(repository_root).as_posix()}: {issue}" for issue in issues)
    return errors


if __name__ == "__main__":
    errors = validate_notes(Path(__file__).resolve().parents[1])
    if errors:
        print("\n".join(errors), file=sys.stderr)
        raise SystemExit(1)
    print("Agent Notes validation passed.")
