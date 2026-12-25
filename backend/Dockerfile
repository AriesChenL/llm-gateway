# syntax=docker/dockerfile:1

ARG MAVEN_IMAGE=maven:3.9.11-eclipse-temurin-25
ARG JRE_IMAGE=eclipse-temurin:25-jre-noble

# 产物与 CPU 架构无关，始终用本机架构编译，跨架构发布时不必模拟执行
FROM --platform=$BUILDPLATFORM ${MAVEN_IMAGE} AS build
WORKDIR /workspace

# 先拷贝 pom.xml 利用层缓存下载依赖
COPY pom.xml .
RUN mvn -B -q dependency:go-offline

COPY src src
RUN mvn -B -DskipTests package

FROM ${JRE_IMAGE}
WORKDIR /app

# 确保健康检查所需的 curl 可用，并创建非 root 运行用户
RUN (command -v curl >/dev/null 2>&1 || (apt-get update && apt-get install -y --no-install-recommends curl && rm -rf /var/lib/apt/lists/*)) \
    && groupadd --system gateway \
    && useradd --system --gid gateway --home /app --shell /usr/sbin/nologin gateway

COPY --from=build /workspace/target/*.jar /app/app.jar
# 数据库故障时结算记录暂存在 /app/data，需要挂载持久卷
RUN mkdir -p /app/data && chown -R gateway:gateway /app

USER gateway

EXPOSE 8080

ENV JAVA_OPTS="-XX:MaxRAMPercentage=75.0 -XX:+UseZGC"

HEALTHCHECK --interval=15s --timeout=5s --start-period=30s --retries=3 \
    CMD curl -fsS http://127.0.0.1:8080/actuator/health/readiness >/dev/null || exit 1

ENTRYPOINT ["sh", "-c", "exec java $JAVA_OPTS -jar /app/app.jar"]
