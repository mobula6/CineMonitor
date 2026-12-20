#!/usr/bin/env python3
"""iPad Localizable.strings validator (contract §1.3 / §3.4 / §4.2).

Checks:
  1. zh-Hans.lproj/Localizable.strings and en.lproj/Localizable.strings have identical key sets.
  2. No duplicate keys inside a file.
  3. iPad values do not use Android-style positional placeholders (%1$s / %2$d ...);
     iPad uses %@ / %d / %.1f via [NSString stringWithFormat:CML(...)].
  4. Every literal CML(@"key") found under CineMonitor/ exists in both localizations.

Exit code 0 = pass, 1 = validation failures.
"""
from __future__ import annotations

import re
import sys
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
RESOURCES = ROOT / "Resources"
SOURCE_ROOT = ROOT / "CineMonitor"

PAIR_RE = re.compile(r'"((?:[^"\\]|\\.)*)"\s*=\s*"((?:[^"\\]|\\.)*)"\s*;')
BLOCK_COMMENT_RE = re.compile(r"/\*.*?\*/", re.S)
LINE_COMMENT_RE = re.compile(r"^\s*//.*$", re.M)
CML_LITERAL_RE = re.compile(r'CML\(\s*@"((?:[^"\\]|\\.)*)"\s*\)')
POSITIONAL_RE = re.compile(r"%\d+\$")


def parse_strings(path: Path):
    text = path.read_text(encoding="utf-8")
    text = BLOCK_COMMENT_RE.sub("", text)
    text = LINE_COMMENT_RE.sub("", text)
    values = {}
    duplicates = []
    for m in PAIR_RE.finditer(text):
        key, value = m.group(1), m.group(2)
        if key in values:
            duplicates.append(key)
        values[key] = value
    return values, duplicates


def main() -> int:
    errors = []

    zh_path = RESOURCES / "zh-Hans.lproj" / "Localizable.strings"
    en_path = RESOURCES / "en.lproj" / "Localizable.strings"
    for p in (zh_path, en_path):
        if not p.exists():
            print(f"ERROR: missing {p}")
            return 1

    zh, zh_dups = parse_strings(zh_path)
    en, en_dups = parse_strings(en_path)

    if zh_dups:
        errors.append(f"zh-Hans duplicate keys: {sorted(set(zh_dups))}")
    if en_dups:
        errors.append(f"en duplicate keys: {sorted(set(en_dups))}")

    zh_keys, en_keys = set(zh), set(en)
    missing_in_en = sorted(zh_keys - en_keys)
    missing_in_zh = sorted(en_keys - zh_keys)
    if missing_in_en:
        errors.append(f"keys missing in en.lproj: {missing_in_en}")
    if missing_in_zh:
        errors.append(f"keys missing in zh-Hans.lproj: {missing_in_zh}")

    for lang, table in (("zh-Hans", zh), ("en", en)):
        for key, value in table.items():
            if POSITIONAL_RE.search(value):
                errors.append(f"{lang}: key '{key}' uses Android positional placeholder: {value!r}")

    literal_keys = set()
    if SOURCE_ROOT.exists():
        for ext in ("*.m", "*.h", "*.mm", "*.c"):
            for src in SOURCE_ROOT.rglob(ext):
                text = src.read_text(encoding="utf-8", errors="replace")
                for m in CML_LITERAL_RE.finditer(text):
                    key = m.group(1)
                    if key:
                        literal_keys.add((key, str(src.relative_to(ROOT))))

    missing_literals = {}
    for key, rel in sorted(literal_keys):
        if key not in zh_keys or key not in en_keys:
            missing_literals.setdefault(key, []).append(rel)
    for key, files in missing_literals.items():
        errors.append(f"CML(@\"{key}\") missing from Localizable.strings (used in {', '.join(files[:3])})")

    print(f"iPad strings: zh-Hans={len(zh)} keys, en={len(en)} keys, CML literals={len({k for k, _ in literal_keys})}")
    if errors:
        print("FAIL:")
        for e in errors:
            print("  - " + e)
        return 1
    print("PASS: zh/en key sets equal; no positional placeholders; all CML literals resolve.")
    return 0


if __name__ == "__main__":
    sys.exit(main())
