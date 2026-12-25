package com.lynn.gateway.protocol.endpoint;

/** 网关转发操作类型：对话与各类非对话接口共用同一条鉴权、限流、路由、熔断与计费主链路。 */
public enum RelayOperation {
    CHAT("chat", null),
    EMBEDDING("embeddings", "openai_embeddings"),
    /** 决策模型（Jev、Gemini Decision 等）：对一段内容回答带类型的问题，只返回概率，不生成文本。 */
    DECISION("decisions", "decisions");

    private final String label;
    private final String traceProtocol;

    RelayOperation(String label, String traceProtocol) {
        this.label = label;
        this.traceProtocol = traceProtocol;
    }

    /** 报错信息里的接口名。 */
    public String label() {
        return label;
    }

    /** Trace 与指标里的协议标识；对话为 null，用入口协议自己的标识。 */
    public String traceProtocol() {
        return traceProtocol;
    }
}
