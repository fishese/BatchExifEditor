// Local-only audit helper; caller supplies explicit copied-photo paths.
import { execFileSync } from 'node:child_process';
import { fingerprint } from '../src/jpeg-fingerprint.js';
import { auditMetadata } from '../src/metadata-audit.js';
import { jpegFrameDimensions } from '../src/jpeg-frame-dimensions.js';

export async function auditXmpSample(exiftool, inputPath, outputPath, inputBytes, outputBytes) {
  const tool = args => execFileSync(exiftool, args, { maxBuffer: 64_000_000, stdio: ['ignore', 'pipe', 'pipe'] });
  const inventory = file => JSON.parse(tool(['-a', '-G1', '-s', '-u', '-ee', '-api', 'RequestAll=3', '-json', file]).toString())[0];
  const frame = jpegFrameDimensions(inputBytes), stagedFrame = jpegFrameDimensions(outputBytes);
  if (frame.width !== stagedFrame.width || frame.height !== stagedFrame.height) throw new Error('Encoded JPEG dimensions changed');
  const [beforeImage, afterImage] = await Promise.all([fingerprint(inputPath), fingerprint(outputPath)]);
  const image = { codedSame: beforeImage.sha256 === afterImage.sha256, trailerSame: beforeImage.trailerLength === afterImage.trailerLength && beforeImage.trailerSha256 === afterImage.trailerSha256 };
  const binary = {};
  for (const tag of ['MakerNotes', 'ThumbnailImage', 'PreviewImage', 'ICC_Profile']) {
    const before = tool(['-b', `-${tag}`, inputPath]), after = tool(['-b', `-${tag}`, outputPath]);
    binary[tag] = { extracted: before.length > 0, same: before.equals(after) };
  }
  const audit = auditMetadata(inventory(inputPath), inventory(outputPath), { description: true, addedFrameDimensions: frame, verifiedBinary: { ThumbnailImage: binary.ThumbnailImage.extracted && binary.ThumbnailImage.same, PreviewImage: binary.PreviewImage.extracted && binary.PreviewImage.same } });
  const ok = image.codedSame && image.trailerSame && !Object.values(binary).some(value => !value.same) && audit.unexpected.length === 0;
  return { ok, image, binary, audit };
}
