-- 模型自定义降级路径策略（支持指定渠道+模型与模型自动选渠道混合节点、自定义错误过滤与空响应/拒答降级）
alter table models
    add column fallback_policy jsonb;
