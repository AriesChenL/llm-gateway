package com.lynn.gateway.admin.dto;

import jakarta.validation.constraints.Positive;

/**
 * 新建或修改 API Key。
 *
 * @param name     备注，比如这个 Key 用在哪台机器上
 * @param rpmLimit 每分钟最多多少次请求，null 表示不限
 * @param enabled  修改时传 true / false 可以启用或停用；null 表示不变
 */
public record ApiKeyRequest(String name, @Positive Integer rpmLimit, Boolean enabled) {}
