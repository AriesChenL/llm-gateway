import { beforeEach, describe, expect, it, vi } from 'vitest'

vi.mock('../notify', () => ({
  toast: {
    success: vi.fn(),
    error: vi.fn(),
    warning: vi.fn(),
  },
}))

import {
  adminToken,
  api,
  playgroundChat,
  playgroundChatStream,
  reportError,
  setUnauthorizedHandler,
  type PlaygroundChatRequest,
} from '../api'
import { toast } from '../notify'

const BASE_REQ: PlaygroundChatRequest = {
  model: 'gpt-4o',
  ingressProtocol: 'openai',
  stream: false,
  messages: [{ role: 'user', content: 'hello' }],
}

function sseResponse(chunks: string[]): Response {
  const encoder = new TextEncoder()
  const stream = new ReadableStream<Uint8Array>({
    start(controller) {
      for (const c of chunks) {
        controller.enqueue(encoder.encode(c))
      }
      controller.close()
    },
  })
  return new Response(stream, {
    status: 200,
    headers: { 'content-type': 'text/event-stream; charset=utf-8' },
  })
}

describe('api client & playground streaming', () => {
  beforeEach(() => {
    localStorage.clear()
    adminToken.set('admin-secret-token')
    setUnauthorizedHandler(vi.fn())
  })

  it('sends Bearer token and parses JSON responses', async () => {
    const fetchMock = vi.spyOn(globalThis, 'fetch').mockResolvedValue(
      new Response(JSON.stringify({ ok: true }), { status: 200 }),
    )

    const res = await api<{ ok: boolean }>('POST', '/models', { name: 'gpt-4o' })
    expect(res).toEqual({ ok: true })
    expect(fetchMock).toHaveBeenCalledWith(
      '/admin/models',
      expect.objectContaining({
        method: 'POST',
        headers: expect.objectContaining({
          Authorization: 'Bearer admin-secret-token',
          'Content-Type': 'application/json',
        }),
      }),
    )
  })

  it('turns network, proxy and permission failures into readable errors', async () => {
    const fetchMock = vi.spyOn(globalThis, 'fetch')
    fetchMock.mockRejectedValueOnce(new TypeError('Failed to fetch'))
    await expect(api('GET', '/channels')).rejects.toThrow('连不上网关')
    fetchMock.mockResolvedValueOnce(new Response('<html>502</html>', { status: 502 }))
    await expect(api('GET', '/channels')).rejects.toThrow('网关暂时不可用（502）')
    fetchMock.mockResolvedValueOnce(new Response(
      JSON.stringify({ error: 'insufficient_scope', message: 'token lacks required scope: keys' }), { status: 403 }))
    await expect(api('POST', '/users', {})).rejects.toThrow('需要「API Key 管理」')
  })

  it('shows save failures once and leaves read failures to the page', async () => {
    vi.mocked(toast.error).mockClear()
    vi.spyOn(globalThis, 'fetch').mockImplementation(async () => new Response(JSON.stringify({ error: 'boom' }), { status: 500 }))
    await api('GET', '/channels').catch(() => {})
    expect(toast.error).not.toHaveBeenCalled()
    const err = await api('PUT', '/models', {}).catch((e) => e)
    reportError(err)
    expect(toast.error).toHaveBeenCalledTimes(1)
  })

  it('clears admin token and triggers unauthorized handler on 401', async () => {
    const onUnauthorized = vi.fn()
    setUnauthorizedHandler(onUnauthorized)
    vi.spyOn(globalThis, 'fetch').mockResolvedValue(
      new Response(JSON.stringify({ error: 'invalid admin token' }), { status: 401 }),
    )

    await expect(api('GET', '/models')).rejects.toThrow('登录已失效，请重新登录')
    expect(adminToken.get()).toBe('')
    expect(onUnauthorized).toHaveBeenCalledTimes(1)
    expect(toast.error).toHaveBeenCalled()
  })

  it('does not clear admin token when playgroundChat gets upstream 401 with x-trace-id', async () => {
    const onUnauthorized = vi.fn()
    setUnauthorizedHandler(onUnauthorized)
    vi.spyOn(globalThis, 'fetch').mockResolvedValue(
      new Response(
        JSON.stringify({
          error: true,
          status: 401,
          errorType: 'upstream_auth_error',
          message: 'upstream key invalid',
          rawError: '{"error":"invalid_api_key"}',
          traceId: 'trace-123',
          traceStored: false,
          request: null,
          routing: null,
          timing: null,
        }),
        { status: 401, headers: { 'x-trace-id': 'trace-123' } },
      ),
    )

    const result = await playgroundChat(BASE_REQ)
    expect(result.ok).toBe(false)
    if (!result.ok) {
      expect(result.error.status).toBe(401)
      expect(result.error.traceId).toBe('trace-123')
    }
    expect(adminToken.get()).toBe('admin-secret-token')
    expect(onUnauthorized).not.toHaveBeenCalled()
  })

  it('parses meta, batched chunks, and done events from playgroundChatStream', async () => {
    const metaPayload = { traceId: 't-1', request: { method: 'POST', path: '/v1/chat/completions', headers: {}, body: {} } }
    const chunk1 = { textDelta: '你', reasoningDelta: '', sseEvent: { index: 1, elapsedMs: 10, event: null, data: '{}' } }
    const chunk2 = { textDelta: '好', reasoningDelta: '', sseEvent: { index: 2, elapsedMs: 20, event: null, data: '{}' } }
    const donePayload = {
      traceId: 't-1',
      traceStored: false,
      request: metaPayload.request,
      response: { status: 200, headers: {}, body: null, rawSseEvents: [] },
      routing: { channelId: 1, channelName: 'ch-1', upstreamProtocol: 'openai', upstreamModel: 'gpt-4o', proxyUsed: false, failoverCount: 0, attempts: [] },
      timing: { ttftMs: 10, totalMs: 30 },
      usage: { inputTokens: 10, outputTokens: 2, cacheReadTokens: 0, cacheCreationTokens: 0, reasoningTokens: 0, uncachedInputTokens: 10, totalInputTokens: 10, cacheHitRate: 0, costUsd: 0.0001 },
      assistant: { content: '你好', reasoningContent: null, finishReason: 'stop' },
    }

    // 刻意在行中间切分字节包，验证缓冲区拼接与 CRLF 处理
    vi.spyOn(globalThis, 'fetch').mockResolvedValue(
      sseResponse([
        `event: meta\r\ndata: ${JSON.stringify(metaPayload)}\r\n\r\n`,
        `event: chunk\ndata: ${JSON.stringify(chunk1).slice(0, 15)}`,
        `${JSON.stringify(chunk1).slice(15)}\n\nevent: chunk\ndata: ${JSON.stringify(chunk2)}\n\n`,
        `event: done\ndata: ${JSON.stringify(donePayload)}\n\n`,
      ]),
    )

    const onMeta = vi.fn()
    const onChunks = vi.fn()
    const onDone = vi.fn()
    const onError = vi.fn()

    await playgroundChatStream({ ...BASE_REQ, stream: true }, { onMeta, onChunks, onDone, onError })

    expect(onMeta).toHaveBeenCalledWith(metaPayload)
    expect(onChunks).toHaveBeenCalled()
    const allChunks = onChunks.mock.calls.flatMap((args) => args[0])
    expect(allChunks.map((c: { textDelta: string }) => c.textDelta).join('')).toBe('你好')
    expect(onDone).toHaveBeenCalledWith(donePayload)
    expect(onError).not.toHaveBeenCalled()
  })

  it('reports error when stream ends without terminal done/error event', async () => {
    vi.spyOn(globalThis, 'fetch').mockResolvedValue(sseResponse(['event: meta\ndata: {"traceId":"t-2","request":{}}\n\n']))

    const onError = vi.fn()
    await playgroundChatStream({ ...BASE_REQ, stream: true }, { onError })

    expect(onError).toHaveBeenCalledWith(expect.objectContaining({ status: 502 }))
  })
})
