package com.lynn.gateway.upstream;

import com.lynn.gateway.common.GatewayException;
import java.net.URI;
import java.util.Locale;

/** 上游地址的协议 + 主机 + 端口；已保存的上游 Key 只允许发往它原来绑定的 origin。 */
public final class UpstreamOrigin {
    private UpstreamOrigin() {}

    public static boolean same(String a, String b) {
        return of(a).equals(of(b));
    }

    /** 换了主机却没有重填 Key 时拒绝，避免把旧 Key 发到新地址。 */
    public static void requireSameForStoredKey(String storedBaseUrl, String nextBaseUrl) {
        if (!same(storedBaseUrl, nextBaseUrl)) {
            throw GatewayException.badRequest("修改 Base URL 的协议、主机或端口时，请重新填写上游 API Key");
        }
    }

    private static String of(String baseUrl) {
        try {
            URI uri = URI.create(baseUrl.trim());
            String scheme = String.valueOf(uri.getScheme()).toLowerCase(Locale.ROOT);
            if (uri.getHost() == null) throw GatewayException.badRequest("baseUrl must be an http(s) URL");
            int port = uri.getPort() != -1 ? uri.getPort() : "https".equals(scheme) ? 443 : 80;
            return scheme + "://" + uri.getHost().toLowerCase(Locale.ROOT) + ":" + port;
        } catch (IllegalArgumentException e) {
            throw GatewayException.badRequest("baseUrl must be an http(s) URL");
        }
    }
}
