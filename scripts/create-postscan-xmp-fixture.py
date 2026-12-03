"""Insert a synthetic XMP APP1 segment after the image scan and before EOI."""
from pathlib import Path
from struct import pack

source = Path('.tools/pme-modified.jpg').read_bytes()
if source[:2] != b'\xff\xd8' or source[-2:] != b'\xff\xd9':
    raise ValueError('Expected synthetic JPEG ending in EOI')
packet = b'http://ns.adobe.com/xap/1.0/\0<x:xmpmeta xmlns:x="adobe:ns:meta/"/>'
segment = b'\xff\xe1' + pack('>H', len(packet) + 2) + packet
Path('.tools/synthetic-postscan-xmp.jpg').write_bytes(source[:-2] + segment + source[-2:])
