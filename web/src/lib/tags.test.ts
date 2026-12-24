import { expect, it } from 'vitest';
import { tagError } from './tags';

it('names the first field that keeps the tags from being saved', () => {
  expect(tagError('Song', 'X', {})).toBeNull();
  expect(tagError(' ', '', { year: true })).toBe('Title is required');
  expect(tagError('Song', ' ', { year: true })).toBe('Artist is required');
  expect(tagError('Song', 'X', { year: true, disc: true, track: true })).toBe('Track number is not valid');
  expect(tagError('Song', 'X', { track: false, year: true, disc: true })).toBe('Disc number is not valid');
  expect(tagError('Song', 'X', { year: true })).toBe('Year is not valid');
});
