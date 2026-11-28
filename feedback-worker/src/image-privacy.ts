import { ValidationError, type AllowedMimeType } from "./validation.ts";

const ascii = new TextDecoder("latin1");
const pngRenderChunks = new Set(["IHDR", "PLTE", "IDAT", "IEND", "tRNS", "gAMA", "cHRM", "sRGB", "iCCP", "sBIT",
  "bKGD", "pHYs", "cICP", "mDCv", "cLLi", "acTL", "fcTL", "fdAT"]);
function invalid(): never { throw new ValidationError("The attached image could not be prepared for public feedback."); }

function orientation(tiff: Uint8Array): number {
  if (tiff.length < 8) return 1;
  const view = new DataView(tiff.buffer, tiff.byteOffset, tiff.byteLength);
  const order = view.getUint16(0);
  const little = order === 0x4949;
  if ((!little && order !== 0x4d4d) || view.getUint16(2, little) !== 42) return 1;
  const offset = view.getUint32(4, little);
  if (offset < 8 || offset + 2 > tiff.length) return 1;
  const count = view.getUint16(offset, little);
  if (offset + 2 + 12 * count > tiff.length) return 1;
  for (let n = 0; n < count; n++) {
    const pos = offset + 2 + n * 12;
    if (view.getUint16(pos, little) === 0x112 && view.getUint16(pos + 2, little) === 3 && view.getUint32(pos + 4, little) === 1) {
      const value = view.getUint16(pos + 8, little);
      return value >= 1 && value <= 8 ? value : 1;
    }
  }
  return 1;
}

// Only the orientation needed by viewers is copied into this new TIFF directory.
function orientationTiff(value: number): Uint8Array {
  return Uint8Array.of(77,77,0,42,0,0,0,8,0,1,1,18,0,3,0,0,0,1,0,value,0,0,0,0,0,0);
}

function pngOrientation(value: number): Uint8Array {
  const tiff = orientationTiff(value);
  const chunk = new Uint8Array(12 + tiff.length);
  const view = new DataView(chunk.buffer);
  view.setUint32(0, tiff.length);
  chunk.set([101,88,73,102], 4);
  chunk.set(tiff, 8);
  let crc = -1;
  for (const byte of chunk.subarray(4, -4)) {
    crc ^= byte;
    for (let bit = 0; bit < 8; bit++) crc = (crc >>> 1) ^ (crc & 1 ? 0xedb88320 : 0);
  }
  view.setUint32(chunk.length - 4, (crc ^ -1) >>> 0);
  return chunk;
}

export function publicImage(bytes: Uint8Array, mime: AllowedMimeType): Uint8Array {
  if (mime === "video/mp4") return bytes;
  const pieces: Uint8Array[] = [];
  let start = 0;
  function replace(from: number, to: number, replacement?: Uint8Array) {
    if (from > start) pieces.push(bytes.subarray(start, from));
    if (replacement) pieces.push(replacement);
    start = to;
  }
  function finish(end: number) {
    if (!pieces.length && start === 0) return bytes.subarray(0, end);
    pieces.push(bytes.subarray(start, end));
    const result = new Uint8Array(pieces.reduce((sum, part) => sum + part.length, 0));
    let pos = 0;
    for (const part of pieces) { result.set(part, pos); pos += part.length; }
    return result;
  }

  if (mime === "image/png") {
    const view = new DataView(bytes.buffer, bytes.byteOffset, bytes.byteLength);
    let pos = 8;
    for (let n = 0; n < 16_384 && pos + 12 <= bytes.length; n++) {
      const size = view.getUint32(pos);
      const end = pos + 12 + size;
      if (end > bytes.length) return invalid();
      const kind = ascii.decode(bytes.subarray(pos + 4, pos + 8));
      if (n === 0 && (kind !== "IHDR" || size !== 13)) return invalid();
      if (kind === "IEND") return size === 0 ? finish(end) : invalid();
      if (!pngRenderChunks.has(kind)) {
        const rotate = kind === "eXIf" ? orientation(bytes.subarray(pos + 8, end - 4)) : 1;
        replace(pos, end, rotate > 1 ? pngOrientation(rotate) : undefined);
      }
      pos = end;
    }
    return invalid();
  }

  let pos = 2;
  let scan = false;
  let segments = 0;
  while (pos < bytes.length) {
    // Skip entropy-coded runs in native code. Stuffed bytes and restart markers belong to the scan.
    const markerStart = scan ? bytes.indexOf(255, pos) : pos;
    if (markerStart < 0 || bytes[markerStart] !== 255) return invalid();
    pos = markerStart + 1;
    while (bytes[pos] === 255) pos++;
    const marker = bytes[pos++];
    if (scan && (marker === 0 || (marker >= 0xd0 && marker <= 0xd7))) continue;
    if (marker === 0xd9) return finish(pos);
    if (marker === 1) continue;
    scan = marker === 0xda;
    if (++segments > 16_384 || pos + 2 > bytes.length) return invalid();
    const size = bytes[pos]! * 256 + bytes[pos + 1]!;
    const end = pos + size;
    if (size < 2 || end > bytes.length) return invalid();
    if (marker === 0xfe || (marker >= 0xe0 && marker <= 0xef)) {
      const data = bytes.subarray(pos + 2, end);
      const tag = ascii.decode(data.subarray(0, 12));
      if (marker === 0xe0 && tag.startsWith("JFIF\0") && data.length >= 14) {
        if (data.length !== 14 || data[12] || data[13]) {
          const clean = Uint8Array.of(255,224,0,16,...data.subarray(0,12),0,0);
          replace(markerStart, end, clean);
        }
      } else if ((marker === 0xe2 && tag === "ICC_PROFILE\0") || (marker === 0xee && size === 14 && tag.startsWith("Adobe"))) {
        // Published colour-rendering data stays with the original compressed pixels.
      } else {
        const rotate = marker === 0xe1 && tag.startsWith("Exif\0\0") ? orientation(data.subarray(6)) : 1;
        const minimal = rotate > 1 ? Uint8Array.of(255,225,0,34,69,120,105,102,0,0,...orientationTiff(rotate)) : undefined;
        replace(markerStart, end, minimal);
      }
    }
    pos = end;
  }
  return invalid();
}
