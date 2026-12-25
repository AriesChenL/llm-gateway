/**
 * 接入指南与新建密钥弹窗的代码片段生成器。
 * 所有接口路径、鉴权请求头与默认值均严格对齐后端 RelayController 与各 ProtocolAdapter 的真实实现。
 */

import { INGRESS_PROTOCOL_OPTIONS, type IngressProtocolId, type IngressProtocolOption } from '../constants/protocols'

/** 接入指南覆盖的全部对外入口协议（3 套对话协议、向量与决策入口）。 */
export type IngressProtocol = IngressProtocolId | 'openai_embeddings' | 'decisions'
export type SdkLang = 'curl' | 'python' | 'node'
export type ClientApp = 'claude_code' | 'codex_cli' | 'cursor_cherry'
export type QuickKeySnippetId = 'curl' | 'claude_code' | 'codex_cli' | 'openai_sdk'
export type CodeLang = 'bash' | 'python' | 'typescript' | 'toml' | 'text' | 'json'

export interface SnippetParams {
  baseUrl: string
  model: string
  apiKey: string
}

export interface GeneratedSnippet {
  filename: string
  lang: CodeLang
  code: string
  tips?: string[]
}

export type IngressProtocolSpec = Omit<IngressProtocolOption, 'id' | 'value'> & {
  id: IngressProtocol
  value: IngressProtocol
}

export const DEFAULT_API_KEY_PLACEHOLDER = 'sk-your-api-key'
export const FALLBACK_MODELS = ['gpt-4o', 'claude-sonnet-4'] as const

const EMBEDDING_INGRESS_SPEC: IngressProtocolSpec = {
  id: 'openai_embeddings',
  value: 'openai_embeddings',
  label: 'OpenAI Embeddings',
  method: 'POST',
  path: '/v1/embeddings',
  endpoint: '/v1/embeddings',
  authHeader: 'Authorization: Bearer <KEY>',
  authNote: 'Bearer 鉴权；支持 OpenAI / 兼容中转 / GLM 直通与 Gemini 原生跨协议转译',
  useCase: 'RAG 知识库检索、语义搜索、LangChain / LlamaIndex / Dify',
}

const DECISION_INGRESS_SPEC: IngressProtocolSpec = {
  id: 'decisions',
  value: 'decisions',
  label: '决策模型',
  method: 'POST',
  path: '/v1/decisions',
  endpoint: '/v1/decisions',
  authHeader: 'Authorization: Bearer <KEY>',
  authNote: 'Bearer 鉴权；Jev、Gemini Decision 与 OpenRouter 上的决策模型用同一种写法',
  useCase: '分类、路由、审核、打分：直接拿到选项与概率，不用解析文本',
}

/** 网关实际对外暴露的 POST 转发入口（见 RelayController.java）。 */
export const INGRESS_PROTOCOLS: readonly IngressProtocolSpec[] = [
  ...INGRESS_PROTOCOL_OPTIONS,
  EMBEDDING_INGRESS_SPEC,
  DECISION_INGRESS_SPEC,
]

/** 是否处于 Vite 本地开发模式（vite.config.ts 仅代理 /admin，未代理 /v1/**）。 */
export function isDevGatewayFallback(): boolean {
  return Boolean(import.meta.env.DEV)
}

/**
 * 推断默认网关根地址（不含尾斜杠与 /v1）：
 * - 若显式配置 VITE_GATEWAY_URL 则优先使用；
 * - 本地开发模式（vite dev，5173 仅代理 /admin）默认指向同主机 8080 端口，确保复制即可跑通；
 * - 生产同源部署默认取 window.location.origin。
 */
export function getDefaultGatewayBaseUrl(): string {
  const configured = (import.meta.env.VITE_GATEWAY_URL as string | undefined)?.trim()
  if (configured) return resolveGatewayBase(configured)
  if (typeof window === 'undefined') return 'http://localhost:8080'
  if (import.meta.env.DEV) {
    const host = window.location.hostname || 'localhost'
    const formattedHost = host.includes(':') ? `[${host}]` : host
    return `http://${formattedHost}:8080`
  }
  return resolveGatewayBase(window.location.origin)
}

/** 规范化用户输入的网关地址：去掉尾斜杠与误贴的末尾 /v1，避免拼接出 /v1/v1/...。 */
export function resolveGatewayBase(raw: string): string {
  const cleaned = raw.trim().replace(/\/+$/, '')
  if (!cleaned) return getDefaultGatewayBaseUrl()
  return cleaned.replace(/\/v1$/i, '')
}

