package com.lynn.gateway.security;

import jakarta.persistence.AttributeConverter;
import jakarta.persistence.Converter;
import org.springframework.stereotype.Component;

/** 列级加密存储：落库时加密，实体里始终是明文。由 Spring 注入给 Hibernate 使用。 */
@Component
@Converter
public class EncryptedStringConverter implements AttributeConverter<String, String> {
    private final SecretBox secrets;

    public EncryptedStringConverter(SecretBox secrets) {
        this.secrets = secrets;
    }

    @Override
    public String convertToDatabaseColumn(String plain) {
        return plain == null ? null : secrets.encrypt(plain);
    }

    @Override
    public String convertToEntityAttribute(String stored) {
        return stored == null ? null : secrets.decrypt(stored);
    }
}
