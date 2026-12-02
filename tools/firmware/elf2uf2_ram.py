"""ELF -> UF2 for an RP2040 RAM-only (PICO_NO_FLASH) build, replacing picotool's uf2 step
(picotool.exe is blocked on the build laptop by Smart App Control).

  python -I tools/firmware/elf2uf2_ram.py in.elf out.uf2

Writes the PT_LOAD segments (physical addresses) as 256-byte UF2 blocks, family RP2040.
Refuses anything outside SRAM 0x20000000-0x20042000, so the app's loader never touches flash.
Check: converting the official v0.6-RX2 ELF reproduces the official .uf2 byte-for-byte.
"""
import struct
import sys

UF2_MAGIC0, UF2_MAGIC1, UF2_MAGIC_END = 0x0A324655, 0x9E5D5157, 0x0AB16F30
FLAG_FAMILY = 0x00002000
RP2040 = 0xE48BFF56
SRAM = (0x20000000, 0x20042000)


def load_segments(elf):
    assert elf[:4] == b"\x7fELF" and elf[4] == 1 and elf[5] == 1, "need 32-bit little-endian ELF"
    e_phoff, = struct.unpack_from("<I", elf, 28)
    e_phentsize, e_phnum = struct.unpack_from("<HH", elf, 42)
    segs = []
    for i in range(e_phnum):
        p_type, p_offset, p_vaddr, p_paddr, p_filesz, p_memsz, p_flags, p_align = \
            struct.unpack_from("<8I", elf, e_phoff + i * e_phentsize)
        if p_type == 1 and p_filesz > 0:  # PT_LOAD with file data
            segs.append((p_paddr, elf[p_offset:p_offset + p_filesz]))
    return segs


def to_pages(segs):
    pages = {}
    for addr, data in segs:
        if not (SRAM[0] <= addr and addr + len(data) <= SRAM[1]):
            raise SystemExit("segment 0x%08x+%d is outside SRAM: refusing (RAM-only image expected)" % (addr, len(data)))
        for i, b in enumerate(data):
            a = addr + i
            page = pages.setdefault(a & ~0xFF, bytearray(256))
            page[a & 0xFF] = b
    return pages


def uf2(pages):
    keys = sorted(pages)
    out = bytearray()
    for n, a in enumerate(keys):
        hdr = struct.pack("<8I", UF2_MAGIC0, UF2_MAGIC1, FLAG_FAMILY, a, 256, n, len(keys), RP2040)
        out += hdr + bytes(pages[a]) + bytes(476 - 256) + struct.pack("<I", UF2_MAGIC_END)
    return bytes(out)


def main():
    elf = open(sys.argv[1], "rb").read()
    data = uf2(to_pages(load_segments(elf)))
    open(sys.argv[2], "wb").write(data)
    print("wrote %s: %d blocks, %d bytes" % (sys.argv[2], len(data) // 512, len(data)))


if __name__ == "__main__":
    main()
