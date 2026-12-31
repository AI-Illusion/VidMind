package com.example.server.service;

import static com.example.server.service.AgentTelemetry.estimateTokens;

import java.util.*;

/** Keep the complete notebook and tool history outside the bounded model view. */
final class AgentWorkingMemory {
  private AgentWorkingMemory() {}

  static AgentNotebook changeTopic(AgentNotebook book, int priorSteps) {
    // A single model response may both write a chapter and request sources for the next one.
    // Only retire earlier turns. This turn's read results must reach the next decision.
    var current =
        book.recent().stream()
            .filter(
                entry -> {
                  int split = entry.indexOf(' ');
                  if (split < 2 || !entry.startsWith("#")) return false;
                  try {
                    return Integer.parseInt(entry.substring(1, split)) > priorSteps;
                  } catch (NumberFormatException invalid) {
                    return false;
                  }
                })
            .toList();
    return book.compact(book.summary(), current);
  }

  static AgentNotebook shift(AgentNotebook book) {
    // Raw source pages are available by ID/step. Keep the latest outcome, including errors.
    var recent = book.recent();
    if (recent.isEmpty()) return book;
    return book.compact(book.summary(), List.of(recent.getLast()));
  }

  static String fit(String text, long tokens) {
    if (tokens <= 0) return "";
    if (estimateTokens(text) <= tokens) return text;
    int end = (int) Math.min(tokens, text.length());
    if (end > 0 && Character.isHighSurrogate(text.charAt(end - 1))) end--;
    return text.substring(0, end);
  }

  static String render(AgentNotebook book, long capacity) {
    var findings = String.join("\n", book.findings());
    if (estimateTokens(findings) > capacity / 3) {
      var latest = new ArrayDeque<String>();
      long space = capacity / 3;
      for (String f : book.findings().reversed()) {
        if (space <= 1) break;
        String item = fit(f, space - 1);
        latest.addFirst(item);
        space -= 1 + estimateTokens(item);
      }
      findings = "仅展示近期发现，完整笔记可用searchHistory和readHistory回查。\n" + String.join("\n", latest);
    }
    return "历史摘要 "
        + fit(book.summary(), capacity / 6)
        + "\n保留发现 "
        + findings
        + (book.steps() > book.recent().size()
            ? "\n完整记录 #1–#" + book.steps() + " 可用readHistory按步号回查。"
            : "")
        + "\n工具记录 "
        + String.join("\n", book.recent());
  }
}
