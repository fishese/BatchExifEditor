"""Duplicate the synthetic Photoshop APP13 segment containing IPTC data."""
from pathlib import Path

source = Path('.tools/pme-iptc-time.jpg').read_bytes()
if source[:2] != b'\xff\xd8':
    raise ValueError('Expected synthetic JPEG')
position = 2
found = False
while position + 4 <= len(source):
    if source[position] != 255:
        raise ValueError('Invalid JPEG header')
    marker = source[position + 1]
    if marker == 0xda:
        break
    length = int.from_bytes(source[position + 2:position + 4], 'big')
    end = position + 2 + length
    if length < 2 or end > len(source):
        raise ValueError('Invalid JPEG segment')
    if marker == 0xed and source[position + 4:end].startswith(b'Photoshop 3.0\0'):
        Path('.tools/synthetic-duplicate-iptc.jpg').write_bytes(source[:end] + source[position:end] + source[end:])
        found = True
        break
    position = end
if not found:
    raise ValueError('No IPTC APP13 segment')
