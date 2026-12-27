"""Capture a 24-bit Xvfb screen as RGB PNG without additional Python packages."""
import struct
import subprocess
import zlib
from pathlib import Path


def chunk(name, data):
    return struct.pack(">I", len(data)) + name + data + struct.pack(">I", zlib.crc32(name + data))


def read_screen():
    data = subprocess.check_output(["xwd", "-silent", "-root"])
    values = struct.unpack_from(">25I", data)
    start, width, height = values[0] + 12 * values[19], values[4], values[5]
    assert values[7] == 0 and values[11] == 32 and values[14] == 0xFF0000
    return data, start, width, height, values[12]


def pixel(x, y):
    data, start, width, height, stride = read_screen()
    assert 0 <= x < width and 0 <= y < height
    return struct.unpack_from("<I", data, start + stride * y + x * 4)[0] & 0xFFFFFF


def region_checksum(x, y, width, height):
    """Compare a fixed area between two frames, with no image dependencies."""
    data, start, w, h, stride = read_screen()
    assert x >= 0 and y >= 0 and x + width <= w and y + height <= h
    result = 0
    for row in range(y, y + height):
        offset = start + row * stride + x * 4
        result = zlib.crc32(data[offset:offset + width * 4], result)
    return result


def capture(path):
    data, start, width, height, stride = read_screen()
    raw = bytearray()
    for i in range(height):
        offset = start + stride * i
        row = data[offset:offset + 4 * width]
        rgb = bytearray(3 * width)
        rgb[0::3], rgb[1::3], rgb[2::3] = row[2::4], row[1::4], row[0::4]
        raw.append(0)
        raw.extend(rgb)
    Path(path).write_bytes(
        b"\x89PNG\r\n\x1a\n" + chunk(b"IHDR", struct.pack(">IIBBBBB", width, height, 8, 2, 0, 0, 0))
        + chunk(b"IDAT", zlib.compress(raw, 6)) + chunk(b"IEND", b"")
    )


if __name__ == "__main__":
    import sys
    capture(sys.argv[1])
