package com.example.server.dto;

import java.util.List;

/** 将视频中的语音和画面信息按时间轴整理成 Agent 可消费的统一上下文。 */
public record VideoContext(
    String source, String userGoal, List<VideoSegment> segments, long durationMs) {
  public VideoContext(String source, String userGoal, List<VideoSegment> segments) {
    this(source, userGoal, segments, 0);
  }

  public VideoContext withGoal(String goal) {
    return new VideoContext(source, goal, segments, durationMs);
  }

  // Checkpoints from before duration tracking contain only the extent of stored evidence.
  public long timelineEndMs() {
    return durationMs > 0 ? durationMs : segments.isEmpty() ? 0 : segments.getLast().endMs();
  }

  public boolean hasMissingFrames() {
    return segments.stream().anyMatch(segment -> !segment.missingOcr().isEmpty());
  }

  public VideoContext {
    if (source == null || source.isBlank())
      throw new IllegalArgumentException("video source is required");
    userGoal = userGoal == null ? "" : userGoal.trim();
    segments = segments == null ? List.of() : List.copyOf(segments);
  }

  public record VideoSegment(
      long startMs,
      long endMs,
      String transcript,
      List<String> ocrTexts,
      List<String> evidenceFrames,
      List<TranscriptSegment> speechParts,
      List<Long> ocrTimes,
      List<Long> missingOcr) {
    public VideoSegment(
        long startMs,
        long endMs,
        String transcript,
        List<String> ocrTexts,
        List<String> evidenceFrames) {
      this(startMs, endMs, transcript, ocrTexts, evidenceFrames, List.of(), List.of(), List.of());
    }

    public VideoSegment {
      if (startMs < 0 || endMs <= startMs)
        throw new IllegalArgumentException("invalid segment range");
      transcript = transcript == null ? "" : transcript.trim();
      ocrTexts = ocrTexts == null ? List.of() : List.copyOf(ocrTexts);
      speechParts = speechParts == null ? List.of() : List.copyOf(speechParts);
      missingOcr = missingOcr == null ? List.of() : List.copyOf(missingOcr);
      ocrTimes = ocrTimes == null ? List.of() : List.copyOf(ocrTimes);
      if (!ocrTimes.isEmpty() && ocrTimes.size() != ocrTexts.size())
        throw new IllegalArgumentException("画面时间与文字数量不一致");
      evidenceFrames = evidenceFrames == null ? List.of() : List.copyOf(evidenceFrames);
    }
  }

  /** Only complete visual evidence can be reused across uploads. */
  public boolean hasCompleteVisualEvidence() {
    return !hasMissingFrames()
        && segments.stream()
            .anyMatch(s -> !s.evidenceFrames().isEmpty() || !s.ocrTexts().isEmpty());
  }

  public String gapWarning() {
    var missing = segments.stream().flatMap(s -> s.missingOcr().stream()).toList();
    return missing.isEmpty()
        ? ""
        : "有 "
            + missing.size()
            + " 个画面文字识别失败，涉及时间（毫秒）"
            + missing.stream().limit(12).toList()
            + (missing.size() > 12 ? " 等" : "")
            + "。";
  }

  public String transcriptText() {
    return segments.stream()
        .map(VideoSegment::transcript)
        .filter(text -> !text.isBlank())
        .collect(java.util.stream.Collectors.joining("\n"));
  }

  public static String encodeFrame(long timestampMs, String objectName) {
    if (objectName == null || objectName.isBlank()) return "";
    String clean = objectName.trim();
    if (timestampMs < 0 || clean.startsWith("#") || clean.contains("|")) return clean;
    return timestampMs + "|" + clean;
  }

  public static String frameObject(String entry) {
    if (entry == null) return "";
    String clean = entry.trim();
    int sep = clean.indexOf('|');
    if (sep > 0 && clean.substring(0, sep).matches("\\d+")) {
      return clean.substring(sep + 1).trim();
    }
    return clean;
  }

  public static long frameTimestampMs(String entry, long fallbackMs) {
    if (entry != null) {
      String clean = entry.trim();
      int sep = clean.indexOf('|');
      if (sep > 0 && clean.substring(0, sep).matches("\\d+")) {
        try {
          return Long.parseLong(clean.substring(0, sep));
        } catch (NumberFormatException ignored) {
          return fallbackMs;
        }
      }
      int hashIdx = clean.indexOf("#timestampMs=");
      if (hashIdx >= 0) {
        String tail = clean.substring(hashIdx + "#timestampMs=".length()).trim();
        if (tail.matches("\\d+")) {
          try {
            return Long.parseLong(tail);
          } catch (NumberFormatException ignored) {
            return fallbackMs;
          }
        }
      }
    }
    return fallbackMs;
  }
}
