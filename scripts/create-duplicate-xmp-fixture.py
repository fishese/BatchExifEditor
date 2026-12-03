"""Create a synthetic JPEG with two standard APP1 XMP packets."""
from pathlib import Path
from struct import pack

source = Path('.tools/pme-modified.jpg').read_bytes()
if source[:2] != b'\xff\xd8':
    raise ValueError('Expected synthetic JPEG')
packet = (b'http://ns.adobe.com/xap/1.0/\0'
          b'<x:xmpmeta xmlns:x="adobe:ns:meta/"/>' )
segment = b'\xff\xe1' + pack('>H', len(packet) + 2) + packet
Path('.tools/synthetic-duplicate-xmp.jpg').write_bytes(source[:2] + segment + segment + source[2:])
