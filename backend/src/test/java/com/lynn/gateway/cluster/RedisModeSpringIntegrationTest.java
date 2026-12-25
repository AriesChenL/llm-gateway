package com.lynn.gateway.cluster;

import static org.assertj.core.api.Assertions.assertThat;

import com.lynn.gateway.alert.AlertCooldownStore;
import com.lynn.gateway.alert.RedisAlertCooldownStore;
import com.lynn.gateway.breaker.ChannelHealthBackend;
import com.lynn.gateway.breaker.ChannelLatencyStore;
import com.lynn.gateway.breaker.RedisChannelHealthBackend;
import com.lynn.gateway.breaker.RedisChannelLatencyStore;
import com.lynn.gateway.ratelimit.RateLimitStore;
import com.lynn.gateway.ratelimit.RedisRateLimitStore;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.cache.CacheManager;
import org.springframework.cache.caffeine.CaffeineCacheManager;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.postgresql.PostgreSQLContainer;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * 验证在配置 {@code gateway.redis.url} 时，Spring 容器完整装配全部 Redis 多实例组件且无 Bean 冲突，
 * 且 {@code /actuator/health} 包含 {@code gatewayRedisHealthIndicator} 并上报 UP。
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
                "gateway.secret=MDEyMzQ1Njc4OWFiY2RlZjAxMjM0NTY3ODlhYmNkZWY=",
                "gateway.admin-token=admin-token-for-redis-tests",
                "management.endpoint.health.show-details=always"
        })
@Import(RedisModeSpringIntegrationTest.Containers.class)
class RedisModeSpringIntegrationTest {

    @SuppressWarnings("resource")
    static final GenericContainer<?> REDIS = new GenericContainer<>("redis:7")
            .withExposedPorts(6379);

    static {
        REDIS.start();
    }

    @DynamicPropertySource
    static void redisProps(DynamicPropertyRegistry registry) {
        registry.add("gateway.redis.url", () -> "redis://" + REDIS.getHost() + ":" + REDIS.getMappedPort(6379));
    }

    @TestConfiguration(proxyBeanMethods = false)
    static class Containers {
        @Bean
        @ServiceConnection
        PostgreSQLContainer postgres() {
            return new PostgreSQLContainer("postgres:16");
        }
    }

    @LocalServerPort int port;
    @Autowired RateLimitStore rateLimitStore;
    @Autowired ChannelHealthBackend channelHealthBackend;
    @Autowired ChannelLatencyStore channelLatencyStore;
    @Autowired AlertCooldownStore alertCooldownStore;
    @Autowired ClusterBroadcaster clusterBroadcaster;
    @Autowired JsonMapper json;
    @Autowired CacheManager caches;

    @Test
    void wiresRedisBackendsAndReportsRedisHealthUp() throws Exception {
        assertThat(rateLimitStore).isInstanceOf(RedisRateLimitStore.class);
        assertThat(channelHealthBackend).isInstanceOf(RedisChannelHealthBackend.class);
        assertThat(channelLatencyStore).isInstanceOf(RedisChannelLatencyStore.class);
        assertThat(alertCooldownStore).isInstanceOf(RedisAlertCooldownStore.class);
        assertThat(clusterBroadcaster).isInstanceOf(RedisClusterBroadcaster.class);

        HttpResponse<String> res;
        try (HttpClient http = HttpClient.newHttpClient()) {
            res = http.send(
                    HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/actuator/health")).GET().build(),
                    HttpResponse.BodyHandlers.ofString());
        }
        assertThat(res.statusCode()).isEqualTo(200);
        JsonNode root = json.readTree(res.body());
        assertThat(root.path("status").asString()).isEqualTo("UP");
        assertThat(root.path("components").path("gatewayRedis").path("status").asString()).isEqualTo("UP");
    }

    /** 只检查装配不够：目录缓存曾被自动换成 Redis 缓存，组件全部就绪，但每个请求都是 500。 */
    @Test
    void requestsActuallyGoThroughInRedisMode() throws Exception {
        assertThat(caches).isInstanceOf(CaffeineCacheManager.class);
        try (HttpClient http = HttpClient.newHttpClient()) {
            long user = admin(http, "/admin/users", "{\"name\":\"u\"}").path("id").asLong();
            String key = admin(http, "/admin/users/" + user + "/keys", "{\"name\":\"k\",\"rpmLimit\":10}").path("key").asString();
            for (int i = 0; i < 2; i++) { // 第二次走缓存
                HttpResponse<String> res = http.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/v1/chat/completions"))
                        .header("Authorization", "Bearer " + key)
                        .POST(HttpRequest.BodyPublishers.ofString("{\"model\":\"nope\",\"messages\":[]}")).build(),
                        HttpResponse.BodyHandlers.ofString());
                assertThat(res.statusCode()).as(res.body()).isEqualTo(404);
                assertThat(res.body()).contains("not");
            }
        }
    }

    private JsonNode admin(HttpClient http, String path, String body) throws Exception {
        HttpResponse<String> res = http.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                .header("Authorization", "Bearer admin-token-for-redis-tests").header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body)).build(), HttpResponse.BodyHandlers.ofString());
        assertThat(res.statusCode()).as(res.body()).isEqualTo(200);
        return json.readTree(res.body());
    }
}
