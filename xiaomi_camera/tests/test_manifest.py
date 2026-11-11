"""集成骨架静态校验：不依赖 homeassistant 包，也不需要 HA 服务端。"""
from __future__ import annotations

import json
import pathlib
import py_compile
import unittest

ROOT = pathlib.Path(__file__).resolve().parents[1]
PKG = ROOT / "custom_components" / "xiaomi_camera"


class TestIntegrationSkeleton(unittest.TestCase):
    def test_manifest_required_keys(self):
        m = json.loads((PKG / "manifest.json").read_text(encoding="utf-8"))
        for key in (
            "domain", "name", "codeowners", "config_flow", "dependencies",
            "documentation", "integration_type", "iot_class", "requirements", "version",
        ):
            self.assertIn(key, m, f"manifest 缺 {key}")
        self.assertEqual(m["domain"], "xiaomi_camera")
        self.assertTrue(m["config_flow"])
        self.assertEqual(m["requirements"], [])

    def test_platform_files_exist(self):
        for name in (
            "__init__.py", "config_flow.py", "const.py", "event_store.py",
            "camera.py", "binary_sensor.py", "sensor.py",
            "services.yaml", "strings.json", "translations/zh-Hans.json",
        ):
            self.assertTrue((PKG / name).is_file(), f"缺 {name}")

    def test_strings_and_translation_match(self):
        a = json.loads((PKG / "strings.json").read_text(encoding="utf-8"))
        b = json.loads((PKG / "translations" / "zh-Hans.json").read_text(encoding="utf-8"))
        self.assertEqual(a, b)

    def test_all_python_compiles(self):
        files = sorted(PKG.rglob("*.py"))
        self.assertGreaterEqual(len(files), 7)
        for f in files:
            py_compile.compile(str(f), doraise=True, cfile=str(f) + ".pyc")

    def test_pc_version_is_separate(self):
        """电脑版独立在 ../xiaomicamera-pc/，HA 集成里不再夹带 Python 分析管线。"""
        pc = ROOT.parent / "xiaomicamera-pc"
        for name in ("run.py", "pipeline.py", "detectors.py", "features.py",
                     "checks.py", "report.py", "connect.py", "ha_bridge.py", "README.md"):
            self.assertTrue((pc / name).is_file(), f"电脑版缺 {name}")
        self.assertFalse((PKG / "analysis").exists(), "电脑版管线不应塞在 HA 集成里")
        total = sum(len(p.read_text(encoding="utf-8").splitlines()) for p in pc.glob("*.py"))
        self.assertGreater(total, 3000)


if __name__ == "__main__":
    unittest.main()
