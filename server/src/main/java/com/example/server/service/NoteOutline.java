package com.example.server.service;

import com.example.server.dto.AgentState;
import com.example.server.dto.AnalysisResult;
import com.example.server.service.AgentNotebook.Block;
import java.util.*;
import java.util.regex.Pattern;

/** One optional editorial decision. Only the server can move the actual text and citations. */
final class NoteOutline {
  private NoteOutline() {}

  static List<Block> arrange(
      List<Block> blocks, String goal, AgentModel model, AgentTelemetry telemetry) {
    long available = AgentExecutionBudget.remainingMillis();
    if (available < 8000) return local(blocks);
    try (var timer = AgentExecutionBudget.open(Math.min(20000, available - 5000))) {
      var excerpts =
          blocks.stream()
              .map(
                  b ->
                      new AgentModel.Excerpt(
                          b.id(),
                          b.heading(),
                          ToolArguments.clip(b.body(), Math.min(400, 8000 / blocks.size())),
                          b.evidence().stream()
                              .map(AnalysisResult.Evidence::timestampMs)
                              .distinct()
                              .limit(4)
                              .toList()))
              .toList();
      var topics = model.outline(ToolArguments.clip(goal, 500), excerpts);
      if (topics != null) return local(apply(blocks, topics));
    } catch (AgentExecutionBudget.DeadlineExceededException
        | AgentLoopService.BudgetExceededException
        | InferenceBlocked unavailable) {
      // Optional work has a shorter deadline. Check the outer task before continuing.
    } catch (RuntimeException invalid) {
      AgentExecutionBudget.propagateCancellation(invalid);
    }
    AgentExecutionBudget.check("目录整理");
    telemetry.incrementCurrent("outlineFallbacks", 1);
    return local(blocks);
  }

  static List<Block> apply(List<Block> original, AgentModel.Topic[] topics) {
    var remaining = new HashMap<String, Block>();
    original.forEach(b -> remaining.put(b.id(), b));
    List<Block> result = new ArrayList<>();
    for (var row : topics) {
      List<String> parents = row.parents() == null ? List.of() : row.parents();
      if (row.ids().isEmpty() || parents.size() > 2) throw new IllegalArgumentException();
      var path = parents.stream().map(NoteOutline::parentTitle).toList();
      if (new HashSet<>(path).size() != path.size()) throw new IllegalArgumentException();
      var parts = new ArrayList<Block>();
      for (String id : row.ids()) {
        Block b = remaining.remove(id);
        if (b == null) throw new IllegalArgumentException();
        parts.add(b);
      }
      if (parts.size() > 1 && parts.stream().anyMatch(b -> ordinal(b) != null))
        throw new IllegalArgumentException();
      String title = clean(parts.getFirst().heading());
      if (!path.isEmpty() && sameHeading(title, path.getLast()))
        path = path.subList(0, path.size() - 1);
      if (path.contains(title)) throw new IllegalArgumentException();
      result.add(merge(parts).under(path));
    }
    if (!remaining.isEmpty()) throw new IllegalArgumentException();
    // Keep each branch contiguous even if the proposed order interleaves groups.
    return group(result, 0);
  }

  private static List<Block> group(List<Block> blocks, int level) {
    if (level == 2) return blocks;
    var grouped = new LinkedHashMap<String, List<Block>>();
    for (var b : blocks) {
      String key =
          b.parents().size() > level ? "group:" + b.parents().get(level) : "leaf:" + b.id();
      grouped.computeIfAbsent(key, k -> new ArrayList<>()).add(b);
    }
    return grouped.values().stream()
        .flatMap(children -> group(children, level + 1).stream())
        .toList();
  }

  private static String parentTitle(String title) {
    String text = clean(title);
    if (text.isBlank()
        || text.length() > 60
        || text.matches("(?s).*[\\p{Cntrl}<>#\\[\\]~|\u0060].*")
        || text.contains("**")) throw new IllegalArgumentException();
    return text;
  }

  private static Block merge(List<Block> parts) {
    var first = parts.getFirst();
    if (parts.size() == 1) return first;
    var evidence = new LinkedHashSet<AnalysisResult.Evidence>();
    var paragraphs = new LinkedHashSet<String>();
    for (var block : parts) {
      evidence.addAll(block.evidence());
      String text = block.body().strip();
      if (text.contains("\u0060\u0060\u0060")
          || text.contains("~~~")
          || text.contains("$$")
          || text.contains("<")
          || text.contains("|")) paragraphs.add(text);
      else paragraphs.addAll(Arrays.asList(text.split("\\R\\h*\\R+")));
    }
    return new Block(
        first.id(), first.heading(), String.join("\n\n", paragraphs), List.copyOf(evidence));
  }

