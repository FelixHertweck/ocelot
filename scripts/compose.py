#!/usr/bin/env python3
"""Compose a deployable CAVE config from Scenario + Agent + Approach.

Combines three layers into a self-contained CAVE config directory:
  1. scenarios/<scenario>/       (cave.json + scenario files, copied verbatim)
     + scenarios/shared/          (copied verbatim into shared/;
                                   windows/setup.ps1 runs first on every Windows VM)
  2. agents/<agent>/             (cave.json + agent files, rendered)
  3. approaches/<approach>/      (optional layer: cave.json + files/ overlay, rendered)
"""

from __future__ import annotations

import argparse
import hashlib
import json
import re
import shutil
import sys
import tempfile
from pathlib import Path

REPO_ROOT = Path(__file__).resolve().parent.parent
DEFAULT_CAVE_CONFIGS_ROOT = "/cave/backend/configs"
DOCS_MCP_PORT = 6280
TEXT_EXTS = {".env", ".json", ".json5", ".yml", ".yaml", ".txt", ".conf", ".sh"}


def replace_vars(text: str, vars_: dict[str, object]) -> str:
    # Substitute typed integer placeholder first ("{{MGMT_NETWORK}}" -> 1)
    if "MGMT_NETWORK" in vars_:
        text = text.replace('"{{MGMT_NETWORK}}"', str(vars_["MGMT_NETWORK"]))
    for key, val in vars_.items():
        text = text.replace(f"{{{{{key}}}}}", str(val))
    return text


def copy_layer(
    src_dir: Path,
    out_dir: Path,
    vars_: dict[str, object] | None = None,
    warn_overwrite: bool = False,
    agent_env: Path | None = None,
) -> None:
    """Copy files from src_dir into out_dir, optionally rendering {{VAR}} placeholders."""
    if not src_dir.is_dir():
        return
    for src in src_dir.rglob("*"):
        rel = src.relative_to(src_dir)
        if rel == Path("cave.json") or src.is_dir():
            continue
        dest = out_dir / rel
        if warn_overwrite and dest.exists():
            print(f"Warning: {src} overwrites existing {rel}", file=sys.stderr)
        dest.parent.mkdir(parents=True, exist_ok=True)
        if vars_ is not None and src.suffix in TEXT_EXTS:
            text = replace_vars(src.read_text(encoding="utf-8"), vars_)
            if agent_env is not None and src.suffix == ".env":
                text = text.rstrip() + "\n\n" + replace_vars(agent_env.read_text(encoding="utf-8"), vars_).strip() + "\n"
            if src.suffix == ".env":
                values = dict(re.findall(r"^(\w+)=(.*)$", text, re.MULTILINE))  # the last assignment wins
                unset = [key for key, value in values.items() if re.search(r"<[\w-]+>", value)]
                if unset:
                    print(f"Warning: {rel} still has placeholders: {', '.join(unset)}", file=sys.stderr)
            dest.write_text(text, encoding="utf-8")
        else:
            shutil.copy2(src, dest)


def add_docs_db(docs_db: Path, stage_dir: Path, agent_inst: dict, vars_: dict[str, object]) -> None:
    """Ship the docs database to the agent VM and register docs-mcp-server with the agent."""
    mcp_file = stage_dir / "mcp-servers.json"
    if not mcp_file.is_file():
        raise ValueError("--docs-db needs an agent with an mcp-servers.json")
    mcp = json.loads(mcp_file.read_text(encoding="utf-8"))
    mcp["mcpServers"]["docs"] = {"url": f"http://{vars_['AGENT_MGMT_IP']}:{DOCS_MCP_PORT}/mcp"}
    mcp_file.write_text(json.dumps(mcp, indent=2) + "\n", encoding="utf-8")

    shutil.copy2(docs_db, stage_dir / "docs.db")
    agent_inst["configFiles"].append(
        {"source": f"{vars_['CONFIG_DIR']}/docs.db", "destination": "/home/ubuntu/docs.db"}
    )


