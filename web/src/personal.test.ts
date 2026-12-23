import { afterEach, describe, expect, it } from 'vitest';
import { forget, inward, learn, outward, outwardBody, outwardPath } from './personal';

describe('your own markets', () => {
  afterEach(forget);

  it('changes nothing until your markets are known', () => {
    expect(outwardPath('/api/sandbox/TCS/dials')).toBe('/api/sandbox/TCS/dials');
    expect(inward({ symbol: 'TCS~K3F9A2X' })).toEqual({ symbol: 'TCS~K3F9A2X' });
  });

  it('sends your copy of a practice share and leaves shared markets alone', () => {
    learn({ tag: 'K3F9A2X', symbols: ['TCS~K3F9A2X', 'INFY~K3F9A2X'] });
    expect(outward('TCS')).toBe('TCS~K3F9A2X');
    expect(outward('NIFTY50')).toBe('NIFTY50');
    expect(outwardPath('/api/past/TCS/film?from=1&symbol=INFY')).toBe('/api/past/TCS~K3F9A2X/film?from=1&symbol=INFY%7EK3F9A2X');
    expect(outwardBody({ symbol: 'INFY', rule: { type: 'DIP' }, legs: [{ symbol: 'TCS' }] }))
      .toEqual({ symbol: 'INFY~K3F9A2X', rule: { type: 'DIP' }, legs: [{ symbol: 'TCS~K3F9A2X' }] });
  });

  it('shows your copy by its plain name, in values, keys and text', () => {
    learn({ tag: 'K3F9A2X', symbols: ['TCS~K3F9A2X'] });
    expect(inward({ symbol: 'TCS~K3F9A2X', prices: { 'TCS~K3F9A2X': [1] }, debrief: 'TCS~K3F9A2X fell 3%.' }))
      .toEqual({ symbol: 'TCS', prices: { TCS: [1] }, debrief: 'TCS fell 3%.' });
    expect(inward({ symbol: 'TCS~OTHER12' })).toEqual({ symbol: 'TCS~OTHER12' });
  });
});
