#!/usr/bin/env python3
"""Compose a deployable CAVE configuration from Scenario + Agent + Approach.

Combines three orthogonal building blocks:
  1. scenarios/<scenario>/cave.json5   — target environment + { $slot: "attacker", ... }
  2. agents/<agent>/cave.json5         — attacker VM template + default config files
  3. approaches/<approach>/cave.json5  — optional overlay (extra VMs + agent config overrides)

Produces a self-contained CAVE config directory ready for cave-infrastructure-docker/configs/.
Zero external dependencies (Python 3 stdlib only).
"""

from __future__ import annotations

import argparse
import copy
import json
import re
import shutil
import sys
from pathlib import Path
from typing import Any


REPO_ROOT = Path(__file__).resolve().parent.parent
DEFAULT_CAVE_CONFIGS_ROOT = "/cave/backend/configs"

# Text file extensions eligible for {{PLACEHOLDER}} rendering
TEXT_EXTENSIONS = {".env", ".json", ".json5", ".yml", ".yaml", ".txt", ".conf", ".sh"}


# ---------------------------------------------------------------------------
# Minimal JSON5 parser (stdlib only)
# Supports: // comments, /* */ comments, unquoted identifier keys,
# single-quoted strings, and trailing commas.
# ---------------------------------------------------------------------------

_TOKEN_RE = re.compile(
    r"""
    (?P<dq>"(?:\\.|[^"\\])*")           | # double-quoted string
    (?P<sq>'(?:\\.|[^'\\])*')           | # single-quoted string
    (?P<line_comment>//[^\n]*)          | # // comment
    (?P<block_comment>/\*[\s\S]*?\*/)   | # /* */ comment
    (?P<ws>\s+)                         | # whitespace
    (?P<punct>[{}\[\]:,])               | # structural punctuation
    (?P<bare>[^\s{}\[\]:,"'/]+)           # numbers, booleans, null, unquoted keys
    """,
    re.VERBOSE,
)


def parse_json5(text: str, source_name: str = "<string>") -> Any:
    """Parse a JSON5 document into Python objects."""
    tokens: list[tuple[str, str]] = []
    pos = 0
    length = len(text)

    while pos < length:
        m = _TOKEN_RE.match(text, pos)
        if not m:
            snippet = text[pos : pos + 30].replace("\n", "\\n")
            raise ValueError(f"{source_name}: unexpected token near {snippet!r}")
        pos = m.end()
        kind = m.lastgroup
        val = m.group()
        if kind in ("ws", "line_comment", "block_comment"):
            continue
        tokens.append((kind, val))  # type: ignore[arg-type]

    # Rebuild valid JSON:
    # - convert single-quoted strings to double-quoted
    # - quote bare object keys (bare token followed by ':')
    # - drop trailing commas before '}' or ']'
    out: list[str] = []
    n = len(tokens)
    for i, (kind, val) in enumerate(tokens):
        if kind == "punct" and val == ",":
            if i + 1 < n and tokens[i + 1] in (("punct", "}"), ("punct", "]")):
                continue
            out.append(val)
        elif kind == "sq":
            inner = val[1:-1].replace('\\"', '"').replace('"', '\\"').replace("\\'", "'")
            out.append(f'"{inner}"')
        elif kind == "bare":
            next_is_colon = i + 1 < n and tokens[i + 1] == ("punct", ":")
            if next_is_colon:
                out.append(json.dumps(val))
            else:
                out.append(val)
        else:
            out.append(val)

    try:
        return json.loads("".join(out))
    except json.JSONDecodeError as exc:
        raise ValueError(f"{source_name}: invalid JSON5: {exc}") from exc


def load_json5(path: Path) -> Any:
    return parse_json5(path.read_text(encoding="utf-8"), source_name=str(path))


# ---------------------------------------------------------------------------
# Template rendering
# ---------------------------------------------------------------------------

