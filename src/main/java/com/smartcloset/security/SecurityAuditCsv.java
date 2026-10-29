package com.smartcloset.security;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.format.DateTimeFormatter;
import java.util.List;

/**
 * CSV rendering of audit rows for the administrator export. Only the fields the page shows (no row id, no source table);
 * cells that a spreadsheet could read as a formula get a leading apostrophe. UTF-8 with a byte order mark so Excel reads Chinese.
 */
final class SecurityAuditCsv {
    static final int MAX_ROWS = 10_000;
    private static final DateTimeFormatter TIME = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss").withZone(QuotaPolicy.ZONE);
    private SecurityAuditCsv() {}

    static byte[] render(List<SecurityAuditQuery.Item> items) {
        var out = new StringBuilder("﻿时间,分类,事件类型,对象,操作者,结果,详情\r\n");
        for (var item : items) {
            out.append(cell(TIME.format(Instant.ofEpochMilli(item.occurredAtMs())))).append(',').append(cell(item.category())).append(',').append(cell(item.type())).append(',')
                    .append(cell(item.subject())).append(',').append(cell(item.actor())).append(',').append(cell(item.result())).append(',').append(cell(item.detail())).append("\r\n");
        }
        return out.toString().getBytes(StandardCharsets.UTF_8);
    }

    static String cell(String value) {
        if (value == null || value.isEmpty()) return "";
        String safe = switch (value.charAt(0)) { case '=', '+', '-', '@', '\t', '\r' -> "'" + value; default -> value; };
        return "\"" + safe.replace("\"", "\"\"") + "\"";
    }
}
