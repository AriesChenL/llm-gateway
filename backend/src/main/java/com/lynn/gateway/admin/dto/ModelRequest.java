package com.lynn.gateway.admin.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.PositiveOrZero;
import java.math.BigDecimal;
import java.util.List;

/**
 * 新建或整体更新一个对外模型。四个价格（美元 / 百万 token）要么都填、要么都不填；不填表示未定价，调用会被拒绝。
 *
 * @param aliases 客户端别名，调用方用别名请求时按这个模型处理
 */
public record ModelRequest(
        @NotBlank String name,
        @PositiveOrZero BigDecimal inputPrice,
        @PositiveOrZero BigDecimal outputPrice,
        @PositiveOrZero BigDecimal cacheReadPrice,
        @PositiveOrZero BigDecimal cacheWritePrice,
        List<String> aliases) {}
