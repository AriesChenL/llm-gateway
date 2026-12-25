package com.lynn.gateway.common;

/** 写入 PostgreSQL 前的文本清理：text / jsonb 都不接受 NUL 字符，混进一个就会让整条写入失败。 */
public final class TextSanitizer {
    private TextSanitizer() {}

    public static String stripNul(String s) {
        return s == null || s.indexOf('\0') < 0 ? s : s.replace("\0", "");
    }
}
