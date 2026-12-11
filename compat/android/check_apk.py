#!/usr/bin/env python3
"""Check that every packaged Android native library matches the APK ABI."""

from __future__ import annotations

import argparse
import sys
import zipfile
from pathlib import Path


ABI_ELF = {
    "armeabi-v7a": (1, 40),
    "arm64-v8a": (2, 183),
}


def verify_native_elf_abi(apk: zipfile.ZipFile, abi: str) -> None:
    elf_class, machine = ABI_ELF[abi]
    native_entries = [
        name for name in apk.namelist()
        if name.startswith("lib/") and name.endswith(".so")
    ]
    if not native_entries:
        raise RuntimeError("APK contains no native .so entries")

    expected_prefix = f"lib/{abi}/"
    for name in native_entries:
        if not name.startswith(expected_prefix):
            raise RuntimeError(f"APK contains a native library for another ABI: {name}")
        with apk.open(name) as library:
            header = library.read(20)
        if len(header) < 20 or header[:4] != b"\x7fELF":
            raise RuntimeError(f"Native library has an invalid ELF header: {name}")
        actual_machine = int.from_bytes(header[18:20], "little")
        if header[5] != 1 or header[4] != elf_class or actual_machine != machine:
            raise RuntimeError(
                f"Native library ELF ABI mismatch in {name}: "
                f"EI_CLASS={header[4]}, EI_DATA={header[5]}, e_machine={actual_machine}"
            )


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("apk", type=Path)
    parser.add_argument("--abi", required=True, choices=tuple(ABI_ELF))
    args = parser.parse_args()
    with zipfile.ZipFile(args.apk) as apk:
        verify_native_elf_abi(apk, args.abi)
    return 0


if __name__ == "__main__":
    try:
        raise SystemExit(main())
    except (OSError, RuntimeError, zipfile.BadZipFile) as error:
        print(f"Android APK ABI check failed: {error}", file=sys.stderr)
        raise SystemExit(1)
