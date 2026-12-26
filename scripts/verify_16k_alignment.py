#!/usr/bin/env python3
"""Verify that all arm64-v8a ELF shared objects have >= 16 KiB PT_LOAD alignment.

Android 15/16 (targetSdk 35/36) enforces 16 KiB ELF segment alignment for arm64-v8a
devices using 16 KiB kernel pages. Fails with non-zero exit code if any PT_LOAD
segment has p_align < 16384 or is not a multiple of 16384.
"""

from __future__ import annotations

import pathlib
import struct
import sys

ELF_MAGIC = b"\x7fELF"
PT_LOAD = 1
MIN_ALIGN = 16384


def parse_elf64_pt_load_aligns(path: pathlib.Path) -> list[int]:
    data = path.read_bytes()
    if len(data) < 64 or data[:4] != ELF_MAGIC:
        return []
    ei_class = data[4]
    ei_data = data[5]
    if ei_class != 2:  # Not ELF64
        return []
    endian = "<" if ei_data == 1 else ">"
    e_phoff = struct.unpack_from(f"{endian}Q", data, 32)[0]
    e_phentsize, e_phnum = struct.unpack_from(f"{endian}HH", data, 54)
    aligns: list[int] = []
    for idx in range(e_phnum):
        off = e_phoff + idx * e_phentsize
        if off + 56 > len(data):
            break
        p_type = struct.unpack_from(f"{endian}I", data, off)[0]
        if p_type == PT_LOAD:
            p_align = struct.unpack_from(f"{endian}Q", data, off + 48)[0]
            aligns.append(p_align)
    return aligns


def main(argv: list[str]) -> int:
    if len(argv) < 2:
        print("Usage: verify_16k_alignment.py <dir-or-so> [...]", file=sys.stderr)
        return 2

    files: list[pathlib.Path] = []
    for arg in argv[1:]:
        p = pathlib.Path(arg)
        if not p.exists():
            print(f"ERROR: path does not exist: {p}", file=sys.stderr)
            return 2
        if p.is_dir():
            files.extend(sorted(p.rglob("*.so")))
        else:
            files.append(p)

    if not files:
        print("WARN: no .so files found to inspect")
        return 0

    failures: list[str] = []
    checked = 0
    for f in files:
        aligns = parse_elf64_pt_load_aligns(f)
        if not aligns:
            continue
        checked += 1
        bad = [a for a in aligns if a < MIN_ALIGN or a % MIN_ALIGN != 0]
        if bad:
            failures.append(f"{f}: invalid PT_LOAD p_align values {bad} (need >= {MIN_ALIGN})")
        else:
            print(f"OK {f.name}: PT_LOAD p_align={sorted(set(aligns))}")

    print(f"Checked {checked} ELF64 .so file(s).")
    if failures:
        print("ALIGNMENT CHECK FAILED:", file=sys.stderr)
        for msg in failures:
            print(f"  - {msg}", file=sys.stderr)
        return 1
    return 0


if __name__ == "__main__":
    raise SystemExit(main(sys.argv))
