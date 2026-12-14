package com.lynn.gateway.observability;

/**
 * 一次发往上游请求的前缀指纹与脱敏请求快照，用于排查 Prompt Cache 命中/失效原因。
 *
 * @param systemHash     System 提示词的 12 位 SHA-256 十六进制指纹；无 system 时为 null
 * @param prefixHash     稳定会话前缀（tools + system + 首条非 system 消息）的 12 位 SHA-256 指纹
 * @param messageCount   发往上游的消息总数（含 system / instructions 条目）
 * @param requestPreview 脱敏（剔除 base64 图片数据）并按上限截断后的上游请求 JSON 快照
 */
public record TracePrefixSnapshot(
        String systemHash,
        String prefixHash,
        Integer messageCount,
        String requestPreview) {

    public static final TracePrefixSnapshot EMPTY = new TracePrefixSnapshot(null, null, null, null);
}
