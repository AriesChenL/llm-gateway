package com.lynn.gateway.domain;

/** 统计按什么维度拆分；SQL 里的分组列只能来自这里，不拼接任何用户输入。 */
public enum StatsGroup {
    NONE("null"),
    MODEL("model"),
    CHANNEL("channel_id::text"),
    API_KEY("api_key_id::text"),
    USER("user_id::text"),
    CLIENT("coalesce(client_app, '未知客户端')");

    public final String column;

    StatsGroup(String column) {
        this.column = column;
    }
}