/** 对已填入的 API Key 生成掩码展示文本，用于界面预览保护；复制时仍输出完整原文。 */
export function maskPreviewKey(rawKey: string): string {
  const trimmed = rawKey.trim()
  if (!trimmed) return DEFAULT_API_KEY_PLACEHOLDER
  if (trimmed.length <= 12) return '••••••••'
  return `${trimmed.slice(0, 8)}••••••••${trimmed.slice(-4)}`
}

/** 为空目录或弹窗快速片段挑选最合适的默认模型名。 */
export function pickDefaultModel(
  catalogModels: readonly string[],
  preferFamily: 'openai' | 'anthropic' = 'openai',
): string {
  if (catalogModels.length > 0) {
    if (preferFamily === 'anthropic') {
      const claude = catalogModels.find((m) => m.toLowerCase().includes('claude'))
      if (claude) return claude
    }
    return catalogModels[0]
  }
  return preferFamily === 'anthropic' ? FALLBACK_MODELS[1] : FALLBACK_MODELS[0]
}

function normalizeParams(params: SnippetParams): { base: string; model: string; key: string } {
  return {
    base: resolveGatewayBase(params.baseUrl),
    model: params.model.trim() || FALLBACK_MODELS[0],
    key: params.apiKey.trim() || DEFAULT_API_KEY_PLACEHOLDER,
  }
}

function escDq(value: string): string {
  return value.replaceAll('\\', '\\\\').replaceAll('"', '\\"')
}

function escSq(value: string): string {
  return value.replaceAll('\\', '\\\\').replaceAll("'", "\\'")
}

function escJson(value: string): string {
  return JSON.stringify(value)
}

