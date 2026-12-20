package com.example.server.dto;

import java.util.List;

/** 文档优先（Document-First）多章并发 Agent 与三级漏斗 Verify-and-Patch Critic 的纯数据契约。 */
public final class DocumentAgentDtos {

  private DocumentAgentDtos() {}

  /** 喂给 Planner 的全片 5 分钟分层目录条目（低 Token 全局视野）。 */
  public record DirectoryEntry(
      long startMs, long endMs, String summary, List<String> keywords, int frameCount) {
    public DirectoryEntry {
      summary = summary == null ? "" : summary.trim();
      keywords = keywords == null ? List.of() : List.copyOf(keywords);
      frameCount = Math.max(0, frameCount);
    }
  }

  /** 单章 Executor 产出的原子事实锚点（正文与证据同源）。 */
  public record EvidenceAnchor(String claim, long timestampMs, String source, String quote) {
    public EvidenceAnchor {
      claim = claim == null ? "" : claim.trim();
      timestampMs = Math.max(0L, timestampMs);
      source = source == null || source.isBlank() ? "ASR" : source.trim();
      quote = quote == null ? "" : quote.trim();
    }
  }

  /** 单章 Executor 的极简双字段原始输出。 */
  public record ChapterOutput(String bodyMarkdown, List<EvidenceAnchor> evidenceAnchors) {
    public ChapterOutput {
      bodyMarkdown = bodyMarkdown == null ? "" : bodyMarkdown.trim();
      evidenceAnchors = evidenceAnchors == null ? List.of() : List.copyOf(evidenceAnchors);
    }
  }

  /** 带章节元数据与起止时间窗的单章草稿。 */
  public record ChapterDraft(
      int index,
      String heading,
      long startMs,
      long endMs,
      String bodyMarkdown,
      List<EvidenceAnchor> evidenceAnchors) {
    public ChapterDraft {
      heading = heading == null ? "" : heading.trim();
      startMs = Math.max(0L, startMs);
      endMs = Math.max(startMs, endMs);
      bodyMarkdown = bodyMarkdown == null ? "" : bodyMarkdown.trim();
      evidenceAnchors = evidenceAnchors == null ? List.of() : List.copyOf(evidenceAnchors);
    }

    public ChapterDraft withBodyAndAnchors(
        String updatedBody, List<EvidenceAnchor> updatedAnchors) {
      return new ChapterDraft(index, heading, startMs, endMs, updatedBody, updatedAnchors);
    }
  }

  /** 文档头尾轻量汇总：简短开篇导读 + 仅教学/实操类按需附在文档底部的易错点与自测题。 */
  public record DocumentTail(String intro, List<String> pitfalls, List<String> quiz) {
    public DocumentTail {
      intro = intro == null ? "" : intro.trim();
      pitfalls =
          pitfalls == null
              ? List.of()
              : pitfalls.stream().filter(s -> s != null && !s.isBlank()).map(String::trim).toList();
      quiz =
          quiz == null
              ? List.of()
              : quiz.stream().filter(s -> s != null && !s.isBlank()).map(String::trim).toList();
    }
  }

  /** 第一级 Java 确定性漏斗筛出的正文高危疑似幻觉句。 */
  public record SuspectSentence(
      int chapterIndex,
      String sentence,
      String contextSnippet,
      String reason,
      List<String> unmatchedTokens) {
    public SuspectSentence {
      sentence = sentence == null ? "" : sentence.trim();
      contextSnippet = contextSnippet == null ? "" : contextSnippet.trim();
      reason = reason == null ? "" : reason.trim();
      unmatchedTokens = unmatchedTokens == null ? List.of() : List.copyOf(unmatchedTokens);
    }
  }

  /** 第二级 Verify-and-Patch Critic 对单条高危句的结构化判决与局部修补指令。 */
  public record PatchAction(
      String sentence, String verdict, String action, String replacement, String rationale) {
    public PatchAction {
      sentence = sentence == null ? "" : sentence.trim();
      verdict =
          verdict == null ? "INSUFFICIENT" : verdict.trim().toUpperCase(java.util.Locale.ROOT);
      action = action == null ? "KEEP" : action.trim().toUpperCase(java.util.Locale.ROOT);
      replacement = replacement == null ? "" : replacement.trim();
      rationale = rationale == null ? "" : rationale.trim();
    }
  }

  /** 第二级 Verify-and-Patch Critic 响应包。 */
  public record VerifyPatchResponse(List<PatchAction> actions) {
    public VerifyPatchResponse {
      actions = actions == null ? List.of() : List.copyOf(actions);
    }
  }
}
