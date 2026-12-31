package com.example.server.service;

import com.example.server.dto.AnalysisResult;
import com.example.server.dto.VideoContext;
import java.util.*;
import java.util.regex.Pattern;

/** Resolve visual references only against this video's timeline, including stored notes. */
final class GuideIllustrations {
  private static final Pattern REFERENCE =
      Pattern.compile("E([1-9]\\d{0,7})(?:-F([1-9]\\d{0,7})|:(\\d{1,12})(?:ms)?)");
  private static final Pattern WRAPPED_IMAGE =
      Pattern.compile("<img>\\h*(\\[\\[frame:[^\\r\\n]*?]])\\h*</img>");
  private static final Pattern VISUAL_SOURCE = Pattern.compile("(?m)^- \\[(\\d+:\\d{2})] OCR：");
  private static final Pattern TIME = Pattern.compile("\\[(\\d+:\\d{2}(?::\\d{2})?)]");

  private GuideIllustrations() {}

  static long timestamp(String value, VideoContext context) {
    var ref = REFERENCE.matcher(value);
    if (ref.matches()) {
      int segment = Integer.parseInt(ref.group(1)) - 1;
      if (context == null || segment >= context.segments().size()) return -1;
      var s = context.segments().get(segment);
      if (ref.group(2) != null) {
        int frame = Integer.parseInt(ref.group(2)) - 1;
        // F numbers index described frames, not the raw list (blank frames have no description).
        return frame < s.ocrTimes().size() ? s.ocrTimes().get(frame) : -1;
      }
      long ms = Long.parseLong(ref.group(3));
      return ms >= s.startMs() && ms < s.endMs() ? ms : -1;
    }
    long ms = GuideFrameRenderer.parseTimestampMs(value);
    if (ms != 0 || context == null || context.segments().isEmpty()) return ms;
    // A fade from black often occupies the first frame. Prefer the first identified opening image.
    var intro = context.segments().getFirst();
    for (int i = 0; i < intro.ocrTimes().size(); i++) {
      long at = intro.ocrTimes().get(i);
      if (at <= 10_000
          && !intro.ocrTexts().get(i).isBlank()
          && intro.evidenceFrames().stream()
              .anyMatch(f -> VideoContext.frameTimestampMs(f, -1) == at)) return at;
    }
    return ms;
  }

  static boolean requested(String goal) {
    return goal.startsWith("根据全片实际内容和知识密度生成完整图文笔记");
  }

  static String illustrate(String text, List<AnalysisResult.Evidence> evidence) {
    if (hasImage(text)) return text;
    for (var ref : evidence.reversed()) {
      if (ref.source().equals("OCR") && ref.refId().matches("E\\d+-F\\d+"))
        return text + marker(ref.timestampMs());
    }
    return text;
  }

  // Previous versions have only Markdown. Match a chapter's own inline citation to both the
  // original visual evidence list and an actual stored frame. Speech timestamps alone never
  // qualify.
  static String restore(String markdown, VideoContext context) {
    markdown = WRAPPED_IMAGE.matcher(markdown).replaceAll("$1");
    int appendix = markdown.indexOf("\n<details>");
    int ledger = markdown.lastIndexOf("\n### 原始时间戳证据\n");
    if (context == null || appendix < 0 || ledger < appendix) return markdown;
    var cited = new HashSet<Long>();
    var rows = VISUAL_SOURCE.matcher(markdown).region(ledger, markdown.length());
    while (rows.find()) cited.add(GuideFrameRenderer.parseTimestampMs(rows.group(1)) / 1000);
    if (cited.isEmpty()) return markdown;
    var frames = new HashMap<Long, Long>();
    for (var s : context.segments()) {
      var times = new HashSet<>(s.ocrTimes());
      for (String entry : s.evidenceFrames()) {
        long ms = VideoContext.frameTimestampMs(entry, -1);
        if (ms >= 0 && cited.contains(ms / 1000) && times.contains(ms)) frames.put(ms / 1000, ms);
      }
    }
    String[] chapters = markdown.substring(0, appendix).split("(?m)(?=^#{2,4} )");
    for (int i = 0; i < chapters.length; i++) {
      String part = chapters[i];
      if (!part.startsWith("##") || hasImage(part)) continue;
      var links = TIME.matcher(part);
      Long selected = null;
      while (links.find()) {
        long sec = GuideFrameRenderer.parseTimestampMs(links.group(1)) / 1000;
        if (frames.containsKey(sec)) selected = frames.get(sec);
      }
      if (selected != null) chapters[i] = part.stripTrailing() + marker(selected) + "\n\n";
    }
    return String.join("", chapters) + markdown.substring(appendix);
  }

  private static boolean hasImage(String text) {
    return text.contains("[[frame:")
        || text.contains("<frame:")
        || text.contains("![")
        || text.contains("<img");
  }

  private static String marker(long ms) {
    return "\n\n[[frame:" + ms + "ms|原片画面]]";
  }
}
