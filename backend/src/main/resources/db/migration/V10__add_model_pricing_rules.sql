-- 支持模型级上下文长度阶梯与分时峰谷定价规则（可空，NULL 表示标准统一定价，100% 兼容存量模型）
ALTER TABLE models ADD COLUMN IF NOT EXISTS pricing_rules JSONB;
