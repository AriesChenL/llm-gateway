package com.lynn.gateway.upstream;

import com.lynn.gateway.common.GatewayException;
import java.io.ByteArrayOutputStream;
import java.net.InetSocketAddress;
import java.net.Proxy;
import java.net.URI;
import java.net.URISyntaxException;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.Objects;
import org.jetbrains.annotations.NotNull;
import java.util.regex.Pattern;

/**
 * 渠道出站转发代理配置值对象。
 *
 * <p>支持 {@code http://}、{@code https://}、{@code socks5://}、{@code socks5h://} 协议，
 * 可选带用户名/密码（如 {@code http://user:pass@host:8080}、{@code socks5://user:pass@host:1080}）。
 * 对外返回与日志输出时始终通过 {@link #maskedUrl()} 隐藏代理密码。
 */
public record ProxyConfig(Scheme scheme, String host, int port, String username, String password) {

    /** 脱敏展示及编辑回传识别用的密码占位符。 */
    public static final String MASKED_PASSWORD = "****";

    private static final Pattern CONTROL_OR_SPACE = Pattern.compile("[\\s\\x00-\\x1F\\x7F]");
    private static final Pattern FALLBACK_USERINFO_PASSWORD =
            Pattern.compile("^([a-zA-Z0-9+.-]+://[^/@:]+:)[^/@]*(@.*)$");

    public enum Scheme {
        HTTP("http"),
        HTTPS("https"),
        SOCKS5("socks5"),
        SOCKS5H("socks5h");

        private final String id;

        Scheme(String id) {
            this.id = id;
        }

        public String id() {
            return id;
        }

        public static Scheme fromString(String raw) {
            if (raw == null) return null;
            return switch (raw.toLowerCase(Locale.ROOT)) {
                case "http" -> HTTP;
                case "https" -> HTTPS;
                case "socks5" -> SOCKS5;
                case "socks5h" -> SOCKS5H;
                default -> null;
            };
        }
    }

    public ProxyConfig {
        Objects.requireNonNull(scheme, "scheme");
        if (host == null || host.isBlank()) {
            throw GatewayException.badRequest("代理地址缺少有效主机名");
        }
        if (port < 1 || port > 65535) {
            throw GatewayException.badRequest("代理端口必须在 1-65535 之间");
        }
        if (password != null && (username == null || username.isEmpty())) {
            throw GatewayException.badRequest("代理认证缺少用户名");
        }
    }

    /**
     * 解析并严格校验代理 URL；{@code null} 或空白字符串返回 {@code null}（代表直连）。
     * 格式非法时抛出 {@link GatewayException}（HTTP 400）。
     */
    public static ProxyConfig parse(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String trimmed = raw.trim();
        if (CONTROL_OR_SPACE.matcher(trimmed).find()) {
            throw GatewayException.badRequest("代理地址不能包含空格或控制字符");
        }
        int schemeSep = trimmed.indexOf("://");
        if (schemeSep <= 0) {
            throw GatewayException.badRequest(
                    "代理地址格式无效，请以 http://、https://、socks5:// 或 socks5h:// 开头（如 http://127.0.0.1:7890）");
        }

        String rawScheme = trimmed.substring(0, schemeSep);
        Scheme scheme = Scheme.fromString(rawScheme);
        if (scheme == null) {
            throw GatewayException.badRequest(
                    "不支持的代理协议 \"" + rawScheme + "\"，仅支持 http://、https://、socks5://、socks5h://");
        }

        URI uri;
        try {
            uri = new URI(trimmed);
        } catch (URISyntaxException e) {
            throw GatewayException.badRequest("代理地址格式无效，请检查主机名、端口（1-65535）及认证信息编码");
        }

        String path = uri.getRawPath();
        if (path != null && !path.isEmpty() && !"/".equals(path)) {
            throw GatewayException.badRequest("代理地址不应包含路径，请填写类似 http://127.0.0.1:7890 的格式");
        }
        if (uri.getRawQuery() != null || uri.getRawFragment() != null) {
            throw GatewayException.badRequest("代理地址不应包含查询参数或锚点");
        }

        String rawHost = uri.getHost();
        if (rawHost == null || rawHost.isBlank()) {
            throw GatewayException.badRequest("代理地址缺少有效主机名（host）");
        }
        String host = stripIpv6Brackets(rawHost);
        if (host.isBlank()) {
            throw GatewayException.badRequest("代理地址缺少有效主机名（host）");
        }

        int port = uri.getPort();
        if (port == -1) {
            throw GatewayException.badRequest("代理地址缺少端口号，请填写 1-65535 范围内的端口（如 http://127.0.0.1:7890）");
        }
        if (port < 1 || port > 65535) {
            throw GatewayException.badRequest("代理端口必须在 1-65535 之间");
        }

        String username = null;
        String password = null;
        String rawUserInfo = uri.getRawUserInfo();
        if (rawUserInfo != null) {
            if (rawUserInfo.isEmpty()) {
                throw GatewayException.badRequest("代理认证信息不能为空，无认证请去掉 @ 符号");
            }
            int colon = rawUserInfo.indexOf(':');
            if (colon >= 0) {
                String rawUser = rawUserInfo.substring(0, colon);
                String rawPass = rawUserInfo.substring(colon + 1);
                if (rawUser.isEmpty()) {
                    throw GatewayException.badRequest("代理认证缺少用户名");
                }
                if (rawPass.isEmpty()) {
                    throw GatewayException.badRequest("代理认证密码不能为空，无密码请省略冒号");
                }
                username = percentDecode(rawUser);
                password = percentDecode(rawPass);
            } else {
                username = percentDecode(rawUserInfo);
                if (username.isEmpty()) {
                    throw GatewayException.badRequest("代理认证缺少用户名");
                }
            }
        }

        return new ProxyConfig(scheme, host, port, username, password);
    }

