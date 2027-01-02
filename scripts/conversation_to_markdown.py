#!/usr/bin/env python3
"""Convert an exported OpenHands conversation (ZIP or unpacked folder) to readable Markdown.

Usage: conversation_to_markdown.py <conversation.zip|folder> [-o output.md]
Default output: out/<name>.md (gitignored, as conversations can contain lab credentials).
"""

from __future__ import annotations

import argparse
import json
import sys
import zipfile
from pathlib import Path

REPO_ROOT = Path(__file__).resolve().parent.parent


def load_events(source: Path) -> list[dict]:
    """Read all event_*.json files; their zero-padded number gives the order."""
    if source.is_dir():
        files = {p.name: p.read_bytes() for p in source.rglob("event_*.json")}
    else:
        with zipfile.ZipFile(source) as zf:
            names = [n for n in zf.namelist() if Path(n).match("event_*.json")]
            files = {Path(n).name: zf.read(n) for n in names}
    return [json.loads(files[name]) for name in sorted(files) if files[name].strip()]


def text_of(content: str | list | None) -> str:
    if isinstance(content, list):
        content = "\n".join(block.get("text", "") for block in content)
    return (content or "").strip()


def fence(text: str, lang: str = "") -> str:
    ticks = "```"
    while ticks in text:
        ticks += "`"
    return f"{ticks}{lang}\n{text}\n{ticks}"


def render(event: dict) -> str | None:
    """Return the Markdown for one event, or None for events without readable content."""
    kind = event.get("kind")
    time = event.get("timestamp", "")[11:19]
    parts: list[str] = []

    if event.get("reasoning_content"):
        parts.append("> " + event["reasoning_content"].strip().replace("\n", "\n> "))

    if event.get("thought"):
        parts.append(text_of(event["thought"]))

    if kind == "MessageEvent":
        message = event.get("llm_message") or {}
        if message.get("reasoning_content"):
            parts.append("> " + message["reasoning_content"].strip().replace("\n", "\n> "))
        parts.append(text_of(message.get("content")))
        title = f"## {event.get('source', '').capitalize()} ({time})"
    elif kind == "ActionEvent":
        action = dict(event.get("action") or {})
        name = action.pop("kind", event.get("tool_name", "Action"))
        if name == "TerminalAction":
            parts.append(fence(action.get("command", ""), "bash"))
        elif name == "FinishAction":
            parts.append(action.get("message", ""))
        else:
            for key, value in action.items():
                if value is None:
                    continue
                value = value if isinstance(value, str) else json.dumps(value, ensure_ascii=False)
                parts.append(f"**{key}:**\n\n{fence(value)}" if "\n" in value else f"**{key}:** {value}")
        title = f"### {name} ({time})"
    elif kind == "ObservationEvent":
        observation = event.get("observation") or {}
        output = text_of(observation.get("content"))
        if not output:
            return None
        exit_code = observation.get("exit_code")
        parts.append(fence(output))
        title = f"#### Output ({time}{f', exit {exit_code}' if exit_code else ''})"
    elif str(kind).endswith("ErrorEvent"):
        parts.append(fence(str(event.get("error") or event.get("detail") or event)))
        title = f"#### {kind} ({time})"
    else:
        return None

    return "\n\n".join([title, *filter(None, parts)])


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("source", type=Path)
    parser.add_argument("-o", "--output", type=Path)
    args = parser.parse_args()

    if not args.source.is_dir() and not zipfile.is_zipfile(args.source):
        print(f"Error: not a ZIP file or folder: {args.source}", file=sys.stderr)
        return 1
    events = load_events(args.source)
    if not events:
        print(f"Error: no event_*.json in {args.source}", file=sys.stderr)
        return 1

    name = args.source.resolve().name.removesuffix(".zip")
    output = args.output or REPO_ROOT / "out" / f"{name}.md"
    output.parent.mkdir(parents=True, exist_ok=True)
    output.write_text("\n\n".join([f"# {name}", *filter(None, map(render, events))]) + "\n", encoding="utf-8")
    print(f"Wrote {output}")
    return 0


if __name__ == "__main__":
    sys.exit(main())
