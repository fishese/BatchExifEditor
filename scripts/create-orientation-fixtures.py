"""Generate synthetic colored JPEGs with different EXIF orientations."""
from pathlib import Path
from PIL import Image, ImageDraw

image = Image.new('RGB', (512, 256))
draw = ImageDraw.Draw(image)
for box, color in [((0, 0, 255, 127), 'red'), ((256, 0, 511, 127), 'lime'), ((0, 128, 255, 255), 'blue'), ((256, 128, 511, 255), 'yellow')]:
    draw.rectangle(box, fill=color)
for orientation in range(1, 9):
    exif = Image.Exif()
    exif[274] = orientation
    image.save(Path(f'.tools/pme-orientation-{orientation}.jpg'), quality=95, exif=exif)
