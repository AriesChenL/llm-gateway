package com.lynn.gateway.upstream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.lynn.gateway.common.GatewayException;
import com.lynn.gateway.security.AdminAuthInterceptor;
import com.lynn.gateway.security.EncryptedProxyUrlConverter;
import com.lynn.gateway.security.SecretBox;
import java.net.Proxy;
import java.util.Base64;
import org.junit.jupiter.api.Test;

class ProxyConfigTest {

    @Test
    void blanksAndNullNormalizeToDirectNull() {
        assertThat(ProxyConfig.parse(null)).isNull();
        assertThat(ProxyConfig.parse("")).isNull();
        assertThat(ProxyConfig.parse("   ")).isNull();
        assertThat(ProxyConfig.normalize("  ")).isNull();
        assertThat(ProxyConfig.mask(null)).isNull();
        assertThat(ProxyConfig.mask("")).isNull();
    }

    @Test
    void parsesAllSupportedSchemesAndNormalizesFormat() {
        ProxyConfig http = ProxyConfig.parse("  HTTP://127.0.0.1:7890/ ");
        assertThat(http).isNotNull();
        assertThat(http.scheme()).isEqualTo(ProxyConfig.Scheme.HTTP);
        assertThat(http.host()).isEqualTo("127.0.0.1");
        assertThat(http.port()).isEqualTo(7890);
        assertThat(http.username()).isNull();
        assertThat(http.password()).isNull();
        assertThat(http.canonicalUrl()).isEqualTo("http://127.0.0.1:7890");
        assertThat(http.maskedUrl()).isEqualTo("http://127.0.0.1:7890");
        assertThat(http.hostPort()).isEqualTo("127.0.0.1:7890");
        assertThat(http.toJavaProxy().type()).isEqualTo(Proxy.Type.HTTP);

        ProxyConfig https = ProxyConfig.parse("https://proxy.example.com:8443");
        assertThat(https.scheme()).isEqualTo(ProxyConfig.Scheme.HTTPS);
        assertThat(https.isHttpsProxy()).isTrue();
        assertThat(https.isSocks()).isFalse();

        ProxyConfig socks5 = ProxyConfig.parse("socks5://10.0.0.2:1080");
        assertThat(socks5.scheme()).isEqualTo(ProxyConfig.Scheme.SOCKS5);
        assertThat(socks5.isSocks()).isTrue();
        assertThat(socks5.isRemoteDnsSocks()).isFalse();
        assertThat(socks5.toJavaProxy().type()).isEqualTo(Proxy.Type.SOCKS);

        ProxyConfig socks5h = ProxyConfig.parse("SOCKS5H://[::1]:1081");
        assertThat(socks5h.scheme()).isEqualTo(ProxyConfig.Scheme.SOCKS5H);
        assertThat(socks5h.host()).isEqualTo("::1");
        assertThat(socks5h.port()).isEqualTo(1081);
        assertThat(socks5h.isRemoteDnsSocks()).isTrue();
        assertThat(socks5h.canonicalUrl()).isEqualTo("socks5h://[::1]:1081");
        assertThat(socks5h.hostPort()).isEqualTo("[::1]:1081");
    }

    @Test
    void masksPasswordsAndPreservesSpecialCharactersInCredentials() {
        ProxyConfig cfg = ProxyConfig.parse("http://alice:p%40ss+word@proxy.example.com:8080");
        assertThat(cfg.username()).isEqualTo("alice");
        assertThat(cfg.password()).isEqualTo("p@ss+word");
        assertThat(cfg.canonicalUrl()).isEqualTo("http://alice:p%40ss+word@proxy.example.com:8080");
        assertThat(cfg.maskedUrl()).isEqualTo("http://alice:****@proxy.example.com:8080");
        assertThat(cfg.toString()).isEqualTo("http://alice:****@proxy.example.com:8080");
        assertThat(cfg.toString()).doesNotContain("p@ss+word").doesNotContain("p%40ss");

        // 无密码代理原样返回，方便用户核对编辑
        assertThat(ProxyConfig.mask("http://127.0.0.1:7890")).isEqualTo("http://127.0.0.1:7890");
        assertThat(ProxyConfig.mask("socks5://alice@127.0.0.1:1080")).isEqualTo("socks5://alice@127.0.0.1:1080");
        // 带密码代理脱敏
        assertThat(ProxyConfig.mask("socks5://alice:secret@127.0.0.1:1080"))
                .isEqualTo("socks5://alice:****@127.0.0.1:1080");
    }

