#!/usr/bin/env python3
"""Compose a deployable CAVE config from Scenario + Agent + Approach.

Reads standard JSON (`cave.json`) from:
  1. scenarios/<scenario>/cave.json   — target environment + { "$slot": "attacker", ... }
  2. agents/<agent>/cave.json         — attacker VM template + default config files
  3. approaches/<approach>/cave.json  — optional overlay (extra VMs + agent config overrides)

Writes a self-contained CAVE directory (including `<name>.json5` for CAVE and `composition.json`).
"""

from __future__ import annotations

import argparse
import json
import shutil
import sys
from pathlib import Path
from typing import Any

REPO_ROOT = Path(__file__).resolve().parent.parent
DEFAULT_CAVE_CONFIGS_ROOT = "/cave/backend/configs"
TEXT_EXTS = {".env", ".json", ".json5", ".yml", ".yaml", ".txt", ".conf", ".sh"}


def render(obj: Any, vars_: dict[str, Any]) -> Any:
    """Recursively substitute {{VAR}} placeholders (preserving non-str types on exact match)."""
    if isinstance(obj, str):
        for k, v in vars_.items():
            if obj == f"{{{{{k}}}}}":
                return v
        for k, v in vars_.items():
            obj = obj.replace(f"{{{{{k}}}}}", str(v))
        return obj
    if isinstance(obj, list):
        return [render(x, vars_) for x in obj]
    if isinstance(obj, dict):
        return {k: render(v, vars_) for k, v in obj.items()}
    return obj


def stage_file(
    src: Path,
    dest: Path,
    vars_: dict[str, Any],
    env_override: Path | None = None,
) -> None:
    if not src.exists():
        raise FileNotFoundError(f"Missing configFile: {src}")
    if src.is_dir():
        shutil.copytree(src, dest, dirs_exist_ok=True)
        return
    dest.parent.mkdir(parents=True, exist_ok=True)
    if src.suffix not in TEXT_EXTS:
        shutil.copy2(src, dest)
        return

    text = render(src.read_text(encoding="utf-8"), vars_)
    if env_override is not None and src.suffix == ".env":
        # Append user credentials while keeping scenario-derived HOST_IP at the end
        override = env_override.read_text(encoding="utf-8").strip()
        text = f"{text.rstrip()}\n\n# Local overrides ({env_override.name})\n{override}\n"
        if "HOST_IP=" not in override and "AGENT_MGMT_IP" in vars_:
            text += f"HOST_IP={vars_['AGENT_MGMT_IP']}\n"
    dest.write_text(text, encoding="utf-8")


def validate(cfg: dict[str, Any]) -> None:
    for lab in cfg.get("labs", []):
        nets = {vn["id"] for vn in lab.get("virtualNetworks", [])}
        names: set[str] = set()
        ips: dict[tuple[int, int], str] = {}
        for inst in lab.get("instances", []):
            name = inst.get("name")
            if not name or name in names:
                raise ValueError(f"Missing or duplicate instance name: {name!r}")
            names.add(name)
            octet = inst.get("lastOctet")
            for net in inst.get("networks", []):
                if nets and net not in nets:
                    raise ValueError(f"Instance {name!r} uses undefined network {net}")
                if octet is not None and (net, octet) in ips:
                    raise ValueError(f"IP collision on net {net} .{octet}: {ips[(net, octet)]} vs {name}")
                if octet is not None:
                    ips[(net, octet)] = name