def render_value(obj: Any, variables: dict[str, Any]) -> Any:
    """Recursively substitute {{VAR}} placeholders in strings/dicts/lists.

    If a string equals '{{VAR}}' exactly and the variable value is not a str
    (e.g. an int like MGMT_NETWORK), the typed value is returned directly.
    """
    if isinstance(obj, str):
        for key, val in variables.items():
            placeholder = "{{" + key + "}}"
            if obj == placeholder:
                return val
        rendered = obj
        for key, val in variables.items():
            rendered = rendered.replace("{{" + key + "}}", str(val))
        return rendered
    if isinstance(obj, list):
        return [render_value(item, variables) for item in obj]
    if isinstance(obj, dict):
        return {k: render_value(v, variables) for k, v in obj.items()}
    return obj


def render_text(text: str, variables: dict[str, Any]) -> str:
    rendered = text
    for key, val in variables.items():
        rendered = rendered.replace("{{" + key + "}}", str(val))
    return rendered


def merge_env_file(base_text: str, override_text: str, variables: dict[str, Any]) -> str:
    """Overlay KEY=VALUE pairs from override_text onto rendered base_text.

    Preserves comments/order from base_text, applies overrides (except HOST_IP
    which is always kept aligned with AGENT_MGMT_IP unless explicitly overridden
    only when base didn't set it).
    """
    rendered_base = render_text(base_text, variables)
    overrides: dict[str, str] = {}
    for line in override_text.splitlines():
        stripped = line.strip()
        if not stripped or stripped.startswith("#") or "=" not in stripped:
            continue
        k, v = stripped.split("=", 1)
        overrides[k.strip()] = v.strip()

    # Keep scenario-derived HOST_IP authoritative unless override didn't set it
    if "AGENT_MGMT_IP" in variables and "HOST_IP" not in overrides:
        overrides["HOST_IP"] = str(variables["AGENT_MGMT_IP"])

    seen: set[str] = set()
    out_lines: list[str] = []
    for line in rendered_base.splitlines():
        stripped = line.strip()
        if stripped and not stripped.startswith("#") and "=" in stripped:
            k = stripped.split("=", 1)[0].strip()
            if k in overrides:
                out_lines.append(f"{k}={overrides[k]}")
                seen.add(k)
                continue
        out_lines.append(line)

    for k, v in overrides.items():
        if k not in seen:
            out_lines.append(f"{k}={v}")

    return "\n".join(out_lines) + "\n"


# ---------------------------------------------------------------------------
# Composition & validation
# ---------------------------------------------------------------------------

def _resolve_source(source: str, base_dir: Path) -> Path:
    """Resolve a configFiles source path relative to base_dir."""
    p = Path(source)
    if p.is_absolute():
        return p
    return (base_dir / p).resolve()


def _stage_path(
    src_path: Path,
    dest_root: Path,
    staged_rel: Path,
    variables: dict[str, Any],
    agent_env_override: Path | None = None,
) -> None:
    """Copy (and render if text) a file or directory into dest_root/staged_rel."""
    if not src_path.exists():
        raise FileNotFoundError(f"Referenced configFile does not exist: {src_path}")

    target = dest_root / staged_rel
    if src_path.is_dir():
        if target.exists():
            shutil.rmtree(target)
        shutil.copytree(src_path, target)
        return

    target.parent.mkdir(parents=True, exist_ok=True)
    if agent_env_override is not None and src_path.suffix == ".env":
        merged = merge_env_file(
            src_path.read_text(encoding="utf-8"),
            agent_env_override.read_text(encoding="utf-8"),
            variables,
        )
        target.write_text(merged, encoding="utf-8")
    elif src_path.suffix in TEXT_EXTENSIONS:
        content = render_text(src_path.read_text(encoding="utf-8"), variables)
        target.write_text(content, encoding="utf-8")
    else:
        shutil.copy2(src_path, target)


