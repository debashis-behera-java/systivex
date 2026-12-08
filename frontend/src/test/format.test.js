import { describe, expect, it } from 'vitest';
import { formatAge, formatInstant, pluralize, prettyJson, shortId, titleCaseType } from '../lib/format.js';

describe('formatAge', () => {
  const base = Date.parse('2026-10-14T09:50:00Z');

  it('describes elapsed time from the supplied reference', () => {
    expect(formatAge(base, base + 5_000)).toBe('just now');
    expect(formatAge(base, base + 30_000)).toBe('30s ago');
    expect(formatAge(base, base + 120_000)).toBe('2m ago');
    expect(formatAge(base, base + 7_200_000)).toBe('2h ago');
  });

  it('does not present a future timestamp as an elapsed age', () => {
    expect(formatAge(base, base - 2_000)).toBe('timestamp in the future');
    expect(formatAge('not-a-timestamp', base)).toBe('unknown age');
  });
});
describe('titleCaseType', () => {
  it('converts normal, underscored, and dashed strings to title case', () => {
    expect(titleCaseType('gateway')).toBe('Gateway');
    expect(titleCaseType('EDGE_SENSOR_NODE')).toBe('Edge Sensor Node');
    expect(titleCaseType('edge-sensor')).toBe('Edge-sensor');
  });

  it('returns Unknown for empty or nullish values', () => {
    expect(titleCaseType('')).toBe('Unknown');
    expect(titleCaseType(null)).toBe('Unknown');
    expect(titleCaseType(undefined)).toBe('Unknown');
  });
});

describe('formatInstant', () => {
  it('formats valid ISO timestamps into readable UTC strings', () => {
    expect(formatInstant('2026-10-14T09:50:00Z')).toBe('2026-10-14 09:50:00 UTC');
    expect(formatInstant('2026-10-14T09:50:00.123Z')).toBe('2026-10-14 09:50:00.123 UTC');
  });

  it('returns an em dash for empty or nullish values', () => {
    expect(formatInstant('')).toBe('—');
    expect(formatInstant(null)).toBe('—');
    expect(formatInstant(undefined)).toBe('—');
  });

  it('returns the original string for invalid date inputs', () => {
    expect(formatInstant('not-a-valid-date')).toBe('not-a-valid-date');
  });
});



describe('prettyJson', () => {
  it('formats ordinary objects with two-space indentation', () => {
    expect(prettyJson({ status: 'ok', count: 2 })).toBe(
      JSON.stringify({ status: 'ok', count: 2 }, null, 2)
    );
  });

  it('returns an em dash for null, undefined, and non-serializable values', () => {
    expect(prettyJson(null)).toBe('—');
    expect(prettyJson(undefined)).toBe('—');
    expect(prettyJson(() => {})).toBe('—');

    const circular = { name: 'twin' };
    circular.self = circular;
    expect(prettyJson(circular)).toBe('—');
  });
});

describe('shortId', () => {
  it('keeps short identifiers unchanged and truncates identifiers longer than 14 characters', () => {
    expect(shortId('twin-123')).toBe('twin-123');
    expect(shortId('12345678901234')).toBe('12345678901234');
    expect(shortId('1234567890abcdef1234')).toBe('12345678…1234');
  });

  it('returns an empty string for empty or nullish values', () => {
    expect(shortId('')).toBe('');
    expect(shortId(null)).toBe('');
    expect(shortId(undefined)).toBe('');
  });
});

describe('pluralize', () => {
  it('uses singular for count 1 and default plural otherwise', () => {
    expect(pluralize(1, 'node')).toBe('1 node');
    expect(pluralize(0, 'node')).toBe('0 nodes');
    expect(pluralize(5, 'node')).toBe('5 nodes');
  });

  it('supports a custom plural form', () => {
    expect(pluralize(1, 'entity', 'entities')).toBe('1 entity');
    expect(pluralize(3, 'entity', 'entities')).toBe('3 entities');
  });
});