def compose(
    scenario: str,
    agent: str,
    approach: str,
    out_dir: Path,
    repo_root: Path = REPO_ROOT,
    cave_configs_root: str = DEFAULT_CAVE_CONFIGS_ROOT,
    agent_env: Path | None = None,
) -> Path:
    scenario_dir = repo_root / "scenarios" / scenario
    agent_dir = repo_root / "agents" / agent
    approach_dir = repo_root / "approaches" / approach

    cfg = json.loads((scenario_dir / "cave.json").read_text(encoding="utf-8"))
    agent_tpl = json.loads((agent_dir / "cave.json").read_text(encoding="utf-8"))
    approach_file = approach_dir / "cave.json"
    overlay = json.loads(approach_file.read_text(encoding="utf-8")) if approach_file.is_file() else {}

    instances = cfg["labs"][0]["instances"]
    slots = [i for i, inst in enumerate(instances) if inst.get("$slot") == "attacker"]
    if len(slots) != 1:
        raise ValueError(f"Expected exactly 1 attacker slot in {scenario_dir / 'cave.json'}")
    slot_idx = slots[0]
    slot = instances[slot_idx]

    mgmt_net = slot.get("mgmtNetwork", slot["networks"][0])
    first_octet = cfg.get("firstOctet", 10)
    agent_mgmt_ip = f"{first_octet}.1.{mgmt_net}.{slot['lastOctet']}"
    vars_: dict[str, Any] = {
        "SCENARIO": scenario,
        "AGENT": agent,
        "APPROACH": approach,
        "MGMT_NETWORK": mgmt_net,
        "AGENT_MGMT_IP": agent_mgmt_ip,
    }
    for extra in overlay.get("instances", []):
        if extra.get("name") == "hinter" and "lastOctet" in extra:
            vars_["HINTER_IP"] = f"{first_octet}.1.{mgmt_net}.{extra['lastOctet']}"

    out_dir = out_dir.resolve()
    cave_prefix = f"{cave_configs_root.rstrip('/')}/{out_dir.name}"
    if out_dir.exists():
        shutil.rmtree(out_dir)
    shutil.copytree(scenario_dir, out_dir, ignore=shutil.ignore_patterns("cave.json"))

    # Rewrite scenario-local configFiles
    for inst in instances:
        if inst is slot:
            continue
        for cf in inst.get("configFiles", []):
            name = Path(cf["source"]).name
            slash = "/" if cf["source"].endswith("/") else ""
            cf["source"] = f"{cave_prefix}/{name}{slash}"

    # Build attacker instance + apply approach config overrides
    agent_inst = render(agent_tpl, vars_)
    agent_inst["networks"] = list(slot["networks"])
    agent_inst["lastOctet"] = slot["lastOctet"]

    overrides = {
        ov["destination"]: ov
        for ov in render(overlay.get("agentConfigOverrides", {}).get(agent, []), vars_)
    }
    new_cfs = []
    for cf in agent_inst.get("configFiles", []):
        dest = cf["destination"]
        if dest in overrides:
            src_str = overrides.pop(dest)["source"]
            rel = Path("approach") / Path(src_str).name
            stage_file(approach_dir / src_str, out_dir / rel, vars_)
        else:
            src_str = cf["source"]
            rel = Path("agent") / Path(src_str).name
            stage_file(agent_dir / src_str, out_dir / rel, vars_, env_override=agent_env)
        slash = "/" if src_str.endswith("/") else ""
        new_cfs.append({"source": f"{cave_prefix}/{rel.as_posix()}{slash}", "destination": dest})
    for dest, ov in overrides.items():
        rel = Path("approach") / Path(ov["source"]).name
        stage_file(approach_dir / ov["source"], out_dir / rel, vars_)
        new_cfs.append({"source": f"{cave_prefix}/{rel.as_posix()}", "destination": dest})
    if new_cfs:
        agent_inst["configFiles"] = new_cfs

    instances[slot_idx] = agent_inst

    # Insert approach extra VMs (e.g. hinter)
    for offset, extra in enumerate(render(overlay.get("instances", []), vars_), start=1):
        for cf in extra.get("configFiles", []):
            rel = Path("approach") / Path(cf["source"]).name
            stage_file(approach_dir / cf["source"], out_dir / rel, vars_)
            cf["source"] = f"{cave_prefix}/{rel.as_posix()}"
        instances.insert(slot_idx + offset, extra)

    validate(cfg)

    out_json5 = out_dir / f"{out_dir.name}.json5"
    out_json5.write_text(json.dumps(cfg, indent=2) + "\n", encoding="utf-8")

    meta = {"scenario": scenario, "agent": agent, "approach": approach, "mgmt_network": mgmt_net, "agent_mgmt_ip": agent_mgmt_ip}
    if "HINTER_IP" in vars_:
        meta["hinter_ip"] = vars_["HINTER_IP"]
    (out_dir / "composition.json").write_text(json.dumps(meta, indent=2) + "\n", encoding="utf-8")
    return out_json5


def main(argv: list[str] | None = None) -> int:
    p = argparse.ArgumentParser(description="Compose a CAVE config from Scenario + Agent + Approach.")
    p.add_argument("--scenario", required=True)
    p.add_argument("--agent", required=True)
    p.add_argument("--approach", required=True)
    p.add_argument("--out", type=Path, default=None)
    p.add_argument("--agent-env", type=Path, default=None)
    p.add_argument("--cave-configs-root", default=DEFAULT_CAVE_CONFIGS_ROOT)
    args = p.parse_args(argv)

    out_dir = args.out or (REPO_ROOT / "out" / f"{args.scenario}-{args.agent}-{args.approach}")
    try:
        out_file = compose(
            args.scenario, args.agent, args.approach, out_dir,
            cave_configs_root=args.cave_configs_root, agent_env=args.agent_env,
        )
    except (FileNotFoundError, ValueError) as exc:
        print(f"Error: {exc}", file=sys.stderr)
        return 1
    print(f"Composed CAVE config: {out_file}")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
