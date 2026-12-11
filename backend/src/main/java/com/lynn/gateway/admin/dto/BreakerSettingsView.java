package com.lynn.gateway.admin.dto;

/** @param usingDefaults 后台还没保存过时为 true，此时展示的是 application.yml 里的默认值 */
public record BreakerSettingsView(BreakerSettingsBody settings, boolean usingDefaults) {}
