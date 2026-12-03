# Read-only desktop inventory procedure

Use only explicitly supplied camera-original and OI.Share JPEG paths. Install ExifTool from a trusted source separately and verify its version. Do not run this against folders, ignored private files, or originals not specifically supplied for this task. Run each command for each explicit path; review output for location and other sensitive metadata before retaining or sharing it.

```powershell
exiftool -ver
exiftool -a -G1 -s -u -ee -api RequestAll=3 'C:\path\to\explicitly-supplied.jpg'
```

Record EXIF/XMP/IPTC capture dates and GPS, MakerNotes, thumbnail/preview and ICC information, XMP locations and post-EOI trailer presence. Inventory on its own does not establish writer preservation; compare independent before/after reports on test copies and verify trailer bytes separately. The coded-image prototype and its tests do not replace that comparison.
