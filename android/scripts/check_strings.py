#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""Android 本地化一致性校验（基础层，契约 §3.4 / P1-4）。

校验项：
1. `res/values/*.xml` 与 `res/values-en/*.xml` 各自解析：同名键不得重复（含跨文件重复，
   如 values/strings.xml 与 values/strings_render.xml / strings_integration.xml）；
2. 中英资源键集合相等；
3. 源码中 `L10n.string(context, "literal")` 字面量键（`.`→`_`）均存在于资源；
4. 跨端：Android 键集合 ⊇ iPad 键映射集合（key 中 `.`→`_`），应用契约 §3.4 豁免表：
   - `toast.audio_muted` ↔ `x_audio_muted_toast`、`toast.audio_unmuted` ↔ `x_audio_unmuted_toast`；
   - `x_*` 前缀为 Android 专有；`app_name`、`settings.camera_ops` 为 Android 专有；
   - iPad 资源不得出现 `%1$s` 式位置占位符（应使用 `%@` 等）。
5. 可选：iPad zh/en Localizable.strings 键集合相等。

仅读取文件，不修改任何文件。用法：
  python3 scripts/check_strings.py [--android-root DIR] [--ipad-root DIR] [--skip-ipad]
"""
import argparse
import re
import sys
from pathlib import Path

STRING_RE = re.compile(r'<string\s+name="([^"]+)"(?:\s+[^>]*)?>(.*?)</string>', re.S)
IPAD_ENTRY_RE = re.compile(r'"((?:[^"\\]|\\.)+)"\s*=\s*"((?:[^"\\]|\\.)*)"\s*;', re.S)
IPAD_POSITIONAL_RE = re.compile(r'%\d+\$')

# 契约 §3.4：iPad 键 → Android 键显式映射（不要求同名）
IPAD_TO_ANDROID_EXEMPT = {
    'toast.audio_muted': 'x_audio_muted_toast',
    'toast.audio_unmuted': 'x_audio_unmuted_toast',
}
# Android 专有（不要求 iPad 存在）
ANDROID_ONLY_KEYS = {'app_name', 'settings_camera_ops'}
ANDROID_ONLY_PREFIXES = ('x_',)


def parse_android_dir(res_dir: Path):
    """返回 (keys: dict[str, tuple[str, str]], duplicates: list[tuple[str, str]])。"""
    keys = {}
    duplicates = []
    if not res_dir.exists():
        return keys, duplicates
    for xml in sorted(res_dir.glob('*.xml')):
        text = xml.read_text(encoding='utf-8')
        for name, value in STRING_RE.findall(text):
            if name in keys:
                duplicates.append((name, '%s / %s' % (keys[name][0], xml.name)))
            else:
                keys[name] = (xml.name, value)
    return keys, duplicates


def collect_l10n_literals(src_root: Path):
    """提取 L10n.string(<arg>, "literal") 的字面量键；用括号配对定位第一个顶层逗号后的字符串。"""
    literals = {}  # key -> list["file:line"]
    if not src_root.exists():
        return literals
    call = 'L10n.string('
    for path in sorted(list(src_root.rglob('*.kt')) + list(src_root.rglob('*.java'))):
        text = path.read_text(encoding='utf-8')
        idx = 0
        while True:
            pos = text.find(call, idx)
            if pos < 0:
                break
            idx = pos + len(call)
            i = idx
            depth = 1
            in_str = False
            escape = False
            comma = -1
            while i < len(text) and depth > 0:
                ch = text[i]
                if in_str:
                    if escape:
                        escape = False
                    elif ch == '\\':
                        escape = True
                    elif ch == '"':
                        in_str = False
                else:
                    if ch == '"':
                        in_str = True
                    elif ch == '(':
                        depth += 1
                    elif ch == ')':
                        depth -= 1
                        if depth == 0:
                            break
                    elif ch == ',' and depth == 1 and comma < 0:
                        comma = i
                i += 1
            if comma < 0:
                continue
            j = comma + 1
            while j < len(text) and text[j] in ' \t\r\n':
                j += 1
            if j < len(text) and text[j] == '"':
                end = j + 1
                buf = []
                while end < len(text) and text[end] != '"':
                    if text[end] == '\\' and end + 1 < len(text):
                        buf.append(text[end + 1])
                        end += 2
                    else:
                        buf.append(text[end])
                        end += 1
                key = ''.join(buf)
                line = text.count('\n', 0, pos) + 1
                literals.setdefault(key, []).append('%s:%d' % (path, line))
    return literals


def parse_ipad(path: Path):
    text = path.read_text(encoding='utf-8')
    entries = [(m.group(1), m.group(2)) for m in IPAD_ENTRY_RE.finditer(text)]
    return entries


def main() -> int:
    default_android = Path(__file__).resolve().parent.parent
    parser = argparse.ArgumentParser(description='CineMonitor Android 本地化一致性校验')
    parser.add_argument('--android-root', default=str(default_android))
    parser.add_argument('--ipad-root', default=str(default_android.parent))
    parser.add_argument('--skip-ipad', action='store_true', help='跳过跨端/iPad 校验（iPad 资源未就绪时）')
    args = parser.parse_args()

    android_root = Path(args.android_root)
    res_main = android_root / 'app' / 'src' / 'main' / 'res'
    src_main = android_root / 'app' / 'src' / 'main' / 'java'

    errors = []
    zh, zh_dup = parse_android_dir(res_main / 'values')
    en, en_dup = parse_android_dir(res_main / 'values-en')
    print('Android zh strings=%d en strings=%d' % (len(zh), len(en)))

    for name, where in zh_dup:
        errors.append('duplicate Android zh key "%s" (%s)' % (name, where))
    for name, where in en_dup:
        errors.append('duplicate Android en key "%s" (%s)' % (name, where))
    if not zh:
        errors.append('no Android zh strings found under %s' % (res_main / 'values'))
    only_zh = sorted(set(zh) - set(en))
    only_en = sorted(set(en) - set(zh))
    if only_zh:
        errors.append('Android keys missing in values-en: %s' % ', '.join(only_zh))
    if only_en:
        errors.append('Android keys missing in values: %s' % ', '.join(only_en))

    # L10n.string 字面量键存在性
    literals = collect_l10n_literals(src_main)
    missing_lit = []
    for key, sites in sorted(literals.items()):
        res_name = key.replace('.', '_')
        if res_name not in zh or res_name not in en:
            missing_lit.append((key, res_name, sites[0]))
    for key, res_name, site in missing_lit:
        errors.append('missing resource "%s" for L10n.string("%s") at %s' % (res_name, key, site))
    print('L10n.string literal keys=%d missing=%d' % (len(literals), len(missing_lit)))

    if not args.skip_ipad:
        ipad_root = Path(args.ipad_root)
        zh_path = ipad_root / 'Resources' / 'zh-Hans.lproj' / 'Localizable.strings'
        en_path = ipad_root / 'Resources' / 'en.lproj' / 'Localizable.strings'
        if not zh_path.exists() or not en_path.exists():
            errors.append('iPad Localizable.strings not found under %s' % ipad_root)
        else:
            zh_entries = parse_ipad(zh_path)
            en_entries = parse_ipad(en_path)
            zh_keys = [k for k, _ in zh_entries]
            en_keys = [k for k, _ in en_entries]
            print('iPad zh strings=%d en strings=%d' % (len(zh_keys), len(en_keys)))
            zdup = sorted({k for k in zh_keys if zh_keys.count(k) > 1})
            edup = sorted({k for k in en_keys if en_keys.count(k) > 1})
            if zdup:
                errors.append('duplicate iPad zh keys: %s' % ', '.join(zdup))
            if edup:
                errors.append('duplicate iPad en keys: %s' % ', '.join(edup))
            if set(zh_keys) != set(en_keys):
                errors.append('iPad zh/en key mismatch: %s' % ', '.join(sorted(set(zh_keys) ^ set(en_keys))))
            # iPad 资源不得使用 %1$s 式位置占位符
            pos_bad = [k for k, v in zh_entries + en_entries if IPAD_POSITIONAL_RE.search(v)]
            if pos_bad:
                errors.append('iPad strings use positional placeholders (%%1$s): %s' % ', '.join(sorted(set(pos_bad))))

            android_set = set(zh)
            ipad_key_set = set(zh_keys)
            # iPad → Android 映射存在性
            for k in sorted(ipad_key_set):
                if k in IPAD_TO_ANDROID_EXEMPT:
                    target = IPAD_TO_ANDROID_EXEMPT[k]
                    if target not in android_set:
                        errors.append('iPad key "%s" maps to missing Android key "%s"' % (k, target))
                else:
                    mapped = k.replace('.', '_')
                    if mapped not in android_set:
                        errors.append('iPad key "%s" missing in Android as "%s"' % (k, mapped))
            # Android → iPad 映射存在性（排除 Android 专有）
            ipad_mapped = {k.replace('.', '_') for k in ipad_key_set}
            ipad_exempt_values = set(IPAD_TO_ANDROID_EXEMPT.values())
            for a in sorted(android_set):
                if a in ANDROID_ONLY_KEYS or a.startswith(ANDROID_ONLY_PREFIXES):
                    continue
                if a in ipad_exempt_values:
                    continue
                if a not in ipad_mapped:
                    errors.append('Android key "%s" (non x_*) missing in iPad' % a)

    if errors:
        print('FAIL: %d error(s)' % len(errors))
        for e in errors:
            print('  - ' + e)
        return 1
    print('OK: strings check passed')
    return 0


if __name__ == '__main__':
    sys.exit(main())
