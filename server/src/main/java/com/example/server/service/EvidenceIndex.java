package com.example.server.service;

import static com.example.server.service.ToolArguments.*;

import com.example.server.dto.*;
import java.util.*;
import java.util.regex.Pattern;

/** Stable within one immutable video context. Sentence IDs do not imply word timestamps. */
final class EvidenceIndex {
  static final Pattern LINK = Pattern.compile("\\[(E\\d+(?:-[a-zA-Z0-9_-]+)?)]");

  record Unit(String id, long at, String source, String text) {
    String display() {
      return id + " " + at + "ms " + source + " " + text;
    }
  }

  private final Map<String, List<Unit>> bySegment = new LinkedHashMap<>();
  private final Map<String, Unit> byId = new HashMap<>();

  private final VideoContext ctx;

  EvidenceIndex(VideoContext context) {
    ctx = context;
    int n = 0;
    for (var seg : context.segments()) {
      String id = "E" + (++n);
      var units = new ArrayList<Unit>();
      int sentence = 0;
      var speech =
          seg.speechParts().isEmpty()
              ? List.of(new TranscriptSegment(seg.startMs(), seg.endMs(), seg.transcript()))
              : seg.speechParts();
      for (var part : speech) {
        for (String text : part.text().split("(?<=[。！？!?])|\\R+")) {
          text = text.strip();
          if (!text.isEmpty())
            units.add(new Unit(id + "-S" + (++sentence), part.startMs(), "ASR", text));
        }
      }
      for (int i = 0; i < seg.ocrTexts().size(); i++) {
        String text = seg.ocrTexts().get(i);
        if (text.isBlank()) continue;
        long at = seg.ocrTimes().isEmpty() ? seg.startMs() : seg.ocrTimes().get(i);
        units.add(new Unit(id + "-F" + (i + 1), at, "OCR", text));
      }
      bySegment.put(id, List.copyOf(units));
      for (Unit unit : units) byId.put(unit.id(), unit);
    }
  }

  List<Unit> units(String id) {
    return bySegment.getOrDefault(id, List.of());
  }

  String display(String id) {
    var text = new StringBuilder();
    for (var u : bySegment.get(id)) text.append('\n').append(u.display());
    return text.toString();
  }

  Unit require(String id) {
    var unit = byId.get(id);
    if (unit == null) throw new IllegalArgumentException(id + " 不存在，请从readEvidence中选取具体编号");
    return unit;
  }

  long locate(String id, String source, String quote, long fallback) {
    return bySegment.get(id).stream()
        .filter(u -> u.source().equals(source) && containsQuote(u.text(), quote))
        .map(Unit::at)
        .findFirst()
        .orElse(fallback);
  }

  static long linkedTime(AgentNotebook.Block block, String id) {
    return block.evidence().stream()
        .filter(e -> e.refId().equals(id) || e.refId().startsWith(id + "-") && !id.contains("-"))
        .findFirst()
        .orElseThrow(() -> new IllegalArgumentException("正文中的[" + id + "]缺少对应的citations"))
        .timestampMs();
  }

  // Derive the ledger from current sections. Replacing a section drops superseded claims
  // automatically.
  static String claims(AgentNotebook book, String filter, boolean quotes) {
    var rows = new LinkedHashSet<String>();
    for (var block : book.blocks())
      for (var ref : block.evidence()) {
        String anchor = ref.refId().isBlank() ? ref.timestampMs() + "ms" : ref.refId();
        String row =
            block.id()
                + " "
                + anchor
                + " "
                + ref.source()
                + " "
                + ToolArguments.clip(ref.claim(), quotes ? 400 : 72);
        if (!filter.isBlank() && !row.contains(filter) && !ref.content().contains(filter)) continue;
        rows.add(row + (quotes ? " 原文 " + ToolArguments.clip(ref.content(), 360) : ""));
      }
    return String.join("\n", rows);
  }

  static String summary(AgentNotebook book, int limit) {
    if (limit < 90) return "";
    String text = claims(book, "", false);
    if (text.isEmpty()) return "";
    if (text.length() > limit)
      text =
          ToolArguments.clip(text, limit / 2)
              + "\n…用lookupClaims查完整记录…\n"
              + text.substring(text.length() - limit / 2);
    return "\n已写章节与结论（可复用编号，语义仍需核实）\n" + text;
  }

