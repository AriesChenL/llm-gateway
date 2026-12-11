package com.lynn.gateway.admin.dto;

/** @param model 用哪个对外模型名测试，为空时用渠道的第一个模型 */
public record ChannelTestRequest(String model) {}
