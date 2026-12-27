import { ApiError } from './api';

export interface ZipEntry {
  name: string;
  text: () => Promise<string>;
}

const END = 0x06054b50;
const ENTRY = 0x02014b50;
const END_SIZE = 22;
const MAX_COMMENT = 65_535;

async function view(file: Blob, from: number, size: number): Promise<DataView> {
  return new DataView(await file.slice(from, from + size).arrayBuffer());
}

/** The files in a zip archive. Reads only the ones that are asked for. */
export async function zipEntries(file: Blob): Promise<ZipEntry[]> {
  const tailAt = Math.max(0, file.size - END_SIZE - MAX_COMMENT);
  const tail = await view(file, tailAt, file.size);
  let end = tail.byteLength - END_SIZE;
  while (end >= 0 && tail.getUint32(end, true) !== END) end -= 1;
  if (end < 0) throw new ApiError(0, 'unsupported_format');

  const list = await view(file, tail.getUint32(end + 16, true), tail.getUint32(end + 12, true));
  const entries: ZipEntry[] = [];
  for (let at = 0; at + 46 <= list.byteLength && list.getUint32(at, true) === ENTRY; ) {
    const method = list.getUint16(at + 10, true);
    const size = list.getUint32(at + 20, true);
    const nameSize = list.getUint16(at + 28, true);
    const start = list.getUint32(at + 42, true);
    const name = new TextDecoder().decode(new Uint8Array(list.buffer, at + 46, nameSize));
    entries.push({ name, text: () => read(file, start, size, method) });
    at += 46 + nameSize + list.getUint16(at + 30, true) + list.getUint16(at + 32, true);
  }
  return entries;
}

async function read(file: Blob, start: number, size: number, method: number): Promise<string> {
  const header = await view(file, start, 30);
  const from = start + 30 + header.getUint16(26, true) + header.getUint16(28, true);
  const data = file.slice(from, from + size);
  if (method === 0) return data.text();
  if (method !== 8) throw new ApiError(0, 'unsupported_format');
  return new Response(data.stream().pipeThrough(new DecompressionStream('deflate-raw'))).text();
}
