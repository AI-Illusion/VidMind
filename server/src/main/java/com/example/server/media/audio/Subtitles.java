package com.example.server.media.audio;

import com.example.server.dto.TranscriptSegment;
import com.example.server.service.AgentExecutionBudget;
import com.example.server.utils.MediaProcessRunner;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;
import org.springframework.web.multipart.MultipartFile;

/** A sidecar belongs to this upload only. Never resolve an uploaded filename on the server. */
public final class Subtitles {
  private Subtitles() {}

  private static final int MAX_BYTES = 4 * 1024 * 1024;
  private static final String TIME = "((?:\\d{1,3}:)?[0-5]\\d:[0-5]\\d[.,]\\d{3})";
  private static final Pattern RANGE =
      Pattern.compile("^" + TIME + "\\s*-->\\s*" + TIME + "(?:\\s+.*)?$");
  private static final Pattern TAGS =
      Pattern.compile("<[^<>\\n]{1,200}>|\\{\\\\[^{}\\n]{1,200}\\}");

  public static String upload(MultipartFile file) throws IOException {
    if (file == null) return null;
    String name = String.valueOf(file.getOriginalFilename()).toLowerCase(Locale.ROOT);
    if (!(name.endsWith(".srt") || name.endsWith(".vtt")) || file.getSize() > MAX_BYTES)
      throw new IllegalArgumentException("请上传不超过 4 MiB 的 SRT 或 VTT 字幕");
    try {
      return StandardCharsets.UTF_8
          .newDecoder()
          .decode(java.nio.ByteBuffer.wrap(file.getBytes()))
          .toString();
    } catch (java.nio.charset.CharacterCodingException invalid) {
      throw new IllegalArgumentException("字幕需要使用 UTF-8 编码");
    }
  }

  static List<TranscriptSegment> parse(String content, long duration) {
    if (content == null || content.isBlank() || duration < 1) return List.of();
    List<TranscriptSegment> cues = new ArrayList<>();
    var lines = content.replace("\uFEFF", "").lines().iterator();
    long covered = 0, lastEnd = 0, largestGap = 0;
    while (lines.hasNext()) {
      String line = lines.next().strip();
      if (line.equals("NOTE")
          || line.startsWith("NOTE ")
          || line.equals("STYLE")
          || line.equals("REGION")) {
        while (lines.hasNext() && !lines.next().isBlank()) {}
        continue;
      }
      var match = RANGE.matcher(line);
      if (!match.matches()) continue;
      long start = millis(match.group(1)), end = Math.min(duration, millis(match.group(2)));
      StringBuilder body = new StringBuilder();
      while (lines.hasNext()) {
        String part = lines.next().strip();
        if (part.isEmpty()) break;
        if (part.contains("-->")) return List.of();
        if (!body.isEmpty()) body.append(' ');
        body.append(part);
      }
      String text =
          TAGS.matcher(body)
              .replaceAll("")
              .replace("&lt;", "<")
              .replace("&gt;", ">")
              .replace("&nbsp;", " ")
              .replace("&amp;", "&")
              .strip();
      if (end <= start || text.isBlank()) continue;
      if (cues.size() >= 50000
          || text.length() > 8192
          || (!cues.isEmpty() && start < cues.getLast().startMs())) return List.of();
      largestGap = Math.max(largestGap, start - lastEnd);
      covered += Math.max(0, end - Math.max(start, lastEnd));
      lastEnd = Math.max(lastEnd, end);
      cues.add(new TranscriptSegment(start, end, text));
    }
    // Avoid treating a title, a forced track, or a truncated file as a full lecture.
    largestGap = Math.max(largestGap, duration - lastEnd);
    if (covered < duration * 0.20
        || largestGap > Math.max(5000, Math.min(120000, duration * 0.25))
        || cues.size() < Math.ceil(duration / 60000.0)) return List.of();
    return List.copyOf(cues);
  }

  private static long millis(String timestamp) {
    var parts = timestamp.split("[:,.]");
    long value = 0;
    for (int i = 0; i < parts.length - 1; i++) value = 60 * value + Long.parseLong(parts[i]);
    return value * 1000 + Long.parseLong(parts[parts.length - 1]);
  }

  static List<TranscriptSegment> embedded(
      MediaProcessRunner tools, String video, Path work, MediaProcessRunner.Metadata metadata)
      throws IOException, InterruptedException {
    if (metadata.subtitleStreams().isEmpty()) return List.of();
    Files.createDirectories(work);
    for (int index : metadata.subtitleStreams()) {
      AgentExecutionBudget.check("读取内嵌字幕");
      Path file = work.resolve("sub-" + index + ".srt");
      try {
        tools.ffmpeg(
            List.of(
                "-y",
                "-v",
                "error",
                "-i",
                video,
                "-map",
                "0:" + index,
                "-c:s",
                "srt",
                "-fs",
                Integer.toString(MAX_BYTES + 1),
                file.toString()),
            null,
            Duration.ofSeconds(90));
        if (Files.size(file) > MAX_BYTES) continue;
        var cues = parse(Files.readString(file), metadata.durationMs());
        if (!cues.isEmpty()) return cues;
      } catch (IOException | IllegalStateException invalidTrack) {
        AgentExecutionBudget.propagateCancellation(invalidTrack);
      }
    }
    return List.of();
  }
}
