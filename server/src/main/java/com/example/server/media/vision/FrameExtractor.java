package com.example.server.media.vision;

import com.example.server.service.AgentExecutionBudget;
import com.example.server.service.AgentTelemetry;
import com.example.server.utils.MediaProcessRunner;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import java.util.zip.CRC32;
import org.springframework.stereotype.Service;

@Service
public class FrameExtractor {
  private final MediaProcessRunner processes;
  private final AgentTelemetry telemetry;

  public FrameExtractor(MediaProcessRunner processes, AgentTelemetry telemetry) {
    this.processes = processes;
    this.telemetry = telemetry;
  }

  // Both passes use the same time-based select, even for variable frame rate inputs.
  // 24 small previews per reserved JPEG take under half of its 1 MiB disk allowance.
  private static final int PREVIEWS_PER_FRAME = 24;
  private static final Pattern PTS_TIME =
      Pattern.compile("\\bn:\\s*(\\d+)\\s+pts:.*?pts_time:([0-9.eE+-]+)");

  record CandidateFrame(int index, Path file, long timestampMs, long imageHash) {
    String cacheField() {
      return index + ":" + timestampMs + ":" + Long.toHexString(imageHash);
    }
  }

  List<CandidateFrame> extract(
      String videoPath, Path frameDir, String traceId, long durationMs, int frameLimit)
      throws Exception {
    Files.createDirectories(frameDir);
    int limit = frameLimit * PREVIEWS_PER_FRAME;
    long interval = Math.max(250L, Math.ceilDiv(durationMs, limit));
    String sample =
        "select=isnan(prev_selected_t)+gte(t-prev_selected_t\\,"
            + java.math.BigDecimal.valueOf(interval, 3).toPlainString()
            + ")";
    List<Pick> picks = scan(videoPath, frameDir, sample, interval, durationMs, frameLimit, traceId);
    if (picks.isEmpty()) throw new IOException("视频没有可用预览帧");
    List<Path> frames = export(videoPath, frameDir, sample, picks);
    return select(frames, picks.stream().map(Pick::timeMs).toList(), traceId, durationMs);
  }

  private record Pick(int index, long timeMs) {}

  private List<Pick> scan(
      String videoPath,
      Path frameDir,
      String sample,
      long interval,
      long durationMs,
      int frameLimit,
      String traceId)
      throws Exception {
    int limit = frameLimit * PREVIEWS_PER_FRAME;
    Path previews = Files.createTempFile(frameDir, "preview-", ".gray");
    List<Pick> picks = new ArrayList<>();
    try {
      List<Long> times = new ArrayList<>();
      scanTimes(
          List.of(
              "-y",
              "-i",
              videoPath,
              "-vf",
              sample
                  + ",scale="
                  + FrameSelector.WIDTH
                  + ":"
                  + FrameSelector.HEIGHT
                  + ":flags=area,format=gray,showinfo=checksum=0",
              "-fps_mode",
              "passthrough",
              "-frames:v",
              Integer.toString(limit),
              "-f",
              "rawvideo",
              previews.toString()),
          times,
          limit);
      FrameSelector selector = new FrameSelector(durationMs, frameLimit);
      try (var input = Files.newInputStream(previews)) {
        for (int i = 0; i < limit && picks.size() < frameLimit; i++) {
          if (Thread.currentThread().isInterrupted()) throw new InterruptedException();
          byte[] frame = input.readNBytes(FrameSelector.BYTES);
          if (frame.length == 0) break;
          if (frame.length != FrameSelector.BYTES) throw new IOException("预览帧不完整");
          long time = i < times.size() ? times.get(i) : -1L;
          if (time < 0) {
            telemetry.increment(traceId, "estimatedFrameTimestamps", 1);
            time = estimateTimestamp(times, i, durationMs, interval);
          }
          if (time >= durationMs) break;
          if (selector.accept(frame, time)) picks.add(new Pick(i, time));
        }
      }
      return picks;
    } finally {
      MediaProcessRunner.deleteTemporaryOutput(previews);
    }
  }

  // Match exact preview indices. A file avoids Windows command-line length limits.
  private List<Path> export(String videoPath, Path frameDir, String sample, List<Pick> picks)
      throws IOException, InterruptedException {
    Path filter = Files.createTempFile(frameDir, "frames-", ".txt");
    try {
      Files.writeString(
          filter,
          sample
              + ",select='"
              + match(picks, 0, picks.size())
              + "',scale=w=min(1920\\,iw):h=min(1080\\,ih):force_original_aspect_ratio=decrease");
      processes.ffmpeg(
          List.of(
              "-y",
              "-i",
              videoPath,
              "-/filter:v",
              filter.toString(),
              "-fps_mode",
              "passthrough",
              "-frames:v",
              Integer.toString(picks.size()),
              frameDir.resolve("frame_%06d.jpg").toString()),
          null,
          Duration.ofMinutes(15));
    } finally {
      MediaProcessRunner.deleteTemporaryOutput(filter);
    }
    List<Path> frames = new ArrayList<>(picks.size());
    for (int i = 1; i <= picks.size(); i++) {
      Path frame = frameDir.resolve(String.format(java.util.Locale.ROOT, "frame_%06d.jpg", i));
      if (!Files.isRegularFile(frame) || Files.size(frame) == 0)
        throw new IOException("关键帧数量与预览时间不匹配");
      frames.add(frame);
    }
    return frames;
  }

