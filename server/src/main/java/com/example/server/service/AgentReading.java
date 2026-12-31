package com.example.server.service;

import java.util.*;

/** Character ranges refer to the same rendered evidence that readEvidence pages through. */
public record AgentReading(Map<String, Pages> sources, String focus) {
  public record Span(int start, int end) {}

  public record Pages(int step, int length, List<Span> spans) {
    public Pages {
      spans = List.copyOf(spans);
    }

    boolean complete() {
      return length > 0
          && spans.size() == 1
          && spans.getFirst().start() == 0
          && spans.getFirst().end() == length;
    }

    int nextOffset() {
      return spans.isEmpty() || spans.getFirst().start() != 0 ? 0 : spans.getFirst().end();
    }

    Pages add(int stepNo, int size, int from, int to) {
      if (length != size) return new Pages(stepNo, size, List.of(new Span(from, to)));
      var all = new ArrayList<Span>(spans);
      all.add(new Span(from, to));
      all.sort(Comparator.comparingInt(Span::start));
      var merged = new ArrayList<Span>();
      for (var part : all) {
        if (merged.isEmpty() || part.start() > merged.getLast().end()) merged.add(part);
        else {
          var prev = merged.removeLast();
          merged.add(new Span(prev.start(), Math.max(prev.end(), part.end())));
        }
      }
      return merged.equals(spans) ? this : new Pages(stepNo, size, merged);
    }
  }

  public AgentReading {
    sources = Collections.unmodifiableMap(new LinkedHashMap<>(sources));
  }

  static AgentReading empty() {
    return new AgentReading(Map.of(), "");
  }

  AgentReading focus(String id) {
    return new AgentReading(sources, id);
  }

  AgentReading record(String id, int step, int length, int start, int end) {
    if (start >= end) return this;
    Pages previous = sources.getOrDefault(id, new Pages(step, length, List.of()));
    Pages next = previous.add(step, length, start, end);
    if (previous == next) return this;
    var copy = new LinkedHashMap<>(sources);
    copy.put(id, next);
    return new AgentReading(copy, focus);
  }

  String index(int total, int limit) {
    long complete = sources.values().stream().filter(Pages::complete).count();
    var text =
        new StringBuilder(
            "原文完整读取 "
                + complete
                + "/"
                + total
                + "，已调取 "
                + sources.size()
                + "。#为历史步号，部分阅读可用readEvidence续读。");
    for (var entry : sources.entrySet()) {
      var p = entry.getValue();
      if (text.length() > limit) {
        text.append(" …其余可查searchHistory");
        break;
      }
      text.append(' ').append(entry.getKey()).append('#').append(p.step());
      if (!p.complete()) text.append("(offset=" + p.nextOffset() + ")");
    }
    return text.toString();
  }
}