  VideoContext.VideoSegment segment(String id) {
    if (!id.matches("E[1-9][0-9]{0,7}")) throw new IllegalArgumentException("请提供E编号");
    int n = Integer.parseInt(id.substring(1));
    if (n > ctx.segments().size()) throw new IllegalArgumentException("证据编号不存在");
    return ctx.segments().get(n - 1);
  }

  String evidence(String id) {
    if (id.contains("-")) return require(id).display();
    var v = segment(id);
    return id + " " + v.startMs() + "-" + v.endMs() + "ms" + display(id);
  }

  // Infer coverage only from successful source reads, never search hits or IDs in error text.
  AgentReading coverage(
      AgentReading reading, AgentModel.Action action, int step, int pageSize, String raw) {
    var a = action.arguments();
    if (!Set.of("readTimeline", "readEvidence").contains(action.name())) return reading;
    int start = a.hasNonNull("offset") ? Math.toIntExact(number(a, "offset")) : 0;
    int end = Math.min(raw.length(), start + pageSize);
    if (end < raw.length() && end > start && Character.isHighSurrogate(raw.charAt(end - 1))) end--;
    if (action.name().equals("readEvidence")) {
      String id = field(a, "id", 32);
      if (!id.contains("-")) return reading.record(id, step, raw.length(), start, end);
      String parent = id.split("-", 2)[0];
      String whole = evidence(parent);
      int offset = whole.indexOf("\n" + raw);
      if (offset < 0) return reading;
      return reading.record(parent, step, whole.length(), offset + 1 + start, offset + 1 + end);
    }
    long at = parseMillis(a, "at"), until = a.hasNonNull("end") ? parseMillis(a, "end") : at + 1;
    int pos = 0;
    for (int i = 0; i < ctx.segments().size() && pos < end; i++) {
      var seg = ctx.segments().get(i);
      if (seg.startMs() >= until || seg.endMs() <= at) continue;
      String id = "E" + (i + 1);
      int length = evidence(id).length();
      reading =
          reading.record(id, step, length, Math.max(0, start - pos), Math.min(length, end - pos));
      pos += length + 1;
    }
    return reading;
  }

  String timeline(com.fasterxml.jackson.databind.JsonNode a) {
    long at = parseMillis(a, "at"), end = a.hasNonNull("end") ? parseMillis(a, "end") : at + 1;
    var out = new StringBuilder();
    for (int i = 0; i < ctx.segments().size(); i++) {
      var seg = ctx.segments().get(i);
      if (seg.startMs() < end && seg.endMs() > at) out.append(evidence("E" + (i + 1))).append('\n');
    }
    if (end <= at || out.isEmpty()) throw new IllegalArgumentException("该范围没有证据");
    return out.toString();
  }

  static boolean containsQuote(String sourceText, String quote) {
    if (sourceText == null || quote == null || quote.isBlank()) return false;
    if (sourceText.contains(quote)) return true;
    String normalizedQuote = normalizeQuote(quote);
    if (normalizedQuote.isEmpty()) return false;
    return normalizeQuote(sourceText).contains(normalizedQuote);
  }

  private static String normalizeQuote(String text) {
    StringBuilder out = new StringBuilder(text.length());
    boolean pendingSpace = false;
    for (int i = 0; i < text.length(); i++) {
      char c = text.charAt(i);
      if (Character.isWhitespace(c)) {
        pendingSpace = !out.isEmpty();
        continue;
      }
      if (pendingSpace) {
        out.append(' ');
        pendingSpace = false;
      }
      out.append(
          switch (c) {
            case '“', '”', '「', '」', '『', '』' -> '"';
            case '‘', '’' -> '\'';
            case '，' -> ',';
            case '。' -> '.';
            case '：' -> ':';
            case '；' -> ';';
            case '（' -> '(';
            case '）' -> ')';
            case '？' -> '?';
            case '！' -> '!';
            default -> c;
          });
    }
    return out.toString().trim();
  }
}
