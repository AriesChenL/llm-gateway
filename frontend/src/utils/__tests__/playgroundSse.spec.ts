import { describe, expect, it } from 'vitest'
import type { PlaygroundSseEvent } from '../../api'
import {
  MAX_STORED_SSE_EVENTS,
  compactSseEventsInPlace,
  formatSseEvents,
  isKeySseEvent,
} from '../playgroundSse'

function makeEvent(index: number, overrides: Partial<PlaygroundSseEvent> = {}): PlaygroundSseEvent {
  return {
    index,
    elapsedMs: index * 10,
    event: null,
    data: `{"delta":"chunk-${index}"}`,
    ...overrides,
  }
}

describe('playgroundSse utilities', () => {
  it('identifies head/tail, lifecycle, DONE, and usage/cache frames as key events', () => {
    expect(isKeySseEvent(makeEvent(0), 0, 100)).toBe(true)
    expect(isKeySseEvent(makeEvent(99), 99, 100)).toBe(true)
    expect(isKeySseEvent(makeEvent(50), 50, 100)).toBe(false)
    expect(isKeySseEvent(makeEvent(50, { event: 'response.completed' }), 50, 100)).toBe(true)
    expect(isKeySseEvent(makeEvent(50, { data: '[DONE]' }), 50, 100)).toBe(true)
    expect(isKeySseEvent(makeEvent(50, { data: '{"usage":{"cached_tokens":128}}' }), 50, 100)).toBe(true)
  })

  it('compacts oversized SSE logs while preserving head, middle key frames, and tail', () => {
    const events: PlaygroundSseEvent[] = []
    for (let i = 0; i < 2600; i++) {
      if (i === 500) {
        events.push(makeEvent(i, { event: 'message_delta', data: '{"usage":{"cache_read_input_tokens":512}}' }))
      } else {
        events.push(makeEvent(i))
      }
    }

    compactSseEventsInPlace(events)
    expect(events.length).toBeLessThanOrEqual(MAX_STORED_SSE_EVENTS)
    // 头部第 0 帧、中间关键帧 500、尾部最后一帧 2599 均保留
    expect(events[0].index).toBe(0)
    expect(events.some((e) => e.index === 500)).toBe(true)
    expect(events[events.length - 1].index).toBe(2599)
  })

  it('formats SSE frames into readable log text', () => {
    const text = formatSseEvents([
      makeEvent(1, { elapsedMs: 42, event: 'message_start', data: '{"type":"message_start"}' }),
      makeEvent(2, { elapsedMs: 88, data: '[DONE]' }),
    ])
    expect(text).toContain('# #001 · +42ms · event: message_start')
    expect(text).toContain('{"type":"message_start"}')
    expect(text).toContain('# #002 · +88ms\n[DONE]')
  })
})
