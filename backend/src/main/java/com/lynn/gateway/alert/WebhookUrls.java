package com.lynn.gateway.alert;

import com.lynn.gateway.common.GatewayException;
import java.net.URI;

/** Webhook 地址本身就是凭据（拿到即可冒充发消息），对外只展示到主机名。 */
public final class WebhookUrls {
    private static final String MASKED_PATH = "/****";

    private WebhookUrls() {}

    public static String mask(String url) {
        if (url == null || url.isBlank()) return url;
        try {
            URI uri = URI.create(url.trim());
            return uri.getScheme() + "://" + uri.getHost() + (uri.getPort() == -1 ? "" : ":" + uri.getPort()) + MASKED_PATH;
        } catch (IllegalArgumentException e) {
            return "****";
        }
    }

    /** 校验并返回要保存的地址；传回与原地址对应的脱敏值表示保持不变。{@code existing} 新建时为 null。 */
    public static String resolve(String requested, String existing) {
        String url = requested == null ? "" : requested.trim();
        if (existing != null && url.equals(mask(existing))) return existing;
        if (isMasked(url)) throw GatewayException.badRequest("Webhook URL 是脱敏值，请填写完整地址");
        try {
            URI uri = URI.create(url);
            String scheme = uri.getScheme();
            if ((!"http".equalsIgnoreCase(scheme) && !"https".equalsIgnoreCase(scheme))
                    || uri.getHost() == null || uri.getHost().isBlank()) {
                throw GatewayException.badRequest("Webhook URL 必须是合法的 http 或 https 地址");
            }
            return url;
        } catch (IllegalArgumentException e) {
            throw GatewayException.badRequest("Webhook URL 格式不合法");
        }
    }

    public static boolean isMasked(String url) {
        return url != null && url.trim().endsWith(MASKED_PATH);
    }
}
