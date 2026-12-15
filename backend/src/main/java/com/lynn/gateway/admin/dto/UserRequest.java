package com.lynn.gateway.admin.dto;

import jakarta.validation.constraints.NotBlank;

/** 新建或重命名用户。 */
public record UserRequest(@NotBlank String name) {}
