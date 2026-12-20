#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""只读校验：对比 iPad Localizable.strings 与 Android strings.xml 缺失键（契约 §3.4 / §4.1）。

历史实现会按 iPad 138 键全量覆盖 Android strings.xml 并丢掉 40 个 x_* 键；现已改为只读校验，
**绝不写入/覆盖任何文件**。仅打印缺失键与统计；存在缺失时退出码 1，否则 0。

用法：
  python3 gen_strings.py <zh-Hans.lproj/Localizable.strings> <en.lproj/Localizable.strings> <res_dir>
"""
import re
import sys
from pathlib import Path

ENTRY_RE = re.compile(r'"((?:[^"\\]|\\.)+)"\s*=\s*"((?:[^"\\]|\\.)*)"\s*;', re.S)
ANDROID_STRING_RE = re.compile(r'<string\s+name="([^"]+)"', re.S)


def parse_ipad_keys(path: Path):
    text = path.read_text(encoding='utf-8')
    keys = [m.group(1) for m in ENTRY_RE.finditer(text)]
    duplicates = sorted({k for k in keys if keys.count(k) > 1})
    return keys, duplicates


def parse_android_keys(path: Path):
    if not path.exists():
        return None
    text = path.read_text(encoding='utf-8')
    return ANDROID_STRING_RE.findall(text)


def main() -> int:
    if len(sys.argv) < 4:
        print(__doc__)
        return 2
    zh_path, en_path, res_dir = Path(sys.argv[1]), Path(sys.argv[2]), Path(sys.argv[3])
    if not zh_path.exists() or not en_path.exists():
        print('ERROR: iPad Localizable.strings not found: %s / %s' % (zh_path, en_path))
        return 2
    zh_keys, zh_dup = parse_ipad_keys(zh_path)
    en_keys, en_dup = parse_ipad_keys(en_path)
    print('iPad zh keys=%d en keys=%d' % (len(zh_keys), len(en_keys)))
    ok = True
    if zh_dup:
        print('ERROR: duplicate iPad zh keys: %s' % ', '.join(zh_dup))
        ok = False
    if en_dup:
        print('ERROR: duplicate iPad en keys: %s' % ', '.join(en_dup))
        ok = False
    if set(zh_keys) != set(en_keys):
        print('ERROR: iPad zh/en key mismatch: %s' % sorted(set(zh_keys) ^ set(en_keys)))
        ok = False

    expected = {k.replace('.', '_') for k in zh_keys}
    for sub, label in (('values', 'zh-Hans'), ('values-en', 'en')):
        android_path = res_dir / sub / 'strings.xml'
        android_keys = parse_android_keys(android_path)
        if android_keys is None:
            print('ERROR: missing Android resource file: %s' % android_path)
            ok = False
            continue
        android_set = set(android_keys)
        # x_*、app_name、settings_camera_ops 为 Android 专有，不要求由 iPad 生成
        missing = sorted(
            k for k in expected
            if k not in android_set and not k.startswith('x_')
            and k not in ('app_name', 'settings_camera_ops')
        )
        print('Android %s keys=%d missing-from-iPad=%d' % (label, len(android_keys), len(missing)))
        for k in missing:
            print('  MISSING %s: %s' % (label, k))
        if missing:
            ok = False
    print('read-only check only; no files were written.')
    return 0 if ok else 1


if __name__ == '__main__':
    sys.exit(main())
