"""Generate a synthetic JPEG with TIFF tag 700 and separate APP1 XMP."""
from pathlib import Path
import struct

source = Path('test/fixtures/synthetic-baseline.jpg').read_bytes()
packet = lambda name: ('<x:xmpmeta xmlns:x="adobe:ns:meta/">'
    '<rdf:RDF xmlns:rdf="http://www.w3.org/1999/02/22-rdf-syntax-ns#">'
    '<rdf:Description rdf:about="" xmlns:xmp="http://ns.adobe.com/xap/1.0/" '
    f'xmp:CreatorTool="{name}"/></rdf:RDF></x:xmpmeta>').encode()
tiff_xmp, app_xmp = packet('tiff-location'), packet('app1-location')
entry = lambda tag, typ, count, value: struct.pack('<HHII', tag, typ, count, value)
# TIFF header, IFD0 with tag 700 and ExifIFD pointer, ExifIFD with capture time.
ifd0 = struct.pack('<H', 2) + entry(700, 1, len(tiff_xmp), 76) + entry(0x8769, 4, 1, 38) + struct.pack('<I', 0)
exif_ifd = struct.pack('<H', 1) + entry(0x9003, 2, 20, 56) + struct.pack('<I', 0)
tiff = b'II' + struct.pack('<HI', 42, 8) + ifd0 + exif_ifd + b'2024:01:02 03:04:05\0' + tiff_xmp
def app1(payload):
    return b'\xff\xe1' + struct.pack('>H', len(payload) + 2) + payload
data = source[:2] + app1(b'Exif\0\0' + tiff) + app1(b'http://ns.adobe.com/xap/1.0/\0' + app_xmp) + source[2:]
Path('.tools/synthetic-dual-xmp.jpg').write_bytes(data)
