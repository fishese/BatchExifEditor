"""Insert a synthetic XMP packet between scans in a progressive JPEG."""
from pathlib import Path
from struct import pack

source = Path('.tools/pme-progressive-timestamp.jpg').read_bytes()
if source[:2] != b'\xff\xd8':
    raise ValueError('Expected synthetic JPEG')
position = 2
while position + 4 <= len(source):
    if source[position] != 255:
        raise ValueError('Invalid JPEG marker')
    marker = source[position + 1]
    length = int.from_bytes(source[position + 2:position + 4], 'big')
    if length < 2 or position + 2 + length > len(source):
        raise ValueError('Invalid JPEG segment')
    position += 2 + length
    if marker != 0xda:
        continue
    while position + 1 < len(source):
        if source[position] != 255:
            position += 1
            continue
        next_byte = source[position + 1]
        if next_byte == 0 or 0xd0 <= next_byte <= 0xd7:
            position += 2
            continue
        if next_byte == 255:
            position += 1
            continue
        if next_byte == 0xd9:
            raise ValueError('Expected a JPEG with multiple scans')
        packet = b'http://ns.adobe.com/xap/1.0/\0<x:xmpmeta xmlns:x="adobe:ns:meta/"/>'
        segment = b'\xff\xe1' + pack('>H', len(packet) + 2) + packet
        Path('.tools/synthetic-progressive-postscan-xmp.jpg').write_bytes(source[:position] + segment + source[position:])
        break
    else:
        raise ValueError('Truncated scan')
    break
else:
    raise ValueError('No image scan')
