export type NumberField = 'track' | 'disc' | 'year';

const NUMBERS: Array<[NumberField, string]> = [
  ['track', 'Track number'],
  ['disc', 'Disc number'],
  ['year', 'Year'],
];

/** Why edited tags cannot be saved, or null. `broken` has the number fields that do not hold a valid number. */
export function tagError(title: string, artist: string, broken: Partial<Record<NumberField, boolean>>): string | null {
  if (!title.trim()) return 'Title is required';
  if (!artist.trim()) return 'Artist is required';
  const number = NUMBERS.find(([field]) => broken[field]);
  return number ? `${number[1]} is not valid` : null;
}
