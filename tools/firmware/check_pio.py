import struct, sys
# Hand-assembled sen0325_i2s (side_set 2, no opt): side value in bits 12-11.
words = [0xE03D, 0x4804, 0x0041, 0x4804, 0xF03D, 0x5804, 0xB042,
         0x5804, 0x1047, 0x5804, 0xE03D, 0x4804, 0xA042]
blob = struct.pack("<13H", *words)
for path in sys.argv[1:]:
    data = open(path, "rb").read()
    if path.endswith(".uf2"):  # strip 32-byte headers / 256-byte payloads
        payload = b"".join(data[i + 32:i + 32 + 256] for i in range(0, len(data), 512))
        data = payload
    i = data.find(blob)
    print(path.split("/")[-1], "found at", i if i >= 0 else "NOT FOUND")
