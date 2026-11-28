"""Run yt-dlp's own tests for the parts this app relies on, against the trimmed package.

The test list comes from [upstream_tests] in ytdlp/android_deltas.toml. The trimmed copy in
ytdlp/build/generated/ytdlp is put first on sys.path, so what is tested is what ships
(generated lazy extractors included), while the tests themselves come from the pinned
submodule.

    python3 ytdlp/src/test/python/run_upstream_tests.py
"""
from __future__ import annotations

import os
import sys
import tomllib
import unittest
from pathlib import Path

ROOT = Path(__file__).resolve().parents[4]
GENERATED = ROOT / "ytdlp" / "build" / "generated" / "ytdlp"
UPSTREAM = ROOT / "third_party" / "yt-dlp"


def main() -> int:
    with (ROOT / "ytdlp" / "android_deltas.toml").open("rb") as handle:
        cfg = tomllib.load(handle)["upstream_tests"]

    sys.path[:0] = [str(GENERATED), str(UPSTREAM)]
    os.chdir(UPSTREAM)  # upstream tests resolve fixtures relative to the repo root
    import yt_dlp

    if not Path(yt_dlp.__file__).is_relative_to(GENERATED):
        print(f"error: imported {yt_dlp.__file__}, not the trimmed package", file=sys.stderr)
        return 1

    failed = False
    suite = unittest.defaultTestLoader.loadTestsFromNames(cfg.get("unittest", []))
    result = unittest.TextTestRunner(verbosity=1).run(suite)
    failed |= not result.wasSuccessful()

    if cfg.get("pytest"):
        try:
            import pytest
        except ImportError:
            print(
                "error: pytest is required for upstream tests; install it into the build "
                "Python (e.g. .venv/bin/pip install pytest)",
                file=sys.stderr,
            )
            return 1
        failed |= pytest.main(["-q", "-p", "no:cacheprovider", *cfg["pytest"]]) != 0

    return 1 if failed else 0


if __name__ == "__main__":
    raise SystemExit(main())