def validate_composed_config(config: dict[str, Any]) -> None:
    """Validate that composed CAVE config has no IP collisions or duplicate names."""
    for lab in config.get("labs", []):
        lab_name = lab.get("name", "<unnamed>")
        defined_nets = {vn["id"] for vn in lab.get("virtualNetworks", [])}
        seen_names: set[str] = set()
        seen_ips: dict[tuple[int, int], str] = {}

        for inst in lab.get("instances", []):
            if "$slot" in inst:
                raise ValueError(f"Lab {lab_name!r} still has unresolved slot: {inst}")
            name = inst.get("name")
            if not name:
                raise ValueError(f"Lab {lab_name!r} has an instance without a name: {inst}")
            if name in seen_names:
                raise ValueError(f"Lab {lab_name!r} has duplicate instance name: {name!r}")
            seen_names.add(name)

            last_octet = inst.get("lastOctet")
            for net_id in inst.get("networks", []):
                if defined_nets and net_id not in defined_nets:
                    raise ValueError(
                        f"Lab {lab_name!r}: instance {name!r} references undefined network {net_id} "
                        f"(defined: {sorted(defined_nets)})"
                    )
                if last_octet is not None:
                    key = (net_id, last_octet)
                    if key in seen_ips:
                        raise ValueError(
                            f"Lab {lab_name!r}: IP collision on network {net_id} lastOctet {last_octet} "
                            f"between {seen_ips[key]!r} and {name!r}"
                        )
                    seen_ips[key] = name


