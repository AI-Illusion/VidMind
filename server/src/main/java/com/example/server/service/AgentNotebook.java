package com.example.server.service;

import com.example.server.dto.AnalysisResult;
import com.example.server.dto.VideoContext;
import java.util.ArrayList;
import java.util.List;

/** Compact, serializable working memory. No model reasoning or signed media URLs. */
public record AgentNotebook(
    List<Block> blocks, List<String> findings, List<String> recent, int steps, String target) {
  public record Block(String id, String heading, String body, List<Long> starts) {}

  public AgentNotebook {
    blocks = List.copyOf(blocks);
    findings = List.copyOf(findings);
    recent = List.copyOf(recent);
  }

  static AgentNotebook empty() {
    return new AgentNotebook(List.of(), List.of(), List.of(), 0, null);
  }

  Block section(String id) {
    return blocks.stream()
        .filter(b -> b.id().equals(id))
        .findFirst()
        .orElseThrow(() -> new IllegalArgumentException("章节不存在"));
  }

  AgentNotebook edit(Block block, boolean revise) {
    if (!block.id().matches("[a-zA-Z0-9_-]{1,48}")) throw new IllegalArgumentException("章节ID无效");
    if (target != null && (!revise || !target.equals(block.id())))
      throw new IllegalArgumentException("只允许修订指定章节");
    var next = new ArrayList<>(blocks);
    if (revise) next.set(next.indexOf(section(block.id())), block);
    else {
      if (blocks.stream().anyMatch(b -> b.id().equals(block.id())))
        throw new IllegalArgumentException("章节已存在，请使用 reviseSection");
      next.add(block);
    }
    var notes = new ArrayList<>(findings);
    if (target != null && !notes.contains("updated:" + target)) notes.add("updated:" + target);
    return new AgentNotebook(next, notes, recent, steps, target);
  }

  private static final int MAX_RECENT_OBSERVATIONS = 6;

  AgentNotebook observe(String message, boolean save) {
    var notes = new ArrayList<>(findings);
    if (save && !notes.contains(message)) notes.add(message);
    var history = new ArrayList<>(recent);
    history.add(message);
    return new AgentNotebook(
        blocks,
        notes,
        history.subList(Math.max(0, history.size() - MAX_RECENT_OBSERVATIONS), history.size()),
        steps + 1,
        target);
  }

  private static String excerpt(String text) {
    return text.substring(0, Math.min(350, text.length()));
  }

  AnalysisResult render(String title, VideoContext context) {
    var quotes = new java.util.LinkedHashSet<AnalysisResult.Evidence>();
    var body = new StringBuilder();
    var sections = new ArrayList<AnalysisResult.Section>();
    for (var b : blocks) {
      body.append("## ").append(b.heading()).append("\n\n").append(b.body()).append("\n\n");
      sections.add(new AnalysisResult.Section(b.id(), b.heading(), List.of(b.body())));
      for (long at : b.starts()) {
        var segment =
            context.segments().stream().filter(x -> x.startMs() == at).findFirst().orElseThrow();
        if (!segment.transcript().isBlank())
          quotes.add(
              new AnalysisResult.Evidence(at, "ASR", excerpt(segment.transcript()), b.heading()));
        segment.ocrTexts().stream()
            .filter(line -> !line.isBlank())
            .distinct()
            .limit(2)
            .forEach(
                line ->
                    quotes.add(new AnalysisResult.Evidence(at, "OCR", excerpt(line), b.heading())));
      }
    }
    return new AnalysisResult(
        title, List.of(), List.copyOf(quotes), List.of(), sections, body.toString());
  }
}
