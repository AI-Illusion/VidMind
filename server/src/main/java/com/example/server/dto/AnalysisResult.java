package com.example.server.dto;

import java.util.List;

/** 固定 Agent 产物结构，兼顾 Claim 级证据核验与面向阅读学习的图文笔记正文。 */
public record AnalysisResult(
    String title,
    List<String> conclusions,
    List<Evidence> evidence,
    List<String> suggestions,
    List<Section> sections,
    String guide,
    List<String> supplements) {

  public AnalysisResult(
      String title,
      List<String> conclusions,
      List<Evidence> evidence,
      List<String> suggestions,
      List<Section> sections,
      String guide) {
    this(title, conclusions, evidence, suggestions, sections, guide, List.of());
  }

  public AnalysisResult(
      String title,
      List<String> conclusions,
      List<Evidence> evidence,
      List<String> suggestions,
      List<Section> sections) {
    this(title, conclusions, evidence, suggestions, sections, "");
  }

  public AnalysisResult {
    title = title == null ? "未命名分析" : title.trim();
    conclusions = conclusions == null ? List.of() : List.copyOf(conclusions);
    evidence = evidence == null ? List.of() : List.copyOf(evidence);
    suggestions = suggestions == null ? List.of() : List.copyOf(suggestions);
    // 模式化产物段落。空条目段落在构建期自动剔除,确保非适用段落(如影视解说中的空 quiz)不会触发空占位或校验误杀。
    sections =
        sections == null
            ? List.of()
            : sections.stream()
                .filter(
                    section ->
                        section != null
                            && section.items().stream().anyMatch(item -> !item.isBlank()))
                .toList();
    guide = guide == null ? "" : guide.trim();
    supplements = supplements == null ? List.of() : List.copyOf(supplements);
  }

  public record Evidence(
      long timestampMs, String source, String content, String claim, String refId) {
    public Evidence(long timestampMs, String source, String content, String claim) {
      this(timestampMs, source, content, claim, "");
    }

    public Evidence {
      refId = refId == null ? "" : refId;
      if (timestampMs < 0)
        throw new IllegalArgumentException("evidence timestamp cannot be negative");
      source = source == null ? "UNKNOWN" : source.trim();
      content = content == null ? "" : content.trim();
      claim = claim == null ? "" : claim.trim();
    }
  }

  /**
   * 模式化产物的一个段落:{@code key} 供程序识别(如 outline/quiz/highlights), {@code title} 面向用户展示,{@code items}
   * 为该段落的要点列表。
   */
  public record Section(String key, String title, List<String> items) {
    public Section {
      key = key == null ? "" : key.trim();
      title = title == null ? "" : title.trim();
      items = items == null ? List.of() : List.copyOf(items);
    }
  }

  public String toMarkdown() {
    return toMarkdown("");
  }

  String toMarkdown(String uncertainty) {
    StringBuilder result =
        new StringBuilder(guide.isBlank() ? toStructuredMarkdown() : toGuideMarkdown());
    appendNotes(result, "补充拓展", supplements);
    appendNotes(result, "待核实内容", uncertainty.lines().toList());
    if (!guide.isBlank()) appendEvidence(result);
    return result.toString();
  }

  private static void appendNotes(StringBuilder result, String label, List<String> entries) {
    var items = entries.stream().map(String::strip).filter(s -> !s.isEmpty()).distinct().toList();
    if (items.isEmpty()) return;
    result
        .append("\n<details>\n<summary>")
        .append(label)
        .append("（")
        .append(items.size())
        .append(" 项）</summary>\n\n");
    for (String item : items) {
      result
          .append("- ")
          .append(
              item.replaceAll("(?i)<(/?)(details|summary)\\b", "&lt;$1$2").replace("\n", "\n  "))
          .append('\n');
    }
    result.append("\n</details>\n");
  }

  private String toStructuredMarkdown() {
    StringBuilder result = new StringBuilder("## ").append(title).append("\n\n## 核心结论\n");
    conclusions.forEach(item -> result.append("- ").append(item).append('\n'));
    result.append("\n## 视频证据\n");
    evidence.forEach(
        item ->
            result
                .append("- [")
                .append(formatTime(item.timestampMs()))
                .append("] ")
                .append(item.source())
                .append("：")
                .append(item.content())
                .append(item.claim().isBlank() ? "" : "（对应结论：" + item.claim() + "）")
                .append('\n'));
    result.append("\n## 建议\n");
    suggestions.forEach(item -> result.append("- ").append(item).append('\n'));
    // 模式化段落追加在通用结构之后;空段落自动跳过不占位。
    for (Section section : sections) {
      if (section.items().isEmpty()) continue;
      result.append("\n## ").append(section.title()).append('\n');
      section.items().forEach(item -> result.append("- ").append(item).append('\n'));
    }
    return result.toString();
  }

  private String toGuideMarkdown() {
    StringBuilder result = new StringBuilder();
    if (!guide.lines().findFirst().orElse("").replaceFirst("^#{1,6}\\s+", "").strip().equals(title))
      result.append("# ").append(title).append("\n\n");
    result.append(guide);
    if (!guide.endsWith("\n")) result.append('\n');

    for (Section section : sections) {
      if (section.items().isEmpty()) continue;
      if (!section.title().isBlank() && guide.contains("## " + section.title())) continue;
      result.append("\n## ").append(section.title()).append('\n');
      section.items().forEach(item -> result.append("- ").append(item).append('\n'));
    }

    if (!suggestions.isEmpty() && !guide.contains("## 建议") && !guide.contains("## 学习建议")) {
      result.append("\n## 延伸建议\n");
      suggestions.forEach(item -> result.append("- ").append(item).append('\n'));
    }

    return result.toString();
  }

  private void appendEvidence(StringBuilder result) {
    if (!conclusions.isEmpty() || !evidence.isEmpty()) {
      String summaryStats =
          conclusions.isEmpty()
              ? evidence.size() + " 条原始引文"
              : conclusions.size() + " 条结论 · " + evidence.size() + " 条原始引文";
      result
          .append("\n<details>\n<summary>展开查看：视频时间线与原始证据（")
          .append(summaryStats)
          .append("）</summary>\n\n");
      if (!evidence.isEmpty()) {
        result.append("### 关键时间线\n");
        evidence.stream()
            .sorted(java.util.Comparator.comparingLong(Evidence::timestampMs))
            .map(
                item ->
                    "- ["
                        + formatTime(item.timestampMs())
                        + "] "
                        + (item.claim().isBlank() ? item.content() : item.claim()))
            .distinct()
            .forEach(line -> result.append(line).append('\n'));
        result.append('\n');
      }
      if (!conclusions.isEmpty()) {
        result.append("### 内容提要\n");
        conclusions.forEach(item -> result.append("- ").append(item).append('\n'));
        result.append('\n');
      }
      if (!evidence.isEmpty()) {
        result.append("### 原始时间戳证据\n");
        evidence.forEach(
            item ->
                result
                    .append("- [")
                    .append(formatTime(item.timestampMs()))
                    .append("] ")
                    .append(item.source())
                    .append("：")
                    .append(item.content())
                    .append(item.claim().isBlank() ? "" : "（对应结论：" + item.claim() + "）")
                    .append('\n'));
      }
      result.append("\n</details>\n");
    }
  }

  private static String formatTime(long timestampMs) {
    long seconds = timestampMs / 1000;
    return String.format("%02d:%02d", seconds / 60, seconds % 60);
  }
}
