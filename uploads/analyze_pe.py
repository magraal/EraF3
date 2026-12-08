import pefile
import sys

path = sys.argv[1] if len(sys.argv) > 1 else "Era.exe"
pe = pefile.PE(path)
print("File:", path)
print("Machine:", hex(pe.FILE_HEADER.Machine), "(0x8664 = x86-64)")
print("Subsystem:", pe.OPTIONAL_HEADER.Subsystem, "(2=GUI)")
print("\nDLLs imported:")
for e in pe.DIRECTORY_ENTRY_IMPORT:
    print("  ", e.dll.decode())
print("\nImported functions (first 80):")
n = 0
for e in pe.DIRECTORY_ENTRY_IMPORT:
    for i in e.imports:
        if i.name:
            print("  ", e.dll.decode(), "->", i.name.decode())
            n += 1
            if n >= 80:
                break
    if n >= 80:
        break