/** 生成「代码 SDK」模式下的多语言 × 多协议完整示例。 */
export function buildSdkSnippet(
  lang: SdkLang,
  protocol: IngressProtocol,
  params: SnippetParams,
): GeneratedSnippet {
  const { base, model, key } = normalizeParams(params)

  if (lang === 'curl') {
    if (protocol === 'openai') {
      return {
        filename: 'curl · POST /v1/chat/completions',
        lang: 'bash',
        code: [
          `curl -X POST "${escDq(base)}/v1/chat/completions" \\`,
          `  -H "Authorization: Bearer ${escDq(key)}" \\`,
          `  -H "Content-Type: application/json" \\`,
          `  -d '{`,
          `    "model": ${escJson(model)},`,
          `    "messages": [`,
          `      {"role": "user", "content": "用一句话介绍你自己"}`,
          `    ],`,
          `    "stream": true`,
          `  }'`,
        ].join('\n'),
      }
    }
    if (protocol === 'openai_responses') {
      return {
        filename: 'curl · POST /v1/responses',
        lang: 'bash',
        code: [
          `curl -X POST "${escDq(base)}/v1/responses" \\`,
          `  -H "Authorization: Bearer ${escDq(key)}" \\`,
          `  -H "Content-Type: application/json" \\`,
          `  -d '{`,
          `    "model": ${escJson(model)},`,
          `    "input": "用一句话介绍你自己"`,
          `  }'`,
        ].join('\n'),
      }
    }
    if (protocol === 'openai_embeddings') {
      return {
        filename: 'curl · POST /v1/embeddings',
        lang: 'bash',
        code: [
          `curl -X POST "${escDq(base)}/v1/embeddings" \\`,
          `  -H "Authorization: Bearer ${escDq(key)}" \\`,
          `  -H "Content-Type: application/json" \\`,
          `  -d '{`,
          `    "model": ${escJson(model)},`,
          `    "input": ["LLM Gateway 统一大模型 API 网关", "支持多协议路由与 RAG 向量检索"]`,
          `  }'`,
        ].join('\n'),
      }
    }
    if (protocol === 'decisions') {
      return {
        filename: 'curl · POST /v1/decisions',
        lang: 'bash',
        code: [
          `curl -X POST "${escDq(base)}/v1/decisions" \\`,
          `  -H "Authorization: Bearer ${escDq(key)}" \\`,
          `  -H "Content-Type: application/json" \\`,
          `  -d '{`,
          `    "model": ${escJson(model)},`,
          `    "state": "我的卡被扣了两次款，请尽快处理。",`,
          `    "questions": {`,
          `      "is_urgent": { "type": "noul", "instructions": "用户是否着急？" },`,
          `      "team": {`,
          `        "type": "choice",`,
          `        "instructions": "应该交给哪个团队？",`,
          `        "criteria": { "billing": "付款与退款", "technical": "产品使用问题" }`,
          `      }`,
          `    }`,
          `  }'`,
        ].join('\n'),
      }
    }
    return {
      filename: 'curl · POST /v1/messages',
      lang: 'bash',
      code: [
        `curl -X POST "${escDq(base)}/v1/messages" \\`,
        `  -H "x-api-key: ${escDq(key)}" \\`,
        `  -H "anthropic-version: 2023-06-01" \\`,
        `  -H "Content-Type: application/json" \\`,
        `  -d '{`,
        `    "model": ${escJson(model)},`,
        `    "max_tokens": 1024,`,
        `    "messages": [`,
        `      {"role": "user", "content": "用一句话介绍你自己"}`,
        `    ]`,
        `  }'`,
      ].join('\n'),
    }
  }

  if (lang === 'python') {
    if (protocol === 'openai') {
      return {
        filename: 'chat_completions.py',
        lang: 'python',
        code: [
          '# pip install openai',
          'from openai import OpenAI',
          '',
          'client = OpenAI(',
          `    base_url="${escDq(base)}/v1",`,
          `    api_key="${escDq(key)}",`,
          ')',
          '',
          'resp = client.chat.completions.create(',
          `    model="${escDq(model)}",`,
          '    messages=[{"role": "user", "content": "用一句话介绍你自己"}],',
          ')',
          'print(resp.choices[0].message.content)',
        ].join('\n'),
      }
    }
    if (protocol === 'openai_responses') {
      return {
        filename: 'responses_api.py',
        lang: 'python',
        code: [
          '# pip install openai',
          'from openai import OpenAI',
          '',
          'client = OpenAI(',
          `    base_url="${escDq(base)}/v1",`,
          `    api_key="${escDq(key)}",`,
          ')',
          '',
          'resp = client.responses.create(',
          `    model="${escDq(model)}",`,
          '    input="用一句话介绍你自己",',
          ')',
          'print(resp.output_text)',
        ].join('\n'),
      }
    }
    if (protocol === 'openai_embeddings') {
      return {
        filename: 'embeddings.py',
        lang: 'python',
        code: [
          '# pip install openai',
          'from openai import OpenAI',
          '',
          'client = OpenAI(',
          `    base_url="${escDq(base)}/v1",`,
          `    api_key="${escDq(key)}",`,
          ')',
          '',
          'resp = client.embeddings.create(',
          `    model="${escDq(model)}",`,
          '    input=["LLM Gateway 统一大模型 API 网关", "支持多协议路由与 RAG 向量检索"],',
          ')',
          'print(len(resp.data), "vectors, dim =", len(resp.data[0].embedding))',
        ].join('\n'),
      }
    }
    if (protocol === 'decisions') {
      return {
        filename: 'decisions.py',
        lang: 'python',
        code: [
          '# pip install typesafe-sdk',
          'from typesafe_sdk import Noul, TypeSafeClient',
          '',
          'client = TypeSafeClient(',
          `    base_url="${escDq(base)}",  # 不要带 /v1，SDK 会自动拼接 /v1/systemone`,
          `    api_key="${escDq(key)}",`,
          `    model="${escDq(model)}",`,
          ')',
          '',
          'resp = client.system_one(',
          '    state="我的卡被扣了两次款，请尽快处理。",',
          '    questions={"is_urgent": Noul(instructions="用户是否着急？")},',
          ')',
          'print(resp.nouls["is_urgent"].noul)',
        ].join('\n'),
      }
    }
    return {
      filename: 'anthropic_messages.py',
      lang: 'python',
      code: [
        '# pip install anthropic',
        'from anthropic import Anthropic',
        '',
        'client = Anthropic(',
        `    base_url="${escDq(base)}",  # 不要带 /v1，SDK 会自动拼接 /v1/messages`,
        `    api_key="${escDq(key)}",`,
        ')',
        '',
        'msg = client.messages.create(',
        `    model="${escDq(model)}",`,
        '    max_tokens=1024,',
        '    messages=[{"role": "user", "content": "用一句话介绍你自己"}],',
        ')',
        'print(msg.content[0].text)',
      ].join('\n'),
    }
  }

  // Node.js / TypeScript
  if (protocol === 'openai') {
    return {
      filename: 'chat-completions.ts',
      lang: 'typescript',
      code: [
        '// npm install openai',
        "import OpenAI from 'openai'",
        '',
        'const client = new OpenAI({',
        `  baseURL: '${escSq(base)}/v1',`,
        `  apiKey: '${escSq(key)}',`,
        '})',
        '',
        'const resp = await client.chat.completions.create({',
        `  model: '${escSq(model)}',`,
        "  messages: [{ role: 'user', content: '用一句话介绍你自己' }],",
        '})',
        'console.log(resp.choices[0]?.message?.content)',
      ].join('\n'),
    }
  }
  if (protocol === 'openai_responses') {
    return {
      filename: 'responses-api.ts',
      lang: 'typescript',
      code: [
        '// npm install openai',
        "import OpenAI from 'openai'",
        '',
        'const client = new OpenAI({',
        `  baseURL: '${escSq(base)}/v1',`,
        `  apiKey: '${escSq(key)}',`,
        '})',
        '',
        'const resp = await client.responses.create({',
        `  model: '${escSq(model)}',`,
        "  input: '用一句话介绍你自己',",
        '})',
        'console.log(resp.output_text)',
      ].join('\n'),
    }
  }
  if (protocol === 'openai_embeddings') {
    return {
      filename: 'embeddings.ts',
      lang: 'typescript',
      code: [
        '// npm install openai',
        "import OpenAI from 'openai'",
        '',
        'const client = new OpenAI({',
        `  baseURL: '${escSq(base)}/v1',`,
        `  apiKey: '${escSq(key)}',`,
        '})',
        '',
        'const resp = await client.embeddings.create({',
        `  model: '${escSq(model)}',`,
        "  input: ['LLM Gateway 统一大模型 API 网关', '支持多协议路由与 RAG 向量检索'],",
        '})',
        'console.log(resp.data.length, resp.data[0]?.embedding.length)',
      ].join('\n'),
    }
  }
  if (protocol === 'decisions') {
    return {
      filename: 'decisions.ts',
      lang: 'typescript',
      code: [
        '// npm install @typesafe-ai/sdk',
        "import { noul, TypeSafeClient } from '@typesafe-ai/sdk'",
        '',
        'const client = new TypeSafeClient({',
        `  baseURL: '${escSq(base)}', // 不要带 /v1，SDK 会自动拼接 /v1/systemone`,
        `  apiKey: '${escSq(key)}',`,
        `  defaultModel: '${escSq(model)}',`,
        '})',
        '',
        'const resp = await client.systemOne({',
        "  state: '我的卡被扣了两次款，请尽快处理。',",
        "  questions: { is_urgent: noul('用户是否着急？') },",
        '})',
        'console.log(resp.answers.is_urgent.noul)',
      ].join('\n'),
    }
  }
  return {
    filename: 'anthropic-messages.ts',
    lang: 'typescript',
    code: [
      '// npm install @anthropic-ai/sdk',
      "import Anthropic from '@anthropic-ai/sdk'",
      '',
      'const client = new Anthropic({',
      `  baseURL: '${escSq(base)}', // 不要带 /v1，SDK 会自动拼接 /v1/messages`,
      `  apiKey: '${escSq(key)}',`,
      '})',
      '',
      'const msg = await client.messages.create({',
      `  model: '${escSq(model)}',`,
      '  max_tokens: 1024,',
      "  messages: [{ role: 'user', content: '用一句话介绍你自己' }],",
      '})',
      "console.log(msg.content[0]?.type === 'text' ? msg.content[0].text : '')",
    ].join('\n'),
  }
}

