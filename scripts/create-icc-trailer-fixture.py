"""Generate an sRGB ICC profile for an isolated JPEG-preservation fixture."""
from pathlib import Path
from PIL import ImageCms

profile = ImageCms.ImageCmsProfile(ImageCms.createProfile('sRGB')).tobytes()
if len(profile) < 128:
    raise ValueError('Incomplete ICC profile')
Path('.tools/synthetic-srgb.icc').write_bytes(profile)
