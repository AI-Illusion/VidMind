package com.example.server.dto;

import java.util.List;

public record DirectoryEntry(
    long startMs, long endMs, String summary, List<String> keywords, int frameCount) {
  public DirectoryEntry {
    summary = summary == null ? "" : summary.trim();
    keywords = keywords == null ? List.of() : List.copyOf(keywords);
    frameCount = Math.max(0, frameCount);
  }
}
