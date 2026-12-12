import type { Component } from 'vue'
import { PhBrain, PhCode, PhFlask } from '@phosphor-icons/vue'

/** 超过 1,200 tokens 的长系统提示词模板，满足 OpenAI / Anthropic 1,024+ token 的 Prompt Caching 最小前缀阈值。 */
export const LONG_CACHE_SYSTEM_TEMPLATE = `# Enterprise LLM Gateway Architecture & Operations Reference Handbook

You are a Senior Principal Distributed Systems Architect and LLM Infrastructure Engineer advising the engineering team that operates a multi-provider Enterprise LLM Gateway. Always answer clearly, concisely, and accurately based on the reference specification below. When asked follow-up questions in multi-turn conversations, keep answers focused and cite section identifiers (e.g., [SEC-2.3]) where applicable.

## [SEC-1] System Overview & Traffic Topology
The Enterprise LLM Gateway sits between internal developer tools, IDE coding agents, backend microservices, and external foundation model providers. Every incoming request enters through one of three canonical ingress endpoints:
1. OpenAI Chat Completions API: POST /v1/chat/completions (supports messages[], tools[], stream_options.include_usage, reasoning_content).
2. OpenAI Responses API: POST /v1/responses (supports instructions, typed input items, reasoning summary items, function_call / function_call_output, and structured response.completed SSE events).
3. Anthropic Messages API: POST /v1/messages (supports system blocks with cache_control breakpoints, thinking blocks, tool_use / tool_result blocks, and incremental message_start / content_block_delta / message_delta SSE events).

Internally, the gateway separates ingress protocol handling from upstream vendor execution through a Canonical Intermediate Representation (IR). When the ingress protocol matches the selected upstream channel protocol (such as OpenAI Chat to OpenAI Chat, OpenAI Responses to OpenAI Responses, or Anthropic Messages to Anthropic Messages), the gateway executes a zero-loss passthrough path that preserves vendor-specific extensions, prompt cache breakpoints, and streaming byte latency. When the ingress protocol differs from the upstream channel protocol (for example, Anthropic ingress routed to Gemini, DeepSeek, OpenAI Responses, or GLM), the gateway decodes the request into CanonicalRequest, dispatches through the corresponding vendor SDK executor, and encodes CanonicalResponse or CanonicalStreamEvent frames back into the exact ingress protocol wire format expected by the client.

## [SEC-2] Routing, Session Affinity & Prompt Caching Strategy
### [SEC-2.1] Priority & Weighted Rendezvous Hashing
Channels serving a given external model are sorted first by descending priority integer, and within the same priority tier by weighted Rendezvous (Highest Random Weight) hashing over a deterministic conversation affinity key. The affinity key combines the caller identity, canonical model name, system instructions, and first non-system user message. Because these prefix components remain invariant across turns 1, 2, 3, and beyond of a multi-turn conversation, subsequent turns are deterministically pinned to the exact same upstream channel.

### [SEC-2.2] Why Affinity Maximizes Prompt Cache Hit Rates
Foundation model providers maintain prefix-based KV-cache entries per upstream account, region, and deployment:
- Anthropic Messages API requires explicit cache_control markers ({ "type": "ephemeral" }) placed on stable prefix blocks (typically the system prompt block and the trailing boundary of the conversation history) and requires the cached prefix to exceed the minimum cacheable token threshold (typically 1,024 tokens for Claude Sonnet / Opus models and 2,048 tokens for Haiku models). Turn 1 incurs a one-time cache creation write (cache_creation_input_tokens), and subsequent turns within the TTL window read from cache (cache_read_input_tokens) at up to 90% input token discount and markedly lower Time To First Token (TTFT).
- OpenAI Chat Completions and OpenAI Responses APIs perform automatic prefix caching once the prompt prefix reaches at least 1,024 tokens, reporting hits via prompt_tokens_details.cached_tokens or input_tokens_details.cached_tokens in 128-token increments.
- DeepSeek performs automatic disk-backed context caching and reports prompt_cache_hit_tokens alongside prompt_cache_miss_tokens.
- Google Gemini reports cachedContentTokenCount inside usageMetadata and combines candidate plus thinking tokens into billed output usage.

### [SEC-2.3] Unified Token Accounting & Hit Rate Formula
To ensure consistent cost attribution and apples-to-apples dashboards across all six vendor protocols, the gateway normalizes every upstream usage payload into four mutually exclusive input/output buckets:
- uncachedInputTokens: non-cached prompt tokens billed at standard input rate.
- cacheReadTokens: prompt tokens served from upstream KV cache, billed at discounted cache-read rate.
- cacheCreationTokens: prompt tokens written into upstream cache on cold turns, billed at cache-write rate.
- outputTokens: total completion tokens including reasoning/thinking tokens where applicable.

Total input tokens are always computed as:
totalInputTokens = uncachedInputTokens + cacheReadTokens + cacheCreationTokens
And the Prompt Caching hit rate is strictly defined as:
cacheHitRate = totalInputTokens > 0 ? cacheReadTokens / totalInputTokens : 0
A healthy multi-turn agentic session with stable system instructions and tool definitions targets a cache hit rate of at least 75% (the operational baseline marker shown in observability dashboards).

## [SEC-3] Resilience, Circuit Breaking & Outbound Proxies
### [SEC-3.1] Failure Classification & Automatic Failover
When an upstream attempt encounters a transport connect error, header timeout, idle stream timeout, HTTP 401/403 authentication failure, HTTP 429 rate limit, HTTP 5xx server error, or matches an operator-defined custom circuit-breaker rule (status code + error body keyword), the gateway marks the outcome against ChannelHealth and immediately fails over to the next healthy candidate channel in the affinity order. Client-side 400 validation errors are returned directly to the caller without poisoning channel health.

### [SEC-3.2] Channel-Scoped Outbound Proxy Support
Each channel may optionally configure an independent outbound proxy URL supporting HTTP, HTTPS, SOCKS5, and SOCKS5h schemes with optional username/password authentication. Proxy credentials are encrypted at rest via AES-GCM (SecretBox) in PostgreSQL and masked in all admin API responses and logs. Each distinct proxy configuration maintains an isolated connection pool so traffic never leaks across tenants or proxy egress nodes.

## [SEC-4] Security, Auditing & Observability Standards
1. Every forwarded request and every admin Playground turn receives a unique UUID v4 trace identifier returned in the x-trace-id response header and persisted to request_logs with full attempt timelines, TTFT, total latency, token breakdown, and exact USD cost calculated to 10 decimal places.
2. Admin endpoints under /admin/** are guarded by constant-time Bearer token comparison (AdminAuthInterceptor) and never expose decrypted upstream API keys or raw proxy passwords in API responses, trace records, or Playground request header previews.
3. Structured JSON error responses always preserve the upstream HTTP status code, extracted message, and raw error payload so operators can rapidly diagnose key expirations, quota exhaustion, model mapping mismatches, or proxy connectivity issues.
4. When responding to user prompts under this handbook, keep replies crisp, factual, and well-structured.`