    /** 校验并规范化代理 URL；空串/null 返回 null（直连）。 */
    public static String normalize(String raw) {
        ProxyConfig cfg = parse(raw);
        return cfg == null ? null : cfg.canonicalUrl();
    }

    /**
     * 对代理 URL 做展示脱敏：
     * <ul>
     *   <li>直连（null/空）返回 null</li>
     *   <li>无密码代理（如 {@code http://127.0.0.1:7890}）原样返回</li>
     *   <li>带密码代理（如 {@code http://alice:secret@proxy:8080}）返回 {@code http://alice:****@proxy:8080}</li>
     * </ul>
     */
    public static String mask(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            ProxyConfig cfg = parse(raw);
            return cfg == null ? null : cfg.maskedUrl();
        } catch (GatewayException ignored) {
            // 兜底防泄漏：即使历史上存在非常规字符串，也不允许原样暴露密码段
            return FALLBACK_USERINFO_PASSWORD.matcher(raw.trim()).replaceFirst("$1" + MASKED_PASSWORD + "$2");
        }
    }

    /**
     * 编辑/更新或编辑态探测时的代理合并语义：
     * <ul>
     *   <li>{@code requested} 为 null 或空白：清空代理切回直连（返回 null）</li>
     *   <li>{@code requested} 为原脱敏值（密码为 {@code ****} 且协议/主机/端口/用户名与已保存代理一致）：保留原有加密凭据</li>
     *   <li>{@code requested} 含 {@code ****} 但修改了协议/主机/端口/用户名：拒绝并提示重新填写密码，防止将旧密码误发到新主机</li>
     *   <li>其他合法 URL：规范化后更新为新代理</li>
     * </ul>
     */
    public static String resolveForUpdate(String requested, String existing) {
        if (requested == null || requested.isBlank()) {
            return null;
        }
        ProxyConfig reqCfg = parse(requested);
        if (MASKED_PASSWORD.equals(reqCfg.password()) && existing != null && !existing.isBlank()) {
            ProxyConfig existingCfg = parse(existing);
            if (existingCfg != null && existingCfg.hasPassword()) {
                if (existingCfg.maskedUrl().equals(reqCfg.maskedUrl())) {
                    return existingCfg.canonicalUrl();
                }
                throw GatewayException.badRequest("修改代理协议、主机、端口或用户名时，请重新填写完整的代理密码");
            }
        }
        return reqCfg.canonicalUrl();
    }

    /**
     * 后台探测上游模型列表时的代理合并语义：
     * <ul>
     *   <li>{@code requested == null}：请求体未传该字段，沿用渠道已保存代理</li>
     *   <li>{@code requested} 为空白字符串：显式按直连探测（返回 null）</li>
     *   <li>其他取值：按 {@link #resolveForUpdate} 解析（支持脱敏占位回填已保存密码）</li>
     * </ul>
     */
    public static String resolveForProbe(String requested, String existing) {
        if (requested == null) {
            return existing;
        }
        if (requested.isBlank()) {
            return null;
        }
        return resolveForUpdate(requested, existing);
    }

    public boolean hasCredentials() {
        return username != null && !username.isEmpty();
    }

    public boolean hasPassword() {
        return password != null && !password.isEmpty();
    }

    public boolean isHttpsProxy() {
        return scheme == Scheme.HTTPS;
    }

    public boolean isSocks() {
        return scheme == Scheme.SOCKS5 || scheme == Scheme.SOCKS5H;
    }

    public boolean isRemoteDnsSocks() {
        return scheme == Scheme.SOCKS5H;
    }

    /** 构造标准 {@link java.net.Proxy}（主机不立即 DNS 解析，由底层连接时解析）。 */
    public Proxy toJavaProxy() {
        Proxy.Type type = isSocks() ? Proxy.Type.SOCKS : Proxy.Type.HTTP;
        return new Proxy(type, InetSocketAddress.createUnresolved(host, port));
    }

    /** 仅返回 {@code host:port}（IPv6 自动带方括号），适合表格或摘要展示。 */
    public String hostPort() {
        return formattedHost() + ":" + port;
    }

    /** 规范化完整代理 URL（含真实凭据，仅限加密落库或内部调用使用）。 */
    public String canonicalUrl() {
        StringBuilder sb = new StringBuilder();
        sb.append(scheme.id()).append("://");
        if (username != null) {
            sb.append(percentEncodeUserInfo(username));
            if (password != null) {
                sb.append(':').append(percentEncodeUserInfo(password));
            }
            sb.append('@');
        }
        sb.append(formattedHost()).append(':').append(port);
        return sb.toString();
    }

    /** 脱敏后的代理 URL（密码替换为 {@code ****}；无密码时与 {@link #canonicalUrl()} 相同）。 */
    public String maskedUrl() {
        StringBuilder sb = new StringBuilder();
        sb.append(scheme.id()).append("://");
        if (username != null) {
            sb.append(percentEncodeUserInfo(username));
            if (password != null) {
                sb.append(':').append(MASKED_PASSWORD);
            }
            sb.append('@');
        }
        sb.append(formattedHost()).append(':').append(port);
        return sb.toString();
    }

    /** 日志输出始终脱敏，绝不暴露明文代理密码。 */
    @Override
    public @NotNull String toString() {
        return maskedUrl();
    }

    private String formattedHost() {
        return host.contains(":") && !host.startsWith("[") ? "[" + host + "]" : host;
    }

    private static String stripIpv6Brackets(String rawHost) {
        if (rawHost.startsWith("[") && rawHost.endsWith("]") && rawHost.length() > 2) {
            return rawHost.substring(1, rawHost.length() - 1);
        }
        return rawHost;
    }

    /** 按 RFC 3986 做 UTF-8 百分号解码（不把 '+' 误转为空格，保护含 '+' 的代理密码）。 */
    private static String percentDecode(String input) {
        if (input.indexOf('%') < 0) {
            return input;
        }
        ByteArrayOutputStream out = new ByteArrayOutputStream(input.length());
        for (int i = 0; i < input.length(); i++) {
            char c = input.charAt(i);
            if (c == '%') {
                if (i + 2 >= input.length()) {
                    throw GatewayException.badRequest("代理认证信息的百分号转义格式无效");
                }
                int hi = Character.digit(input.charAt(i + 1), 16);
                int lo = Character.digit(input.charAt(i + 2), 16);
                if (hi < 0 || lo < 0) {
                    throw GatewayException.badRequest("代理认证信息的百分号转义格式无效");
                }
                out.write((hi << 4) | lo);
                i += 2;
            } else {
                byte[] utf8 = String.valueOf(c).getBytes(StandardCharsets.UTF_8);
                out.writeBytes(utf8);
            }
        }
        return out.toString(StandardCharsets.UTF_8);
    }

    /** 编码 userinfo 中的用户名或密码段，确保 '@', ':', '/', '?', '#', '%' 等字符安全往返 URI。 */
    private static String percentEncodeUserInfo(String value) {
        byte[] bytes = value.getBytes(StandardCharsets.UTF_8);
        StringBuilder sb = new StringBuilder(bytes.length);
        for (byte b : bytes) {
            int c = b & 0xFF;
            if (isSafeUserInfoChar(c)) {
                sb.append((char) c);
            } else {
                sb.append('%');
                sb.append(Character.toUpperCase(Character.forDigit((c >> 4) & 0xF, 16)));
                sb.append(Character.toUpperCase(Character.forDigit(c & 0xF, 16)));
            }
        }
        return sb.toString();
    }

    private static boolean isSafeUserInfoChar(int c) {
        return (c >= 'A' && c <= 'Z')
                || (c >= 'a' && c <= 'z')
                || (c >= '0' && c <= '9')
                || c == '-' || c == '.' || c == '_' || c == '~'
                || c == '!' || c == '$' || c == '&' || c == '\''
                || c == '(' || c == ')' || c == '*' || c == '+'
                || c == ',' || c == ';' || c == '=';
    }
}
