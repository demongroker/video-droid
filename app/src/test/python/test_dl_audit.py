"""Deterministic unit checks for dl.py quality/retry rules (no network)."""
import importlib.util
import os
import sys
import types
import unittest

ROOT = os.path.dirname(os.path.dirname(os.path.dirname(os.path.dirname(os.path.dirname(os.path.abspath(__file__))))))
DL_PATH = os.path.join(ROOT, "app", "src", "main", "python", "dl.py")


def load_dl():
    if "yt_dlp" not in sys.modules:
        mod = types.ModuleType("yt_dlp")

        class YoutubeDL:
            def __init__(self, *a, **k):
                pass

        mod.YoutubeDL = YoutubeDL
        mod.utils = types.SimpleNamespace()
        sys.modules["yt_dlp"] = mod
    spec = importlib.util.spec_from_file_location("videodroid_dl_test", DL_PATH)
    mod = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(mod)
    return mod


class DlAuditTest(unittest.TestCase):
    def test_quality_caps_honor_each_chip(self):
        dl = load_dl()
        self.assertIsNone(dl._quality_cap("Source"))
        self.assertEqual(2160, dl._quality_cap("4K"))
        self.assertEqual(1080, dl._quality_cap("1080p"))
        self.assertEqual(720, dl._quality_cap("720p"))

    def test_export_spec_contains_selected_cap(self):
        dl = load_dl()
        self.assertIn("[height<=720]", dl.export_format_spec("720p"))
        self.assertIn("[height<=2160]", dl.export_format_spec("4K"))
        self.assertNotIn("height<=", dl.export_format_spec("Source"))
        self.assertIn("vcodec^=avc1", dl.export_format_spec("Source"))

    def test_retries_are_finite(self):
        dl = load_dl()
        self.assertEqual(3, dl.MAX_NETWORK_RETRIES)
        with open(DL_PATH, encoding="utf-8") as f:
            src = f.read()
        self.assertNotIn('"retries": float("inf")', src)
        self.assertNotIn('"fragment_retries": float("inf")', src)


if __name__ == "__main__":
    unittest.main()