export interface QuickPromptPreset {
  readonly id: string
  readonly title: string
  readonly desc: string
  readonly icon: Component
  readonly fillSystem: boolean
  readonly prompt: string
}

export const QUICK_PROMPTS: readonly QuickPromptPreset[] = [
  {
    id: 'cache',
    title: '测试多轮缓存命中',
    desc: '自动填入 > 1,200 tokens 长上下文并连续追问，观察第 2 轮缓存读与命中率跃升',
    icon: PhFlask,
    fillSystem: true,
    prompt: '请用 3 条要点总结 [SEC-2] 中的路由亲和与 Prompt Caching 核心机制，每条不超过 40 字。',
  },
  {
    id: 'reasoning',
    title: '测试思考过程与 TTFT',
    desc: '发送逻辑推理题，观察首字延迟 TTFT、思考过程折叠卡与流式输出节奏',
    icon: PhBrain,
    fillSystem: false,
    prompt: '有三个箱子分别装着苹果、橘子和混合水果，但三个箱子上的标签全贴错了。你只能从一个箱子里拿出一个水果看一眼，如何一次确定三个箱子的真实内容？请先推理再给出结论。',
  },
  {
    id: 'json',
    title: '测试结构化 JSON 输出',
    desc: '要求严格 JSON 结构回复，在右侧检查器核对入口协议响应体与 Token 明细',
    icon: PhCode,
    fillSystem: false,
    prompt: '请仅输出一段合法 JSON（不要额外解释），包含字段 service、protocols（数组，列出 openai、openai_responses、anthropic）、cacheBaseline（数字 0.75）与 summary（一句中文说明）。',
  },
] as const
