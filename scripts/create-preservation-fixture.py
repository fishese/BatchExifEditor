"""Repository-only synthetic JPEG. Requires Pillow; reads no photo samples.

Output is test source material, never an application asset. No camera MakerNote is
invented: vendor-relative offsets cannot be validated from a made-up payload.
"""
from pathlib import Path
import struct
from PIL import ImageCms

ROOT = Path(__file__).resolve().parents[1]
OUTPUT = ROOT / 'android/app/src/androidTest/assets/synthetic-preservation.jpg'
base = (ROOT / 'test/fixtures/synthetic-baseline.jpg').read_bytes()
data = bytearray(b'II\x2a\x00\x08\x00\x00\x00')


def directory(entries):
    start = len(data)
    data.extend(struct.pack('<H', len(entries)) + bytes(12 * len(entries) + 4))
    for index, (tag, kind, count, value) in enumerate(sorted(entries)):
        if isinstance(value, int):
            raw = struct.pack('<I', value)
        elif len(value) <= 4:
            raw = value.ljust(4, b'\0')
        else:
            if len(data) % 2:
                data.append(0)
            raw = struct.pack('<I', len(data))
            data.extend(value)
        struct.pack_into('<HHI4s', data, start + 2 + index * 12, tag, kind, count, raw)
    return start


def ascii_tag(tag, text):
    value = text.encode('ascii') + b'\0'
    return tag, 2, len(value), value


def pointer(directory_offset, tag, value):
    count = struct.unpack_from('<H', data, directory_offset)[0]
    for index in range(count):
        offset = directory_offset + 2 + index * 12
        if struct.unpack_from('<H', data, offset)[0] == tag:
            struct.pack_into('<I', data, offset + 8, value)
            return
    raise ValueError('Missing pointer')


ifd0 = directory([(0x0112, 3, 1, struct.pack('<H', 6)),
                  ascii_tag(0x010f, 'Synthetic'), ascii_tag(0x0110, 'Preservation fixture'),
                  (0x8769, 4, 1, 0), (0x8825, 4, 1, 0)])
exif = directory([ascii_tag(0x9003, '2026:02:24 00:00:05'),
                  ascii_tag(0x9004, '2026:02:24 00:00:05'),
                  ascii_tag(0x9011, '+08:00'), ascii_tag(0x9012, '+08:00'),
                  ascii_tag(0x9291, '123'), ascii_tag(0x9292, '123')])
rat = lambda *values: b''.join(struct.pack('<II', numerator, denominator) for numerator, denominator in values)
gps = directory([(0, 1, 4, bytes([2, 3, 0, 0])), ascii_tag(1, 'N'),
                 (2, 5, 3, rat((1, 1), (15, 1), (0, 1))), ascii_tag(3, 'E'),
                 (4, 5, 3, rat((103, 1), (45, 1), (0, 1))),
                 ascii_tag(16, 'T'), (17, 5, 1, rat((90, 1)))])
thumbnail = directory([(0x0103, 3, 1, struct.pack('<H', 6)),
                       (0x0201, 4, 1, 0), (0x0202, 4, 1, len(base))])
pointer(ifd0, 0x8769, exif)
pointer(ifd0, 0x8825, gps)
struct.pack_into('<I', data, ifd0 + 2 + 5 * 12, thumbnail)
pointer(thumbnail, 0x0201, len(data))
data.extend(base)
profile = bytearray(ImageCms.ImageCmsProfile(ImageCms.createProfile('sRGB')).tobytes())
# Fix the profile creation date so regeneration does not depend on wall clock.
profile[24:36] = struct.pack('>6H', 2026, 1, 1, 0, 0, 0)


def segment(marker, payload):
    return bytes([255, marker]) + struct.pack('>H', len(payload) + 2) + payload


result = base[:2] + segment(0xe1, b'Exif\0\0' + data)
result += segment(0xe2, b'ICC_PROFILE\0\x01\x01' + profile) + base[2:]
result += b'PME synthetic preservation trailer\x00\xff\xd9\x01'
OUTPUT.parent.mkdir(parents=True, exist_ok=True)
OUTPUT.write_bytes(result)
print(f'Wrote synthetic test fixture ({len(result)} bytes)')
