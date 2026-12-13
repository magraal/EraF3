#!/usr/bin/env python3
"""Rewrite the PT_INTERP of libbox64.so to Android's linker.

The committed libbox64.so is built for glibc and requests the interpreter
/data/data/com.winlator/files/rootfs/lib/ld-linux-aarch64.so.1. That path does
not exist on EraF3 devices (/data/user/0/com.winlator.graalera/files/...), so
exec'ing the library from nativeLibraryDir fails with error=2 (ENOENT).

This script patches the PT_INTERP string in place to /system/bin/linker64, the
linker that every Android device has. The new path is shorter than the old one,
so the segment size (p_filesz) does not change and the rest is NUL padded.

Usage: patch_box64_interp.py <path-to-libbox64.so>
Exit code 0 when the file is patched or already correct, 1 on bad input.
"""

import struct
import sys

TARGET = b"/system/bin/linker64\x00"
PT_INTERP = 3
ELFCLASS64 = 2
ELFDATA2LSB = 1


def main():
    if len(sys.argv) != 2:
        print("usage: patch_box64_interp.py <libbox64.so>")
        return 1

    path = sys.argv[1]
    try:
        with open(path, "rb") as handle:
            data = bytearray(handle.read())
    except OSError as error:
        print("::error::Cannot read %s: %s" % (path, error))
        return 1

    if data[:4] != b"\x7fELF" or data[4] != ELFCLASS64 or data[5] != ELFDATA2LSB:
        print("::error::%s is not an ELF64 little-endian file" % path)
        return 1

    phoff = struct.unpack_from("<Q", data, 32)[0]
    phentsize, phnum = struct.unpack_from("<HH", data, 54)

    for index in range(phnum):
        header = phoff + index * phentsize
        p_type = struct.unpack_from("<I", data, header)[0]
        if p_type != PT_INTERP:
            continue
        p_offset = struct.unpack_from("<Q", data, header + 8)[0]
        p_filesz = struct.unpack_from("<Q", data, header + 32)[0]
        current = bytes(data[p_offset:p_offset + p_filesz]).split(b"\x00", 1)[0]
        print("PT_INTERP before: %s (segment %d bytes)"
              % (current.decode("utf-8", "replace"), p_filesz))
        if current == TARGET.rstrip(b"\x00"):
            print("PT_INTERP already points at /system/bin/linker64")
            return 0
        if len(TARGET) > p_filesz:
            print("::error::PT_INTERP segment (%d bytes) is too small for %s"
                  % (p_filesz, TARGET.rstrip(b"\x00").decode()))
            return 1
        data[p_offset:p_offset + p_filesz] = TARGET + b"\x00" * (p_filesz - len(TARGET))
        with open(path, "wb") as handle:
            handle.write(data)
        print("PT_INTERP patched to /system/bin/linker64")
        return 0

    print("No PT_INTERP segment in %s (statically linked); nothing to patch" % path)
    return 0


if __name__ == "__main__":
    sys.exit(main())