/** 生成「主流客户端」模式下的配置与避坑提示。 */
export function buildClientSnippet(app: ClientApp, params: SnippetParams): GeneratedSnippet {
  const { base, model, key } = normalizeParams(params)

  if (app === 'claude_code') {
    return {
      filename: 'Claude Code · Shell 环境变量',
      lang: 'bash',
      code: [
        '# 在当前终端生效，或写入 ~/.zshrc / ~/.bashrc（也可写入 ~/.claude/settings.json 的 env）',
        `export ANTHROPIC_BASE_URL="${escDq(base)}"`,
        `export ANTHROPIC_AUTH_TOKEN="${escDq(key)}"`,
        `export ANTHROPIC_MODEL="${escDq(model)}"`,
        '',
        '# 启动 Claude Code',
        'claude',
      ].join('\n'),
      tips: [
        'ANTHROPIC_BASE_URL 填写网关根地址（不要带 /v1），客户端会自动请求 POST /v1/messages。',
        '网关 /v1/messages 同时兼容 x-api-key 与 Authorization: Bearer，ANTHROPIC_API_KEY 与 ANTHROPIC_AUTH_TOKEN 均可生效。',
        '如需调用非 Claude 上游模型，网关会自动经统一 IR 透明转译至目标渠道。',
      ],
    }
  }

  if (app === 'codex_cli') {
    return {
      filename: '~/.codex/config.toml',
      lang: 'toml',
      code: [
        `# 1. 先在终端导出密钥：export LLM_GATEWAY_API_KEY="${escDq(key)}"`,
        '# 2. 将以下配置写入 ~/.codex/config.toml',
        '',
        'model_provider = "llm_gateway"',
        `model = "${escDq(model)}"`,
        '',
        '[model_providers.llm_gateway]',
        'name = "LLM Gateway"',
        `base_url = "${escDq(base)}/v1"`,
        'env_key = "LLM_GATEWAY_API_KEY"',
        'wire_api = "responses"',
      ].join('\n'),
      tips: [
        'Codex CLI 通过 wire_api = "responses" 调用 POST /v1/responses，base_url 必须带 /v1。',
        'Windows PowerShell 可用 $env:LLM_GATEWAY_API_KEY="..." 注入环境变量后再运行 codex。',
        'model 须为后台「模型」目录中的统一名或别名，且已配置价格与可用渠道。',
      ],
    }
  }

  return {
    filename: 'Cursor & Cherry Studio · OpenAI 兼容配置',
    lang: 'text',
    code: [
      '# Cursor：Settings → Models → OpenAI API Key → 开启 Override OpenAI Base URL',
      '# Cherry Studio：设置 → 模型服务 → 新增 OpenAI 兼容提供商',
      '',
      `API Base URL : ${base}/v1`,
      `API Key      : ${key}`,
      `Model ID     : ${model}`,
      `Models API   : GET ${base}/v1/models`,
    ].join('\n'),
    tips: [
      'OpenAI 兼容客户端的 Base URL 均需带 /v1，自动请求 /v1/chat/completions 与 /v1/models。',
      '网关已实现 GET /v1/models（Bearer 鉴权），Cherry Studio 可直接一键拉取已启用渠道的模型列表。',
      'Cursor 校验自定义地址时会发送真实探测请求，请确保用户余额 > 0 且模型已定价。',
    ],
  }
}