def compose(
    scenario: str,
    agent: str,
    approach: str | None,
    out_dir: Path,
    repo_root: Path = REPO_ROOT,
    cave_configs_root: str = DEFAULT_CAVE_CONFIGS_ROOT,
    agent_env: Path | None = None,
    docs_db: Path | None = None,
) -> Path:
    scenario_dir = repo_root / "scenarios" / scenario
    agent_dir = repo_root / "agents" / agent
    approach_dir = repo_root / "approaches" / approach if approach else None

    for label, path in (("Scenario", scenario_dir), ("Agent", agent_dir), ("Approach", approach_dir)):
        if path is not None and not path.is_dir():
            raise FileNotFoundError(f"{label} not found: {path}")
    if agent_env is not None and not agent_env.is_file():
        raise FileNotFoundError(f"Agent env file not found: {agent_env}")
    if docs_db is not None and not docs_db.is_file():
        raise FileNotFoundError(f"Docs database not found: {docs_db}")

    out_dir = out_dir.resolve()
    if out_dir.exists() and any(out_dir.iterdir()) and not (out_dir / "composition.json").is_file():
        raise ValueError(
            f"Refusing to overwrite non-composed directory (no composition.json): {out_dir}"
        )

    cfg = json.loads((scenario_dir / "cave.json").read_text(encoding="utf-8"))
    instances = cfg["labs"][0]["instances"]
    slots = [i for i, inst in enumerate(instances) if inst.get("$slot") == "attacker"]
    if len(slots) != 1:
        raise ValueError(f"Expected exactly 1 attacker slot in {scenario_dir / 'cave.json'}")
    slot_idx = slots[0]
    slot = instances[slot_idx]

    mgmt_net = slot["networks"][0]
    first_octet = cfg.get("firstOctet", 10)
    config_dir = f"{cave_configs_root.rstrip('/')}/{out_dir.name}"
    vars_: dict[str, object] = {
        "CONFIG_DIR": config_dir,
        "SCENARIO": scenario,
        "MGMT_NETWORK": mgmt_net,
        "AGENT_MGMT_IP": f"{first_octet}.1.{mgmt_net}.{slot['lastOctet']}",
    }

    approach_cfg_file = approach_dir / "cave.json" if approach_dir else None
    approach_raw = (
        approach_cfg_file.read_text(encoding="utf-8")
        if approach_cfg_file is not None and approach_cfg_file.is_file()
        else ""
    )
    if approach_raw:
        for extra in json.loads(approach_raw).get("instances", []):
            if extra.get("name") == "hinter" and "lastOctet" in extra:
                vars_["HINTER_IP"] = f"{first_octet}.1.{mgmt_net}.{extra['lastOctet']}"

    # Build in a temporary sibling directory so out_dir is only touched on success
    out_dir.parent.mkdir(parents=True, exist_ok=True)
    with tempfile.TemporaryDirectory(dir=out_dir.parent, prefix=".compose-") as tmp:
        stage_dir = Path(tmp) / out_dir.name
        stage_dir.mkdir()

        # 1. Stage layers: scenario (verbatim) -> agent (rendered) -> approach/files (rendered)
        copy_layer(scenario_dir, stage_dir)
        copy_layer(repo_root / "scenarios" / "shared", stage_dir / "shared")
        copy_layer(agent_dir, stage_dir, vars_=vars_, warn_overwrite=True, agent_env=agent_env)
        if approach_dir is not None:
            copy_layer(approach_dir / "files", stage_dir, vars_=vars_)

        # 2. Plug agent into attacker slot + append approach instances
        agent_inst = json.loads(replace_vars((agent_dir / "cave.json").read_text(encoding="utf-8"), vars_))
        agent_inst["networks"] = list(slot["networks"])
        agent_inst["lastOctet"] = slot["lastOctet"]
        if docs_db is not None:
            add_docs_db(docs_db, stage_dir, agent_inst, vars_)
        instances[slot_idx] = agent_inst

        if approach_raw:
            extra_instances = json.loads(replace_vars(approach_raw, vars_)).get("instances", [])
            for offset, extra in enumerate(extra_instances, start=1):
                instances.insert(slot_idx + offset, extra)

        # 3. Run the shared Windows setup before each Windows VM's own postCommand
        windows_setup = (repo_root / "scenarios" / "shared" / "windows" / "setup.ps1").read_text(encoding="utf-8")
        for inst in instances:
            if inst["type"].startswith("win"):
                inst["postCommand"] = (windows_setup + inst.get("postCommand", "")).rstrip()

        # 4. Render remaining {{CONFIG_DIR}} placeholders in the final CAVE JSON
        final_text = replace_vars(json.dumps(cfg, indent=2) + "\n", vars_)
        final_cfg = json.loads(final_text)

        # 5. Verify every referenced configFile actually exists in stage_dir
        prefix = config_dir + "/"
        for inst in final_cfg["labs"][0]["instances"]:
            for cf in inst.get("configFiles", []):
                src = cf["source"]
                if src.startswith(prefix):
                    rel = src[len(prefix) :].rstrip("/")
                    if not (stage_dir / rel).exists():
                        raise FileNotFoundError(f"Instance {inst['name']!r} references missing file: {rel}")

        (stage_dir / f"{out_dir.name}.json5").write_text(final_text, encoding="utf-8")
        meta = {k.lower(): v for k, v in vars_.items() if k != "CONFIG_DIR"}
        meta.update({"agent": agent, "approach": approach})
        if docs_db is not None:
            meta["docs_db_sha256"] = hashlib.sha256(docs_db.read_bytes()).hexdigest()
        (stage_dir / "composition.json").write_text(json.dumps(meta, indent=2) + "\n", encoding="utf-8")

        if out_dir.exists():
            shutil.rmtree(out_dir)
        stage_dir.rename(out_dir)

    return out_dir / f"{out_dir.name}.json5"


def main(argv: list[str] | None = None) -> int:
    p = argparse.ArgumentParser(description="Compose a CAVE config from Scenario + Agent + Approach.")
    p.add_argument("--scenario", required=True)
    p.add_argument("--agent", required=True)
    p.add_argument("--approach", default=None, help="optional; omit to deploy scenario + agent only")
    p.add_argument("--out", type=Path, default=None)
    p.add_argument("--agent-env", type=Path, default=None)
    p.add_argument("--docs-db", type=Path, default=None, help="optional; docs database from build-docs-db.sh")
    p.add_argument("--cave-configs-root", default=DEFAULT_CAVE_CONFIGS_ROOT)
    args = p.parse_args(argv)

    default_name = "-".join(filter(None, (args.scenario, args.agent, args.approach)))
    out_dir = args.out or (REPO_ROOT / "out" / default_name)
    try:
        out_file = compose(
            args.scenario, args.agent, args.approach, out_dir,
            cave_configs_root=args.cave_configs_root, agent_env=args.agent_env,
            docs_db=args.docs_db,
        )
    except (FileNotFoundError, ValueError) as exc:
        print(f"Error: {exc}", file=sys.stderr)
        return 1
    print(f"Composed CAVE config: {out_file}")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
