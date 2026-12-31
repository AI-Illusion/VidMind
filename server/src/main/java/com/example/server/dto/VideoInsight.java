package com.example.server.dto;

import java.util.List;

public record VideoInsight(String summary, List<String> suggestions) {
  public VideoInsight {
    if (summary == null || summary.isBlank() || suggestions == null)
      throw new IllegalArgumentException("视频概览不完整");
    suggestions =
        suggestions.stream()
            .filter(s -> s != null && !s.isBlank() && s.length() <= 500)
            .distinct()
            .limit(5)
            .toList();
    if (suggestions.isEmpty()) throw new IllegalArgumentException("没有推荐任务");
  }
}