/** 生成新建 API Key 成功弹窗里的 4 项精简可运行片段（4–8 行）。 */
export function buildQuickKeySnippet(id: QuickKeySnippetId, params: SnippetParams): GeneratedSnippet {
  const { base, model, key } = normalizeParams(params)

  if (id === 'curl') {
    return {
      filename: 'curl · /v1/chat/completions',
      lang: 'bash',
      code: [
        `curl -X POST "${escDq(base)}/v1/chat/completions" \\`,
        `  -H "Authorization: Bearer ${escDq(key)}" \\`,
        `  -H "Content-Type: application/json" \\`,
        `  -d '{"model":${escJson(model)},"messages":[{"role":"user","content":"Hello"}]}'`,
      ].join('\n'),
    }
  }

  if (id === 'claude_code') {
    return {
      filename: 'Claude Code · 终端环境变量',
      lang: 'bash',
      code: [
        `export ANTHROPIC_BASE_URL="${escDq(base)}"`,
        `export ANTHROPIC_AUTH_TOKEN="${escDq(key)}"`,
        `export ANTHROPIC_MODEL="${escDq(model)}"`,
        'claude',
      ].join('\n'),
    }
  }

  if (id === 'codex_cli') {
    return {
      filename: '~/.codex/config.toml',
      lang: 'toml',
      code: [
        `# export LLM_GATEWAY_API_KEY="${escDq(key)}"`,
        'model_provider = "llm_gateway"',
        `model = "${escDq(model)}"`,
        '',
        '[model_providers.llm_gateway]',
        `base_url = "${escDq(base)}/v1"`,
        'env_key = "LLM_GATEWAY_API_KEY"',
        'wire_api = "responses"',
      ].join('\n'),
    }
  }

  return {
    filename: 'OpenAI Python SDK',
    lang: 'python',
    code: [
      'from openai import OpenAI',
      '',
      `client = OpenAI(base_url="${escDq(base)}/v1", api_key="${escDq(key)}")`,
      'resp = client.chat.completions.create(',
      `    model="${escDq(model)}",`,
      '    messages=[{"role": "user", "content": "Hello"}],',
      ')',
      'print(resp.choices[0].message.content)',
    ].join('\n'),
  }
}
