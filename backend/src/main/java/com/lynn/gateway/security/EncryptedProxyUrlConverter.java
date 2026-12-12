package com.lynn.gateway.security;

import jakarta.persistence.AttributeConverter;
import jakarta.persistence.Converter;
import org.springframework.stereotype.Component;

/**
 * 渠道转发代理 URL 的列级加密转换器：
 * <ul>
 *   <li>落库时统一使用 {@link SecretBox}（AES-256-GCM）加密并带 {@code enc:v1:} 前缀，避免代理认证密码明文落盘</li>
 *   <li>读取时同时兼容 {@code enc:v1:} 密文、旧版无前缀密文与手工写入的明文代理 URL（含 {@code ://}），零升级风险</li>
 * </ul>
 */
@Component
@Converter
public class EncryptedProxyUrlConverter implements AttributeConverter<String, String> {
    static final String PREFIX = "enc:v1:";

    private final SecretBox secrets;

    public EncryptedProxyUrlConverter(SecretBox secrets) {
        this.secrets = secrets;
    }

    @Override
    public String convertToDatabaseColumn(String plain) {
        if (plain == null || plain.isBlank()) {
            return null;
        }
        return PREFIX + secrets.encrypt(plain);
    }

    @Override
    public String convertToEntityAttribute(String stored) {
        if (stored == null || stored.isBlank()) {
            return null;
        }
        if (stored.startsWith(PREFIX)) {
            return secrets.decrypt(stored.substring(PREFIX.length()));
        }
        if (stored.contains("://")) {
            return stored;
        }
        return secrets.decrypt(stored);
    }
}
