package com.lynn.gateway.admin.dto;

import java.util.List;

/** 下拉框和「ID 显示成名称」用的名称表，一次取全。 */
public record Lookups(List<Item> users, List<Item> channels, List<KeyItem> keys, List<String> models) {

    public record Item(long id, String name) {}

    public record KeyItem(long id, String name, String keyPrefix, long userId) {}
}
