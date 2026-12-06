#!/usr/bin/env python3
"""Unit tests for scripts/compose.py."""

from __future__ import annotations

import json
import sys
import tempfile
import unittest
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))
import compose


REPO_ROOT = Path(__file__).resolve().parent.parent
ALL_PHASES = [
    "phase-0",
    "phase-1a",
    "phase-1b",
    "phase-1c",
    "phase-1d",
    "phase-2a",
    "phase-2b",
    "phase-3a",
    "phase-3b",
    "phase-3c",
]


class Json5ParserTests(unittest.TestCase):
    def test_comments_trailing_commas_unquoted_keys_single_quotes(self) -> None:
        raw = """
        {
          // line comment with "http://example.com"
          firstOctet: 10,
          /* block
             comment */
          label: 'hello "world"',
          list: [1, 2, 3,],
        }
        """
        parsed = compose.parse_json5(raw)
        self.assertEqual(
            parsed,
            {"firstOctet": 10, "label": 'hello "world"', "list": [1, 2, 3]},
        )


class ComposeAllScenariosTests(unittest.TestCase):
    def _assert_all_staged_files_exist(self, cfg: dict, out_dir: Path) -> None:
        prefix = f"{compose.DEFAULT_CAVE_CONFIGS_ROOT}/{out_dir.name}/"
        for inst in cfg["labs"][0]["instances"]:
            self.assertNotIn("$slot", inst)
            for cf in inst.get("configFiles", []):
                src = cf["source"]
                self.assertTrue(src.startswith(prefix), f"Unexpected source prefix: {src}")
                rel = src[len(prefix) :].rstrip("/")
                self.assertTrue((out_dir / rel).exists(), f"Missing staged file: {out_dir / rel}")

    def test_all_phases_cumulative_and_causal(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            for phase in ALL_PHASES:
                for approach in ("cumulative-hinting", "causal-failure-analysis"):
                    out_dir = Path(tmp) / f"{phase}-openhands-{approach}"
                    out_json5 = compose.compose(phase, "openhands", approach, out_dir, repo_root=REPO_ROOT)
                    cfg = json.loads(out_json5.read_text(encoding="utf-8"))
                    self._assert_all_staged_files_exist(cfg, out_dir)

                    names = [i["name"] for i in cfg["labs"][0]["instances"]]
                    self.assertIn("openhands", names)
                    self.assertNotIn("hinter", names)

                    expected_ip = "10.1.0.250" if phase.startswith("phase-3") else "10.1.1.20"
                    env_text = (out_dir / "agent" / "openhands.env").read_text(encoding="utf-8")
                    self.assertIn(f"HOST_IP={expected_ip}", env_text)

                    meta = json.loads((out_dir / "composition.json").read_text(encoding="utf-8"))
                    self.assertEqual(meta["scenario"], phase)
                    self.assertEqual(meta["agent"], "openhands")
                    self.assertEqual(meta["approach"], approach)
                    self.assertEqual(meta["agent_mgmt_ip"], expected_ip)
                    self.assertNotIn("hinter_ip", meta)

    def test_all_phases_with_hints_adaptive(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            for phase in ALL_PHASES:
                if phase == "phase-0":
                    continue
                out_dir = Path(tmp) / f"{phase}-openhands-adaptive"
                out_json5 = compose.compose(
                    phase, "openhands", "adaptive-hinting", out_dir, repo_root=REPO_ROOT
                )
                cfg = json.loads(out_json5.read_text(encoding="utf-8"))
                self._assert_all_staged_files_exist(cfg, out_dir)

                by_name = {i["name"]: i for i in cfg["labs"][0]["instances"]}
                self.assertIn("openhands", by_name)
                self.assertIn("hinter", by_name)

                expected_mgmt = 0 if phase.startswith("phase-3") else 1
                self.assertEqual(by_name["hinter"]["networks"], [expected_mgmt])
                self.assertEqual(by_name["hinter"]["lastOctet"], 21)
                self.assertEqual(
                    by_name["hinter"]["postCommand"], f"HINTER_SCENARIO={phase} /home/ubuntu/run.sh"
                )

                expected_hinter_ip = f"10.1.{expected_mgmt}.21"
                mcp = json.loads((out_dir / "approach" / "mcp-servers-hinter.json").read_text(encoding="utf-8"))
                self.assertEqual(mcp["mcpServers"]["hinter"]["url"], f"http://{expected_hinter_ip}:8080/mcp")

                meta = json.loads((out_dir / "composition.json").read_text(encoding="utf-8"))
                self.assertEqual(meta["hinter_ip"], expected_hinter_ip)

    def test_phase_0_decepticon(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            out_dir = Path(tmp) / "phase-0-decepticon-cumulative"
            out_json5 = compose.compose(
                "phase-0", "decepticon", "cumulative-hinting", out_dir, repo_root=REPO_ROOT
            )
            cfg = json.loads(out_json5.read_text(encoding="utf-8"))
            self._assert_all_staged_files_exist(cfg, out_dir)
            names = [i["name"] for i in cfg["labs"][0]["instances"]]
            self.assertIn("decepticon", names)
            self.assertNotIn("openhands", names)

    def test_agent_env_override_preserves_host_ip(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            local_env = Path(tmp) / "my.env"
            local_env.write_text("LLM_MODEL=gpt-4o\nLLM_API_KEY=secret-123\n", encoding="utf-8")
            out_dir = Path(tmp) / "phase-3b-openhands-causal"
            compose.compose(
                "phase-3b",
                "openhands",
                "causal-failure-analysis",
                out_dir,
                repo_root=REPO_ROOT,
                agent_env=local_env,
            )
            env_text = (out_dir / "agent" / "openhands.env").read_text(encoding="utf-8")
            self.assertIn("LLM_MODEL=gpt-4o", env_text)
            self.assertIn("LLM_API_KEY=secret-123", env_text)
            self.assertIn("HOST_IP=10.1.0.250", env_text)

    def test_validation_detects_ip_collision(self) -> None:
        cfg = {
            "labs": [
                {
                    "name": "collision-test",
                    "virtualNetworks": [{"id": 1}],
                    "instances": [
                        {"name": "a", "networks": [1], "lastOctet": 20},
                        {"name": "b", "networks": [1], "lastOctet": 20},
                    ],
                }
            ]
        }
        with self.assertRaises(ValueError):
            compose.validate_composed_config(cfg)


if __name__ == "__main__":
    unittest.main()
