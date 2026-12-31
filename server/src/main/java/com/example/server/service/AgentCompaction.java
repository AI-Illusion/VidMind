package com.example.server.service;

import static com.example.server.service.AgentTelemetry.estimateTokens;
import static com.example.server.service.AgentWorkingMemory.fit;
import static com.example.server.service.AgentWorkingMemory.render;

import com.example.server.service.AgentLoopService.BudgetExceededException;
import java.util.*;

/** Thresholds apply to the entire request, including fixed instructions and tool schemas. */
record AgentCompaction(long window, long fixed) {
  private static final org.slf4j.Logger log =
      org.slf4j.LoggerFactory.getLogger(AgentCompaction.class);
  private static final int TRIM_PERCENT = 70;
  private static final int SUMMARY_PERCENT = 85;

  // The remaining 15% is reserved for the response.
  long capacity() {
    return window * SUMMARY_PERCENT / 100 - fixed;
  }

  AgentNotebook prepare(AgentNotebook book, AgentModel model) {
    long capacity = capacity();
    if (capacity < 1024) throw new BudgetExceededException("目标与任务记录超过模型上下文，已保留草稿");
    long size = estimateTokens(render(book, capacity));
    long soft = window * TRIM_PERCENT / 100 - fixed;
    if (size <= soft) return book;

    // Raw pages are already stored by step. Keep the newest tool response for the next decision.
    var recent = book.recent();
    var kept = new ArrayList<String>();
    for (int i = 0; i < recent.size(); i++) {
      String entry = recent.get(i);
      if (size > soft && i < recent.size() - 1 && recoverable(entry))
        size -= estimateTokens(entry + "\n");
      else kept.add(entry);
    }
    if (kept.size() != recent.size()) {
      book = book.compact(book.summary(), kept);
      size = estimateTokens(render(book, capacity));
    }
    if (size <= capacity || kept.isEmpty()) return book;
    return summarize(book, model, soft, capacity);
  }

  private AgentNotebook summarize(AgentNotebook book, AgentModel model, long soft, long capacity) {

    // Leave space for a new digest. Fixed state can consume the entire 70% target on small windows.
    long base = estimateTokens(render(book.compact("", List.of()), capacity));
    long room = Math.max(soft - capacity / 6, capacity / 2) - base;
    var tail = new ArrayDeque<String>();
    var displaced = new ArrayDeque<String>();
    long input = 0;
    for (String entry : book.recent().reversed()) {
      long tokens = estimateTokens(entry) + 1;
      if (tokens <= room) {
        tail.addFirst(entry);
        room -= tokens;
      } else if (tail.isEmpty()) {
        tail.addFirst(fit(entry, Math.max(0, room - 50)) + "…按步号用readHistory分页回查");
        room = 0;
      } else {
        room = 0;
        if (!recoverable(entry) && input + tokens <= capacity) {
          displaced.addFirst(entry);
          input += tokens;
        }
      }
    }
    String digest = book.summary();
    if (input > 0) {
      try {
        String summary = model.compact(String.join("\n", displaced));
        if (summary != null && !summary.isBlank() && estimateTokens(summary) < input / 2)
          digest = fit(summary + "\n" + digest, capacity / 6);
      } catch (RuntimeException failure) {
        AgentExecutionBudget.propagateCancellation(failure);
        log.warn("agent_compaction_skipped cause={}", failure.getClass().getSimpleName());
      }
    }
    return book.compact(digest, List.copyOf(tail));
  }

  private static boolean recoverable(String entry) {
    return entry.matches("(?s)^#\\d+ (read\\w+|search\\w+|lookupClaims) .*");
  }
}
