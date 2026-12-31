#!/usr/bin/env python3
"""把 mili_jni 加进 chibi_tts_flutter 的 rust workspace 成员表。

用法：python3 tools/patch_chibi_workspace.py <path/to/rust/Cargo.toml>

只在 members 列表里没有 "mili_jni" 时插入，幂等。
"""
import sys


def main() -> int:
    if len(sys.argv) != 2:
        print("usage: patch_chibi_workspace.py <Cargo.toml>", file=sys.stderr)
        return 2
    path = sys.argv[1]
    with open(path, "r", encoding="utf-8") as f:
        src = f.read()
    if "mili_jni" in src:
        print("already present")
        return 0
    # 找 members = [ ... ] 的第一个元素后插入
    idx = src.find("members")
    if idx < 0:
        print("no members key in Cargo.toml", file=sys.stderr)
        return 1
    bracket = src.find("[", idx)
    if bracket < 0:
        print("malformed members list", file=sys.stderr)
        return 1
    insert_at = bracket + 1
    patched = src[:insert_at] + '\n    "mili_jni",' + src[insert_at:]
    with open(path, "w", encoding="utf-8") as f:
        f.write(patched)
    print("patched", path)
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
