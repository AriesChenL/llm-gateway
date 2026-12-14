package com.lynn.gateway.admin.dto;

import java.util.List;

/**
 * 批量一键套用官方价格请求：
 * <ul>
 *   <li>传入 {@code models} 时，按选中官方模型名批量新建或更新；</li>
 *   <li>当 {@code syncExistingCatalog=true}（且 {@code models} 为空）时，自动扫描当前目录中所有已有模型，
 *       智能匹配官方价并补全（受 {@code overwriteExisting} 控制）。</li>
 * </ul>
 */
public record ApplyOfficialPricingRequest(
        List<String> models,
        boolean overwriteExisting,
        boolean includeAliases,
        boolean syncExistingCatalog
) {}
