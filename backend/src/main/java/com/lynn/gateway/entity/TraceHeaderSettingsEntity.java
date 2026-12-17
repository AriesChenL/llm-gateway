package com.lynn.gateway.entity;

import com.lynn.gateway.domain.TraceHeaderSettings;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

/** 单例行（id = 1），保存自定义 Session Header 与扩展标签采集策略。 */
@Entity
@Table(name = "trace_header_settings")
public class TraceHeaderSettingsEntity {
    public static final short ID = 1;

    @Id
    private short id = ID;

    @JdbcTypeCode(SqlTypes.JSON)
    @Column(name = "session_headers")
    private List<String> sessionHeaders = new ArrayList<>(TraceHeaderSettings.DEFAULT_SESSION_HEADERS);

    @Column(name = "tag_prefix")
    private String tagPrefix = TraceHeaderSettings.DEFAULT_TAG_PREFIX;

    @JdbcTypeCode(SqlTypes.JSON)
    @Column(name = "extra_headers")
    private List<String> extraHeaders = new ArrayList<>();

    @Column(name = "session_affinity_enabled")
    private boolean sessionAffinityEnabled = true;

    @Column(name = "updated_at")
    private OffsetDateTime updatedAt = OffsetDateTime.now(ZoneOffset.UTC);

    protected TraceHeaderSettingsEntity() {}

    public static TraceHeaderSettingsEntity defaults() {
        return new TraceHeaderSettingsEntity();
    }

    public void update(TraceHeaderSettings settings) {
        this.sessionHeaders = new ArrayList<>(settings.resolvedSessionHeaders());
        this.tagPrefix = settings.resolvedTagPrefix();
        this.extraHeaders = new ArrayList<>(settings.resolvedExtraHeaders());
        this.sessionAffinityEnabled = settings.sessionAffinityEnabled();
        this.updatedAt = OffsetDateTime.now(ZoneOffset.UTC);
    }

    public TraceHeaderSettings toSettings() {
        return new TraceHeaderSettings(
                sessionHeaders == null ? List.of() : List.copyOf(sessionHeaders),
                tagPrefix == null ? "" : tagPrefix,
                extraHeaders == null ? List.of() : List.copyOf(extraHeaders),
                sessionAffinityEnabled);
    }

    public OffsetDateTime getUpdatedAt() {
        return updatedAt;
    }
}
