package com.example.server.service;

import com.fasterxml.jackson.databind.JsonNode;

/** Shared parsing rules for tool inputs and character offsets. */
final class ToolArguments {
  private ToolArguments() {}

  static String clip(String value, int max) {
    return value.substring(0, Math.min(max, value.length()));
  }

  static String field(JsonNode a, String key, int max) {
    var v = a.path(key).asText("").strip();
    if (v.isEmpty() || v.length() > max)
      throw new IllegalArgumentException(key + "不能为空或超过" + max + "字符");
    return v;
  }

  static long number(JsonNode a, String key) {
    long n = Long.parseLong(field(a, key, 18));
    if (n < 0) throw new IllegalArgumentException("时间或位置不能为负数");
    return n;
  }

  static long parseMillis(JsonNode a, String key) {
    String raw = field(a, key, 24);
    if (raw.matches("\\d+")) return Long.parseLong(raw);
    String[] parts = raw.split(":");
    if (parts.length == 2 || parts.length == 3) {
      try {
        long hours = parts.length == 3 ? Long.parseLong(parts[0]) : 0L;
        long minutes = Long.parseLong(parts[parts.length - 2]);
        double seconds = Double.parseDouble(parts[parts.length - 1]);
        if (hours >= 0 && minutes >= 0 && minutes < 60 && seconds >= 0 && seconds < 60) {
          return Math.round(((hours * 3600L) + (minutes * 60L) + seconds) * 1000.0);
        }
      } catch (NumberFormatException ignored) {
        // Fall through to standard error below.
      }
    }
    throw new IllegalArgumentException("时间参数需为非负毫秒数或 MM:SS / HH:MM:SS 格式：" + raw);
  }

  static String page(String text, JsonNode a, int size) {
    int start = a.hasNonNull("offset") ? Math.toIntExact(number(a, "offset")) : 0;
    if (start > text.length()) throw new IllegalArgumentException("offset越界");
    int end = Math.min(text.length(), start + size);
    if (end < text.length() && Character.isHighSurrogate(text.charAt(end - 1))) end--;
    return text.substring(start, end)
        + (end < text.length() ? "\n[尚有内容，下一页offset=" + end + "，共" + text.length() + "字符]" : "");
  }
}
