#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""从 iPad 版 Localizable.strings 生成 Android res/values(-en)/strings.xml。
用法：python3 gen_strings.py <zh-Hans.lproj/Localizable.strings> <en.lproj/Localizable.strings> <res_dir>
仅使用标准库；转换 %@ -> %1$s、%ld -> %1$d、%.1f -> %1$.1f，并按 Android 规则转义。
"""
import re
import sys
from pathlib import Path

ENTRY_RE = re.compile(r'"((?:[^"\\]|\\.)+)"\s*=\s*"((?:[^"\\]|\\.)*)"\s*;', re.S)
FMT_RE = re.compile(r'%(?:%|(?P<flags>[-+0# ]*)(?P<width>\d+)?(?:\.(?P<prec>\d+))?(?P<len>l|ll|h|hh|z|t)?(?P<conv>[@dDiuUxXfFeEgGcsoOp]))')


def convert_format(s: str) -> str:
    if '%' not in s:
        return s
    out = []
    idx = 0
    pos = 0
    for m in FMT_RE.finditer(s):
        out.append(s[idx:m.start()])
        tok = m.group(0)
        if tok == '%%':
            out.append('%%')
        else:
            pos += 1
            conv = m.group('conv')
            flags = m.group('flags') or ''
            width = m.group('width') or ''
            prec = m.group('prec')
            prec_s = ('.' + prec) if prec is not None else ''
            if conv == '@':
                aconv = 's'
            elif conv in 'dDiuU':
                aconv = 'd'
            else:
                aconv = conv
            out.append('%' + str(pos) + '$' + flags + width + prec_s + aconv)
        idx = m.end()
    out.append(s[idx:])
    return ''.join(out)


def android_escape(s: str) -> str:
    s = s.replace('\\', '\x00BS\x00')
    s = s.replace('"', '\\"')
    s = s.replace("'", "\\'")
    s = s.replace('&', '&amp;')
    s = s.replace('<', '&lt;')
    s = s.replace('>', '&gt;')
    s = s.replace('\x00BS\x00', '\\')
    if s[:1] in ('@', '?'):
        s = '\\' + s
    return s


def parse(path: Path):
    text = path.read_text(encoding='utf-8')
    entries = []
    for m in ENTRY_RE.finditer(text):
        key = m.group(1)
        val = m.group(2)
        entries.append((key, val))
    # 保留注释分组（按行扫描）
    groups = []
    cur_group = []
    cur_key = None
    for line in text.splitlines():
        stripped = line.strip()
        if stripped.startswith('/*') and stripped.endswith('*/') and len(stripped) > 4:
            if cur_key is not None:
                cur_key = None
            if cur_group:
                groups.append(cur_group)
            cur_group = []
            cmt = stripped[2:-2].strip()
            if cmt:
                cur_group.append(('comment', cmt))
        else:
            m = ENTRY_RE.match(stripped)
            if m:
                cur_group.append(('entry', (m.group(1), m.group(2))))
    if cur_group:
        groups.append(cur_group)
    return entries, groups


def emit(groups, res_name: str) -> str:
    lines = ['<?xml version="1.0" encoding="utf-8"?>']
    lines.append('<!-- 由 iPad 版 Resources/Localizable.strings 全量生成（138 条），勿手工删减；界面工程师维护。 -->')
    lines.append('<resources>')
    seen = set()
    for group in groups:
        for kind, payload in group:
            if kind == 'comment':
                lines.append('    <!-- %s -->' % payload.replace('--', '—'))
            else:
                key, val = payload
                if key in seen:
                    continue
                seen.add(key)
                name = key.replace('.', '_')
                v = convert_format(val)
                lines.append('    <string name="%s">%s</string>' % (name, android_escape(v)))
    lines.append('</resources>')
    lines.append('')
    return '\n'.join(lines)


def main():
    zh_path, en_path, res_dir = Path(sys.argv[1]), Path(sys.argv[2]), Path(sys.argv[3])
    zh_entries, zh_groups = parse(zh_path)
    en_entries, en_groups = parse(en_path)
    zh_keys = [k for k, _ in zh_entries]
    en_keys = [k for k, _ in en_entries]
    assert len(zh_keys) == len(set(zh_keys)), 'duplicate zh keys'
    assert set(zh_keys) == set(en_keys), 'zh/en key mismatch: %s' % (set(zh_keys) ^ set(en_keys))
    print('zh keys=%d en keys=%d' % (len(zh_keys), len(en_keys)))
    for sub, groups, name in ((res_dir / 'values', zh_groups, 'zh-Hans'), (res_dir / 'values-en', en_groups, 'en')):
        sub.mkdir(parents=True, exist_ok=True)
        (sub / 'strings.xml').write_text(emit(groups, name), encoding='utf-8')
        print('wrote', sub / 'strings.xml')


if __name__ == '__main__':
    main()