  // Balanced expression keeps filter depth logarithmic even for the 5000-frame budget.
  private static String match(List<Pick> picks, int from, int to) {
    if (to - from == 1) return "eq(n," + picks.get(from).index() + ")";
    int middle = (from + to) / 2;
    return "if(lt(n,%s),%s,%s)"
        .formatted(picks.get(middle).index(), match(picks, from, middle), match(picks, middle, to));
  }

  List<CandidateFrame> select(
      List<Path> frameFiles, List<Long> timestamps, String traceId, long durationMs)
      throws Exception {
    List<CandidateFrame> candidates = new ArrayList<>(frameFiles.size());
    Long previousHash = null;
    int deduplicated = 0;
    for (int i = 0; i < frameFiles.size(); i++) {
      if (Thread.currentThread().isInterrupted())
        throw new InterruptedException("Frame selection interrupted");
      if (timestamps.get(i) >= durationMs) continue;
      Path frameFile = frameFiles.get(i);
      // Near duplicates were removed per tile. A coarse whole-image hash would
      // discard the very diagrams and code edits we just selected.
      var checksum = new CRC32();
      checksum.update(Files.readAllBytes(frameFile));
      long imageHash = checksum.getValue();
      if (previousHash != null
          && previousHash == imageHash
          && Files.mismatch(candidates.getLast().file(), frameFile) == -1) {
        deduplicated++;
        continue;
      }
      previousHash = imageHash;
      long timestampMs = timestamps.get(i);
      candidates.add(new CandidateFrame(i, frameFile, timestampMs, imageHash));
    }
    if (deduplicated > 0) telemetry.increment(traceId, "ocrFramesDeduplicated", deduplicated);

    return candidates;
  }

  long duration(String source) throws IOException, InterruptedException {
    return processes.probe(source).durationMs();
  }

  void snapshot(String source, long at, Path output) throws IOException, InterruptedException {
    AgentExecutionBudget.check("画面检查");
    processes.ffmpeg(
        List.of(
            "-y",
            "-ss",
            Double.toString(at / 1000.0),
            "-i",
            source,
            "-frames:v",
            "1",
            "-vf",
            "scale=min(1280\\,iw):-2",
            output.toString()),
        null,
        Duration.ofMillis(Math.min(30000, AgentExecutionBudget.remainingMillis())));
    AgentExecutionBudget.check("视觉审阅");
    if (Files.size(output) == 0) throw new IOException("该时间点未取到视频帧");
  }

  private void scanTimes(List<String> command, List<Long> timestamps, int limit)
      throws IOException, InterruptedException {
    Path logPath = Files.createTempFile("vidmind-ffmpeg-", ".log");
    try {
      processes.ffmpeg(command, logPath, Duration.ofMinutes(15));
      try (Stream<String> lines = Files.lines(logPath)) {
        lines.forEach(line -> appendTimestamp(line, timestamps, limit));
      }
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw e;
    } finally {
      MediaProcessRunner.deleteTemporaryOutput(logPath);
    }
  }

  private void appendTimestamp(String line, List<Long> timestamps, int limit) {
    if (!line.contains("showinfo")) return;
    Matcher matcher = PTS_TIME.matcher(line);
    if (!matcher.find()) return;
    int n = Integer.parseInt(matcher.group(1));
    if (n >= limit) return;
    while (timestamps.size() <= n) timestamps.add(-1L);
    timestamps.set(n, Math.round(Double.parseDouble(matcher.group(2)) * 1000));
  }

  static long estimateTimestamp(List<Long> times, int i, long durationMs, long interval) {
    int left = Math.min(i - 1, times.size() - 1);
    while (left >= 0 && times.get(left) < 0) left--;
    int right = i + 1;
    while (right < times.size() && times.get(right) < 0) right++;
    long start = left < 0 ? 0 : times.get(left);
    long time =
        right < times.size()
            ? start
                + (times.get(right) - start) * (i - Math.max(0, left)) / (right - Math.max(0, left))
            : start + (i - Math.max(0, left)) * interval;
    return Math.max(0, Math.min(durationMs - 1, time));
  }
}