  static boolean sameHeading(String left, String right) {
    return clean(left).replaceAll("\\s+", "").equalsIgnoreCase(clean(right).replaceAll("\\s+", ""));
  }

  private static final Pattern PREFIX =
      Pattern.compile(
          "^(?:#{1,6}\\h+)?(?:第[零一二三四五六七八九十百\\d]+[章节篇][\\h、:：.]*|[一二三四五六七八九十百]+[、.．]\\h*|[（(][\\d一二三四五六七八九十]+[）)]\\h*|\\d{1,3}(?:\\.\\d{1,3}){0,2}(?:[、．)]\\h*|\\.(?!\\d)\\h*|\\h+))?");

  static String clean(String title) {
    String plain = PREFIX.matcher(title.strip()).replaceFirst("").strip();
    return plain.isBlank() ? title.strip() : plain;
  }

  // Source labels such as 步骤二 and 方法（1） outrank the order in which examples were found.
  private static final Pattern NUMBERED =
      Pattern.compile(
          "^(.{0,18}?(?:用法|方法|步骤|例题|情形|情况|案例|阶段|方案|原因|要点|技巧|类型|策略|实验|定理|解法|问题|操作|场景|规则|例))\\h*[（(]?([1-9]\\d?|[一二三四五六七八九十])(?:[）)]\\h*)?(?:[、：:.．\\-—\\h]+(.+))?$");

  record Numbered(String family, int number, String label) {}

  static Numbered ordinal(Block b) {
    var m = NUMBERED.matcher(clean(b.heading()));
    if (!m.matches()) return null;
    int n = "一二三四五六七八九十".indexOf(m.group(2)) + 1;
    return new Numbered(m.group(1), n > 0 ? n : Integer.parseInt(m.group(2)), m.group(3));
  }

  static List<Block> local(List<Block> blocks) {
    Map<String, List<Block>> series = new LinkedHashMap<>();
    for (Block b : blocks) {
      var ord = ordinal(b);
      if (ord != null) series.computeIfAbsent(ord.family(), k -> new ArrayList<>()).add(b);
    }
    series
        .values()
        .removeIf(
            rows ->
                rows.size() < 2
                    || rows.stream().map(b -> ordinal(b).number()).distinct().count()
                        != rows.size());
    if (series.isEmpty()) return blocks;
    var out = new ArrayList<Block>();
    var done = new HashSet<String>();
    for (var block : blocks) {
      var ord = ordinal(block);
      var siblings = ord == null ? null : series.get(ord.family());
      if (siblings == null) {
        out.add(block);
        continue;
      }
      if (!done.add(ord.family())) continue;
      siblings.sort(Comparator.comparingInt(b -> ordinal(b).number()));
      var path = block.parents().isEmpty() ? List.of(ord.family()) : block.parents();
      for (var sibling : siblings) out.add(sibling.under(path));
    }
    return List.copyOf(out);
  }

  // A read-only projection for old machine-generated notes. Hand-edited Markdown wins.
  static AgentState forDisplay(AgentState state) {
    if (state == null || state.result() == null) return state;
    var r = state.result();
    if (r.sections().size() < 2 || r.guide().isBlank()) return state;
    var raw = new ArrayList<Block>();
    var original = new StringBuilder();
    for (var s : r.sections()) {
      if (s.items().size() != 1) return state;
      String text = s.items().getFirst();
      raw.add(new Block(s.key(), s.title(), text, List.of()));
      original.append("## ").append(s.title()).append("\n\n").append(text).append("\n\n");
    }
    if (!original.toString().strip().equals(r.guide())) return state;
    var ordered = local(raw);
    if (ordered.equals(raw)) return state;
    var view = NoteRenderer.render(ordered, r.title(), r.supplements(), false);
    var updated =
        new AnalysisResult(
            r.title(),
            r.conclusions(),
            r.evidence(),
            r.suggestions(),
            view.sections(),
            view.guide(),
            r.supplements());
    return new AgentState(state.goal(), state.plan(), updated, state.uncertainty(), state.round());
  }
}
