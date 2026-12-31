package com.example.server.service;

import com.example.server.dto.AnalysisResult;
import com.example.server.service.AgentNotebook.Block;
import java.util.*;
import java.util.regex.Pattern;

/** Document title is H1. Up to three levels of note headings follow it. */
final class NoteRenderer {
  private NoteRenderer() {}

  private static final Pattern HEADING = Pattern.compile("^(#{1,6})\\h+(.+)$");

  static AnalysisResult render(
      List<Block> blocks, String title, List<String> supplements, boolean illustrated) {
    var quotes = new LinkedHashSet<AnalysisResult.Evidence>();
    var sections = new ArrayList<AnalysisResult.Section>();
    var guide = new StringBuilder();
    var numbers = new int[3];
    List<String> previous = List.of();
    for (var b : blocks) {
      var path = b.parents();
      int depth = path.size();
      int shared = 0;
      while (shared < Math.min(previous.size(), depth)
          && previous.get(shared).equals(path.get(shared))) shared++;
      for (int i = shared; i < depth; i++) {
        heading(guide, i, number(numbers, i) + path.get(i));
      }
      previous = path;
      String name = NoteOutline.clean(b.heading());
      var ordinal = NoteOutline.ordinal(b);
      String prefix = number(numbers, depth);
      if (blocks.size() == 1 && depth == 0) prefix = "";
      if (ordinal != null
          && ordinal.label() != null
          && depth > 0
          && path.getLast().equals(ordinal.family())
          && numbers[depth] == ordinal.number()) name = ordinal.label();
      String label = prefix + name;
      heading(guide, depth, label);
      String text = body(b, depth, numbers.clone());
      if (illustrated) text = GuideIllustrations.illustrate(text, b.evidence());
      guide.append(text).append("\n\n");
      sections.add(new AnalysisResult.Section(b.id(), label, List.of(text)));
      quotes.addAll(b.evidence());
    }
    return new AnalysisResult(
        title, List.of(), List.copyOf(quotes), List.of(), sections, guide.toString(), supplements);
  }

  private static String body(Block b, int depth, int[] numbers) {
    StringBuilder out = new StringBuilder();
    String fence = null;
    int firstLevel = 0;
    for (String line : b.body().strip().split("\\R", -1)) {
      String start = line.stripLeading();
      if (fence != null) {
        if (start.startsWith(fence) && start.replace(fence.substring(0, 1), "").isBlank())
          fence = null;
      } else if (start.startsWith("\u0060\u0060\u0060") || start.startsWith("~~~")) {
        int size = 3;
        while (size < start.length() && start.charAt(size) == start.charAt(0)) size++;
        fence = start.substring(0, size);
      } else {
        var match = HEADING.matcher(line);
        if (match.matches()) {
          String caption = NoteOutline.clean(match.group(2));
          if (out.isEmpty() && caption.equals(NoteOutline.clean(b.heading()))) continue;
          int level = match.group(1).length();
          if (firstLevel == 0) firstLevel = level;
          int next = depth + 1 + Math.max(0, level - firstLevel);
          if (next > 2) line = "**" + caption + "**";
          else line = "#".repeat(next + 2) + " " + number(numbers, next) + caption;
        }
      }
      out.append(line).append('\n');
    }
    return out.toString().strip();
  }

  private static void heading(StringBuilder out, int depth, String text) {
    out.append("#".repeat(depth + 2)).append(' ').append(text).append("\n\n");
  }

  private static String number(int[] numbers, int depth) {
    int n = ++numbers[depth];
    Arrays.fill(numbers, depth + 1, 3, 0);
    if (depth == 0) return chinese(n) + "、";
    return numbers[0] + "." + numbers[1] + (depth == 2 ? "." + n : "") + " ";
  }

  private static String chinese(int n) {
    if (n > 99) return Integer.toString(n);
    String digits = "零一二三四五六七八九";
    return (n < 10 ? "" : (n < 20 ? "" : digits.substring(n / 10, n / 10 + 1)) + "十")
        + (n % 10 == 0 ? "" : digits.substring(n % 10, n % 10 + 1));
  }
}
