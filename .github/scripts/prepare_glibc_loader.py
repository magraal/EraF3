#!/usr/bin/env python3
"""Copy the rootfs glibc loader into jniLibs so Android can exec() it.

Android denies exec() of files in an app's data directory for apps that target
API 29 or higher (SELinux app_data_file:file execute_no_trans). It still allows
exec() of files installed in applicationInfo.nativeLibraryDir, so the glibc
loader (ld-linux-aarch64.so.1) is packaged as a jniLib and started there:

    nativeLibraryDir/libgraalera-glibc.so --library-path <rootfs libs> \
        nativeLibraryDir/libbox64.so ...

The loader then maps libbox64.so, libc.so.6, libm.so.6 and libresolv.so.2 from
app data (PROT_EXEC mmap is still allowed), so libbox64.so's PT_INTERP
(/data/data/com.winlator/files/rootfs/lib/ld-linux-aarch64.so.1) is never used
and does not need patching.

Usage: prepare_glibc_loader.py <rootfs.tar> <jniLibs/arm64-v8a>
Exit code 0 on success, 1 on bad input.
"""

import os
import stat
import struct
import sys
import tarfile

LOADER_MEMBER = "usr/lib/ld-linux-aarch64.so.1"
OUTPUT_NAME = "libgraalera-glibc.so"
PT_INTERP = 3
ELFCLASS64 = 2
ELFDATA2LSB = 1
ET_DYN = 3


def elf_summary(data):
    if data[:4] != b"\x7fELF" or data[4] != ELFCLASS64 or data[5] != ELFDATA2LSB:
        return None, "not an ELF64 little-endian file"
    e_type = struct.unpack_from("<H", data, 16)[0]
    phoff = struct.unpack_from("<Q", data, 32)[0]
    phentsize, phnum = struct.unpack_from("<HH", data, 54)
    has_interp = False
    for index in range(phnum):
        offset = phoff + index * phentsize
        if struct.unpack_from("<I", data, offset)[0] == PT_INTERP:
            has_interp = True
            break
    return {"type": e_type, "interp": has_interp}, None


def main():
    if len(sys.argv) != 3:
        print("usage: prepare_glibc_loader.py <rootfs.tar> <jniLibs/arm64-v8a>")
        return 1

    rootfs_tar, jni_dir = sys.argv[1], sys.argv[2]
    if not os.path.isfile(rootfs_tar):
        print("::error::rootfs archive not found: %s" % rootfs_tar)
        return 1

    blob = None
    try:
        with tarfile.open(rootfs_tar, "r:") as archive:
            for name in (LOADER_MEMBER, "./" + LOADER_MEMBER):
                try:
                    member = archive.getmember(name)
                except KeyError:
                    continue
                handle = archive.extractfile(member)
                if handle is not None:
                    blob = handle.read()
                    break
    except (tarfile.TarError, OSError) as error:
        print("::error::cannot read %s: %s" % (rootfs_tar, error))
        return 1

    if not blob:
        print("::error::%s is missing from %s" % (LOADER_MEMBER, rootfs_tar))
        return 1

    info, problem = elf_summary(blob)
    if info is None:
        print("::error::%s is %s" % (LOADER_MEMBER, problem))
        return 1
    if info["type"] != ET_DYN:
        print("::error::%s has e_type=%d, expected ET_DYN (3)"
              % (LOADER_MEMBER, info["type"]))
        return 1
    if info["interp"]:
        print("::error::%s unexpectedly has a PT_INTERP segment" % LOADER_MEMBER)
        return 1

    os.makedirs(jni_dir, exist_ok=True)
    output = os.path.join(jni_dir, OUTPUT_NAME)
    with open(output, "wb") as handle:
        handle.write(blob)
    os.chmod(output, stat.S_IRWXU | stat.S_IRGRP | stat.S_IXGRP
             | stat.S_IROTH | stat.S_IXOTH)
    print("glibc loader -> %s (%d bytes, ET_DYN, no PT_INTERP)"
          % (output, len(blob)))
    return 0


if __name__ == "__main__":
    sys.exit(main())
