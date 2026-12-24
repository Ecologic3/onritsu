/** Bytes that are letters in Windows-1250 and make no sense in Windows-1252 where they stand. */
function isCentralEuropean(bytes: Uint8Array): boolean {
  const isLetter = (b: number | undefined) =>
    b !== undefined && ((b >= 65 && b <= 90) || (b >= 97 && b <= 122) || b >= 0xc0);
  return bytes.some((b, i) => {
    // Š Ť Ž Ź š ť ž
    if (b === 0x8a || (b >= 0x8d && b <= 0x8f) || b === 0x9a || b === 0x9d || b === 0x9e) return true;
    // ł ą Ľ ľ ż, in 1252 ³ ¹ ¼ ¾ ¿
    if ([0xb3, 0xb9, 0xbc, 0xbe, 0xbf].includes(b)) return isLetter(bytes[i - 1]);
    // Č č, in 1252 È è
    return (b === 0xc8 || b === 0xe8) && 'aeiouAEIOU'.includes(String.fromCharCode(bytes[i + 1] ?? 0));
  });
}

/** The text of a file in UTF-8, UTF-16 with a mark, or a Windows code page as in crates/server lyrics.rs. */
export function decodeText(bytes: Uint8Array): string {
  if (bytes[0] === 0xff && bytes[1] === 0xfe) return new TextDecoder('utf-16le').decode(bytes);
  if (bytes[0] === 0xfe && bytes[1] === 0xff) return new TextDecoder('utf-16be').decode(bytes);
  try {
    return new TextDecoder('utf-8', { fatal: true }).decode(bytes);
  } catch {
    return new TextDecoder(isCentralEuropean(bytes) ? 'windows-1250' : 'windows-1252').decode(bytes);
  }
}