    @Test
    void resolveForUpdateHandlesPreserveReplaceClearAndRejectHostChangeWithMask() {
        String stored = "http://alice:real-secret@proxy.example.com:8080";

        // 1. 回传原脱敏值 → 保留原有真实密码
        assertThat(ProxyConfig.resolveForUpdate("http://alice:****@proxy.example.com:8080", stored))
                .isEqualTo(stored);

        // 2. 修改主机/端口/用户名但仍留着 **** 占位符 → 拒绝，防止凭据泄漏至新代理
        assertThatThrownBy(() -> ProxyConfig.resolveForUpdate("http://alice:****@evil.example.com:8080", stored))
                .isInstanceOf(GatewayException.class)
                .satisfies(e -> assertThat(((GatewayException) e).status()).isEqualTo(400));

        assertThatThrownBy(() -> ProxyConfig.resolveForUpdate("http://alice:****@proxy.example.com:8081", stored))
                .isInstanceOf(GatewayException.class)
                .satisfies(e -> assertThat(((GatewayException) e).status()).isEqualTo(400));

        // 3. 修改为新代理 URL → 立即更新
        assertThat(ProxyConfig.resolveForUpdate("socks5://bob:newpass@127.0.0.1:1080", stored))
                .isEqualTo("socks5://bob:newpass@127.0.0.1:1080");

        // 4. 清空为空串或 null → 切回直连 null
        assertThat(ProxyConfig.resolveForUpdate("", stored)).isNull();
        assertThat(ProxyConfig.resolveForUpdate("   ", stored)).isNull();
        assertThat(ProxyConfig.resolveForUpdate(null, stored)).isNull();
    }

    @Test
    void resolveForProbePreservesExistingWhenNullAndOverridesOrClearsOtherwise() {
        String stored = "http://alice:real-secret@proxy.example.com:8080";

        // 1. null（未传 proxyUrl 字段）→ 沿用已保存代理
        assertThat(ProxyConfig.resolveForProbe(null, stored)).isEqualTo(stored);
        assertThat(ProxyConfig.resolveForProbe(null, null)).isNull();

        // 2. 空串 / 空白 → 显式直连探测
        assertThat(ProxyConfig.resolveForProbe("", stored)).isNull();
        assertThat(ProxyConfig.resolveForProbe("   ", stored)).isNull();

        // 3. 回传脱敏掩码且主机/端口/用户名未变 → 沿用真实密码
        assertThat(ProxyConfig.resolveForProbe("http://alice:****@proxy.example.com:8080", stored))
                .isEqualTo(stored);

        // 4. 改了主机却保留 **** 掩码 → 拒绝 400
        assertThatThrownBy(() -> ProxyConfig.resolveForProbe("http://alice:****@other.example.com:8080", stored))
                .isInstanceOf(GatewayException.class)
                .satisfies(e -> assertThat(((GatewayException) e).status()).isEqualTo(400));

        // 5. 新代理地址 → 规范化后生效
        assertThat(ProxyConfig.resolveForProbe(" SOCKS5://127.0.0.1:1080/ ", stored))
                .isEqualTo("socks5://127.0.0.1:1080");
    }

    @Test
    void rejectsInvalidProxyUrlsWithBadRequest() {
        String[] badUrls = {
                "127.0.0.1:7890",
                "ftp://127.0.0.1:21",
                "socks4://127.0.0.1:1080",
                "http://:7890",
                "http:///",
                "http://127.0.0.1",
                "http://127.0.0.1:0",
                "http://127.0.0.1:65536",
                "http://127.0.0.1:99999",
                "http://127.0.0.1:abc",
                "http://127.0.0.1:7890/api",
                "http://127.0.0.1:7890?foo=bar",
                "http://127.0.0.1:7890#frag",
                "http://127.0.0.1:7890\r\nX-Inject: 1",
                "http://127.0.0.1: 7890",
                "http://:pass@127.0.0.1:7890",
                "http://user:@127.0.0.1:7890",
                "http://@127.0.0.1:7890"
        };
        for (String bad : badUrls) {
            assertThatThrownBy(() -> ProxyConfig.parse(bad))
                    .as("expected 400 for proxyUrl=%s", bad)
                    .isInstanceOf(GatewayException.class)
                    .satisfies(e -> assertThat(((GatewayException) e).status()).isEqualTo(400));
        }
    }

    @Test
    void encryptedProxyUrlConverterEncryptsAndSupportsPlaintextFallback() {
        String secret = Base64.getEncoder().encodeToString(new byte[32]);
        SecretBox box = new SecretBox(secret);
        EncryptedProxyUrlConverter converter = new EncryptedProxyUrlConverter(box);

        assertThat(converter.convertToDatabaseColumn(null)).isNull();
        assertThat(converter.convertToDatabaseColumn("  ")).isNull();
        assertThat(converter.convertToEntityAttribute(null)).isNull();

        String plain = "http://alice:super-secret@proxy.example.com:8080";
        String stored = converter.convertToDatabaseColumn(plain);
        assertThat(stored).startsWith("enc:v1:").doesNotContain("super-secret").doesNotContain("proxy.example.com");
        assertThat(converter.convertToEntityAttribute(stored)).isEqualTo(plain);

        // 兼容未加密纯文本直读与旧版无前缀密文直读
        assertThat(converter.convertToEntityAttribute("http://127.0.0.1:7890")).isEqualTo("http://127.0.0.1:7890");
        assertThat(converter.convertToEntityAttribute(box.encrypt(plain))).isEqualTo(plain);
    }

    @Test
    void adminAuthInterceptorAcceptsTenZeroDevTokenAndRejectsTooShort() {
        assertThat(new AdminAuthInterceptor("0000000000")).isNotNull();
        assertThat(new AdminAuthInterceptor("12345678")).isNotNull();
        assertThatThrownBy(() -> new AdminAuthInterceptor(""))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new AdminAuthInterceptor("        "))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new AdminAuthInterceptor("1234567"))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
