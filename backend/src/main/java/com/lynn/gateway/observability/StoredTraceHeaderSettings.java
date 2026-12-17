package com.lynn.gateway.observability;

import com.lynn.gateway.domain.TraceHeaderSettings;
import com.lynn.gateway.entity.TraceHeaderSettingsEntity;
import com.lynn.gateway.repository.TraceHeaderSettingsRepository;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

/**
 * 热路径缓存的自定义 Header 与 Session 归类配置：后台保存后立刻 {@link #reload()} 并经集群广播，
 * 每 30 秒再自动同步一次数据库兜底。
 */
@Service
public class StoredTraceHeaderSettings {
    private final TraceHeaderSettingsRepository repo;
    private volatile TraceHeaderSettings current;

    public StoredTraceHeaderSettings(TraceHeaderSettingsRepository repo) {
        this.repo = repo;
        reload();
    }

    public TraceHeaderSettings current() {
        return current;
    }

    @Scheduled(fixedDelayString = "30s", initialDelayString = "30s")
    public void reload() {
        current = repo.findById(TraceHeaderSettingsEntity.ID)
                .map(TraceHeaderSettingsEntity::toSettings)
                .orElseGet(TraceHeaderSettings::defaults);
    }
}