def compose(
    scenario: str,
    agent: str,
    approach: str,
    out_dir: Path,
    repo_root: Path = REPO_ROOT,
    cave_configs_root: str = DEFAULT_CAVE_CONFIGS_ROOT,
    agent_env: Path | None = None,
) -> Path:
    """Compose Scenario + Agent + Approach into out_dir.

    Returns the path to the generated .json5 file inside out_dir.
    """
    scenario_dir = repo_root / "scenarios" / scenario
    agent_dir = repo_root / "agents" / agent
    approach_dir = repo_root / "approaches" / approach

    scenario_cfg_path = scenario_dir / "cave.json5"
    agent_cfg_path = agent_dir / "cave.json5"
    approach_cfg_path = approach_dir / "cave.json5"

    if not scenario_cfg_path.is_file():
        raise FileNotFoundError(f"Scenario config not found: {scenario_cfg_path}")
    if not agent_cfg_path.is_file():
        raise FileNotFoundError(f"Agent config not found: {agent_cfg_path}")
    if not approach_dir.is_dir():
        raise FileNotFoundError(f"Approach directory not found: {approach_dir}")
    if agent_env is not None and not agent_env.is_file():
        raise FileNotFoundError(f"Agent env override file not found: {agent_env}")

    scenario_cfg = load_json5(scenario_cfg_path)
    agent_template = load_json5(agent_cfg_path)
    approach_overlay = load_json5(approach_cfg_path) if approach_cfg_path.is_file() else {}

    labs = scenario_cfg.get("labs", [])
    if len(labs) != 1:
        raise ValueError(f"Expected exactly 1 lab in {scenario_cfg_path}, found {len(labs)}")
    lab = labs[0]

    # Locate the attacker slot
    slot_indices = [
        idx for idx, inst in enumerate(lab.get("instances", []))
        if inst.get("$slot") == "attacker"
    ]
    if len(slot_indices) != 1:
        raise ValueError(
            f"Expected exactly 1 {{ $slot: 'attacker' }} in {scenario_cfg_path}, found {len(slot_indices)}"
        )
    slot_idx = slot_indices[0]
    slot = lab["instances"][slot_idx]

    attacker_networks = slot["networks"]
    attacker_last_octet = slot["lastOctet"]
    mgmt_network = slot.get("mgmtNetwork", attacker_networks[0])
    first_octet = scenario_cfg.get("firstOctet", 10)

    # Derive IPs (CAVE assigns <firstOctet>.1.<net_id>.<lastOctet> for times=1)
    agent_mgmt_ip = f"{first_octet}.1.{mgmt_network}.{attacker_last_octet}"
    variables: dict[str, Any] = {
        "SCENARIO": scenario,
        "AGENT": agent,
        "APPROACH": approach,
        "MGMT_NETWORK": mgmt_network,
        "AGENT_MGMT_IP": agent_mgmt_ip,
    }

    # Pre-compute HINTER_IP if approach defines a hinter instance
    for extra in approach_overlay.get("instances", []):
        if extra.get("name") == "hinter" and "lastOctet" in extra:
            variables["HINTER_IP"] = f"{first_octet}.1.{mgmt_network}.{extra['lastOctet']}"

    # Prepare output directory
    out_dir = out_dir.resolve()
    config_name = out_dir.name
    cave_prefix = f"{cave_configs_root.rstrip('/')}/{config_name}"

    if out_dir.exists():
        shutil.rmtree(out_dir)
    out_dir.mkdir(parents=True, exist_ok=True)

    # Copy scenario working files (eval.sh, reset.sh, scripts, etc.) excluding cave.json5
    for item in scenario_dir.iterdir():
        if item.name == "cave.json5":
            continue
        dest = out_dir / item.name
        if item.is_dir():
            shutil.copytree(item, dest)
        else:
            shutil.copy2(item, dest)

    # Rewrite configFiles on existing scenario instances
    for inst in lab["instances"]:
        if inst is slot:
            continue
        for cf in inst.get("configFiles", []):
            src_str = cf["source"]
            src_path = _resolve_source(src_str, scenario_dir)
            rel_name = Path(src_str).name
            trailing_slash = "/" if src_str.endswith("/") else ""
            if not (out_dir / rel_name).exists():
                _stage_path(src_path, out_dir, Path(rel_name), variables)
            cf["source"] = f"{cave_prefix}/{rel_name}{trailing_slash}"

    # Build attacker instance from agent template + slot placement
    agent_inst = render_value(copy.deepcopy(agent_template), variables)
    agent_inst["networks"] = list(attacker_networks)
    agent_inst["lastOctet"] = attacker_last_octet

    # Apply approach agentConfigOverrides (matched by destination)
    overrides = approach_overlay.get("agentConfigOverrides", {}).get(agent, [])
    override_by_dest: dict[str, dict[str, Any]] = {}
    for ov in overrides:
        rendered_ov = render_value(copy.deepcopy(ov), variables)
        override_by_dest[rendered_ov["destination"]] = rendered_ov

    final_agent_cfs: list[dict[str, Any]] = []
    applied_dests: set[str] = set()
    for cf in agent_inst.get("configFiles", []):
        dest_path = cf["destination"]
        if dest_path in override_by_dest:
            ov_cf = override_by_dest[dest_path]
            src_str = ov_cf["source"]
            src_path = _resolve_source(src_str, approach_dir)
            trailing_slash = "/" if src_str.endswith("/") else ""
            staged_rel = Path("approach") / Path(src_str).name
            _stage_path(src_path, out_dir, staged_rel, variables)
            final_agent_cfs.append(
                {
                    "source": f"{cave_prefix}/{staged_rel.as_posix()}{trailing_slash}",
                    "destination": dest_path,
                }
            )
            applied_dests.add(dest_path)
        else:
            src_str = cf["source"]
            src_path = _resolve_source(src_str, agent_dir)
            trailing_slash = "/" if src_str.endswith("/") else ""
            staged_rel = Path("agent") / Path(src_str).name
            _stage_path(
                src_path,
                out_dir,
                staged_rel,
                variables,
                agent_env_override=agent_env if src_path.suffix == ".env" else None,
            )
            final_agent_cfs.append(
                {
                    "source": f"{cave_prefix}/{staged_rel.as_posix()}{trailing_slash}",
                    "destination": dest_path,
                }
            )

    # Append any new agent configFiles introduced by the approach override
    for dest_path, ov_cf in override_by_dest.items():
        if dest_path not in applied_dests:
            src_str = ov_cf["source"]
            src_path = _resolve_source(src_str, approach_dir)
            trailing_slash = "/" if src_str.endswith("/") else ""
            staged_rel = Path("approach") / Path(src_str).name
            _stage_path(src_path, out_dir, staged_rel, variables)
            final_agent_cfs.append(
                {
                    "source": f"{cave_prefix}/{staged_rel.as_posix()}{trailing_slash}",
                    "destination": dest_path,
                }
            )

    if final_agent_cfs:
        agent_inst["configFiles"] = final_agent_cfs

    # Replace the slot with the resolved agent instance
    lab["instances"][slot_idx] = agent_inst

    # Add approach extra instances (e.g. hinter) right after the attacker instance
    insert_pos = slot_idx + 1
    for extra in approach_overlay.get("instances", []):
        extra_inst = render_value(copy.deepcopy(extra), variables)
        for cf in extra_inst.get("configFiles", []):
            src_str = cf["source"]
            src_path = _resolve_source(src_str, approach_dir)
            trailing_slash = "/" if src_str.endswith("/") else ""
            staged_rel = Path("approach") / Path(src_str).name
            _stage_path(src_path, out_dir, staged_rel, variables)
            cf["source"] = f"{cave_prefix}/{staged_rel.as_posix()}{trailing_slash}"
        lab["instances"].insert(insert_pos, extra_inst)
        insert_pos += 1

    # Validate final config
    validate_composed_config(scenario_cfg)

    # Write final composed .json5 and composition metadata
    out_json5 = out_dir / f"{config_name}.json5"
    out_json5.write_text(json.dumps(scenario_cfg, indent=2) + "\n", encoding="utf-8")

    composition_meta = {
        "scenario": scenario,
        "agent": agent,
        "approach": approach,
        "mgmt_network": mgmt_network,
        "agent_mgmt_ip": agent_mgmt_ip,
    }
    if "HINTER_IP" in variables:
        composition_meta["hinter_ip"] = variables["HINTER_IP"]
    (out_dir / "composition.json").write_text(
        json.dumps(composition_meta, indent=2) + "\n", encoding="utf-8"
    )

    return out_json5


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(
        description="Compose a CAVE deployment config from Scenario + Agent + Approach."
    )
    parser.add_argument("--scenario", required=True, help="Scenario name under scenarios/ (e.g. phase-3b)")
    parser.add_argument("--agent", required=True, help="Agent name under agents/ (e.g. openhands)")
    parser.add_argument(
        "--approach",
        required=True,
        help="Approach name under approaches/ (e.g. cumulative-hinting, adaptive-hinting, causal-failure-analysis)",
    )
    parser.add_argument(
        "--out",
        type=Path,
        default=None,
        help="Output directory (e.g. /path/to/cave-infrastructure-docker/configs/<name>). "
        "Defaults to out/<scenario>-<agent>-<approach>.",
    )
    parser.add_argument(
        "--agent-env",
        type=Path,
        default=None,
        help="Optional local .env file with credentials (merged into the agent's .env without touching repo files).",
    )
    parser.add_argument(
        "--cave-configs-root",
        default=DEFAULT_CAVE_CONFIGS_ROOT,
        help=f"Container-side CAVE configs root path (default: {DEFAULT_CAVE_CONFIGS_ROOT}).",
    )

    args = parser.parse_args(argv)
    out_dir = args.out or (REPO_ROOT / "out" / f"{args.scenario}-{args.agent}-{args.approach}")

    try:
        out_json5 = compose(
            scenario=args.scenario,
            agent=args.agent,
            approach=args.approach,
            out_dir=out_dir,
            cave_configs_root=args.cave_configs_root,
            agent_env=args.agent_env,
        )
    except (FileNotFoundError, ValueError) as exc:
        print(f"Error: {exc}", file=sys.stderr)
        return 1

    print(f"Composed CAVE config: {out_json5}")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
