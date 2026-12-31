package com.example.server.service;

import com.example.server.dto.AgentState;
import com.example.server.dto.TaskStatus;
import com.example.server.dto.VideoContext;
import com.example.server.utils.MediaProcessRunner;
import com.example.server.utils.MinioUtils;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

/** 将精讲正文中的 [[frame:MM:SS|说明]] 占位符实时解析为可点击跳转的 MinIO 预签名关键帧图片。 */
@Service
public class GuideFrameRenderer {

  private static final Logger log = LoggerFactory.getLogger(GuideFrameRenderer.class);
  private static final Pattern INLINE_TIME =
      Pattern.compile("(?<=\\S)\\[\\[frame:([^|\\]\\r\\n]+)\\|\\d{1,3}:\\d{2}(?::\\d{2})?\\]\\]");
  private static final Pattern FRAME_TOKEN =
      Pattern.compile("\\[\\[frame:([^\\]|]+?)(?:\\|([^\\]]*))?\\]\\]");
  // Some models emit standalone <frame:117067ms|caption> lines. Normalize before
  // both frame lookup and rendering, including for documents already in storage.
  private static final Pattern ANGLE_FRAME_LINE =
      Pattern.compile(
          "(?m)^\\h*<frame:\\h*(\\d{1,12}(?:ms|s|(?::\\d{1,2}){1,2})?)\\h*(?:\\|([^\\r\\n]*))?>\\h*$");
  private static final long EXACT_SNAP_DISTANCE_MS = 10_000L;
  private static final long MAX_SNAP_DISTANCE_MS = 90_000L;
  private static final int MAX_ONDEMAND_EXTRACTIONS_PER_RENDER = 16;
  private static final Duration EXTRACT_TIMEOUT = Duration.ofSeconds(20);

  private final AgentCheckpointService checkpointService;
  private final MinioUtils minioUtils;
  private final MediaProcessRunner mediaProcessRunner;

  public GuideFrameRenderer(AgentCheckpointService checkpointService, MinioUtils minioUtils) {
    this(checkpointService, minioUtils, null);
  }

  @Autowired
  public GuideFrameRenderer(
      AgentCheckpointService checkpointService,
      MinioUtils minioUtils,
      MediaProcessRunner mediaProcessRunner) {
    this.checkpointService = checkpointService;
    this.minioUtils = minioUtils;
    this.mediaProcessRunner = mediaProcessRunner;
  }

  public TaskStatus renderCompleted(Long mediaId, AgentState agentState) {
    TaskStatus base = TaskStatus.completed(agentState);
    return new TaskStatus(base.state(), resolveFrames(mediaId, base.result()), base.message());
  }

  public String resolveFrames(Long mediaId, String markdown) {
    return render(mediaId, markdown, true);
  }

  // Workspace snapshots are polled repeatedly. Never launch ffmpeg for a draft.
  String preview(Long mediaId, String markdown) {
    return render(mediaId, markdown, false);
  }

  private String render(Long mediaId, String markdown, boolean allowExtraction) {
    if (mediaId == null || markdown == null) return markdown;
    markdown = markdown.replace("</h2_placeholder>", "");
    if (markdown.contains("<frame:")) {
      markdown =
          ANGLE_FRAME_LINE
              .matcher(markdown)
              .replaceAll(
                  match -> {
                    String caption = match.group(2) == null ? "" : sanitizeCaption(match.group(2));
                    return Matcher.quoteReplacement(
                        "[[frame:" + match.group(1) + "|" + caption + "]]");
                  });
    }
    if (!markdown.contains("[[frame:")) return markdown;
    VideoContext context = loadContext(mediaId);
    markdown = GuideIllustrations.restore(markdown, context);
    // A time-only reference inside a sentence is a seek link. Only separate illustrations
    // or descriptive captions should interrupt the text with an image.
    markdown =
        INLINE_TIME
            .matcher(markdown)
            .replaceAll(
                match -> {
                  long ms = GuideIllustrations.timestamp(match.group(1).trim(), context);
                  return ms < 0 ? "" : "[" + formatTime(ms) + "]";
                });
    List<FrameCandidate> frames = extractPreloadedFrames(context);
    Map<Long, FrameCandidate> onDemandCache =
        allowExtraction ? prefetchMissingFrames(mediaId, context, markdown, frames) : Map.of();

    Matcher matcher = FRAME_TOKEN.matcher(markdown);
    StringBuilder out = new StringBuilder();
    while (matcher.find()) {
      String rawTime = matcher.group(1).trim();
      String rawCaption = matcher.group(2) == null ? "" : matcher.group(2).trim();
      long targetMs = GuideIllustrations.timestamp(rawTime, context);
      String replacement = buildReplacement(targetMs, rawTime, rawCaption, frames, onDemandCache);
      matcher.appendReplacement(out, Matcher.quoteReplacement(replacement));
    }
    matcher.appendTail(out);
    return out.toString();
  }

  private Map<Long, FrameCandidate> prefetchMissingFrames(
      Long mediaId, VideoContext context, String markdown, List<FrameCandidate> frames) {
    if (mediaProcessRunner == null
        || context == null
        || !minioUtils.isManagedFile(context.source())) {
      return Map.of();
    }
    long maxMs =
        context.segments().isEmpty()
            ? Long.MAX_VALUE
            : Math.max(0L, context.timelineEndMs() - 1000L);
    Map<Long, Long> toResolve = new LinkedHashMap<>();
    Matcher matcher = FRAME_TOKEN.matcher(markdown);
    while (matcher.find() && toResolve.size() < MAX_ONDEMAND_EXTRACTIONS_PER_RENDER) {
      long targetMs = GuideIllustrations.timestamp(matcher.group(1).trim(), context);
      if (targetMs < 0) continue;
      if (findNearest(frames, targetMs, EXACT_SNAP_DISTANCE_MS) != null) continue;
      long clampedMs = Math.min(targetMs, maxMs);
      long sec = clampedMs / 1000L;
      toResolve.putIfAbsent(sec, clampedMs);
    }
    if (toResolve.isEmpty()) return Map.of();

    Map<Long, FrameCandidate> resolved = new ConcurrentHashMap<>();
    String readableVideo;
    try {
      readableVideo = minioUtils.readableSource(context.source());
    } catch (RuntimeException e) {
      log.warn("guide_frame_source_presign_failed mediaId={}", mediaId, e);
      return Map.of();
    }
    if (readableVideo == null || readableVideo.isBlank()) return Map.of();

    try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
      List<Future<?>> tasks = new ArrayList<>(toResolve.size());
      for (var entry : toResolve.entrySet()) {
        long sec = entry.getKey();
        long tsMs = entry.getValue();
        tasks.add(
            executor.submit(
                () -> {
                  FrameCandidate frame = ensureGuideFrame(mediaId, readableVideo, sec, tsMs);
                  if (frame != null) resolved.put(sec, frame);
                }));
      }
      for (Future<?> task : tasks) {
        try {
          task.get();
        } catch (InterruptedException e) {
          Thread.currentThread().interrupt();
          break;
        } catch (Exception e) {
          log.warn("guide_frame_ondemand_task_failed mediaId={}", mediaId, e);
        }
      }
    }
    return resolved;
  }

  private FrameCandidate ensureGuideFrame(
      Long mediaId, String readableVideo, long sec, long timestampMs) {
    String objectName = "evidence-frames/guide-" + mediaId + "-" + sec + "s.jpg";
    try {
      if (minioUtils.objectExists(objectName)) {
        return new FrameCandidate(timestampMs, minioUtils.objectUrl(objectName));
      }
    } catch (RuntimeException e) {
      log.warn("guide_frame_stat_failed object={}", objectName, e);
    }

    Path tempFrame = null;
    Path tempLog = null;
    try {
      tempFrame = Files.createTempFile("vidmind-guide-frame-", ".jpg");
      tempLog = Files.createTempFile("vidmind-guide-frame-", ".log");
      mediaProcessRunner.ffmpeg(
          List.of(
              "-y",
              "-ss",
              Long.toString(sec),
              "-i",
              readableVideo,
              "-frames:v",
              "1",
              "-vf",
              "scale=min(1280\\,iw):-2",
              tempFrame.toString()),
          tempLog,
          EXTRACT_TIMEOUT);
      long size = Files.size(tempFrame);
      if (size <= 0) return null;
      try (InputStream in = Files.newInputStream(tempFrame)) {
        String url = minioUtils.uploadObject(objectName, in, size, "image/jpeg");
        return new FrameCandidate(timestampMs, url);
      }
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      return null;
    } catch (Exception e) {
      log.warn("guide_frame_ondemand_extract_failed mediaId={} sec={}", mediaId, sec, e);
      return null;
    } finally {
      if (tempLog != null) MediaProcessRunner.deleteTemporaryOutput(tempLog);
      if (tempFrame != null) MediaProcessRunner.deleteTemporaryOutput(tempFrame);
    }
  }

  private String buildReplacement(
      long targetMs,
      String rawTime,
      String rawCaption,
      List<FrameCandidate> frames,
      Map<Long, FrameCandidate> onDemandCache) {
    if (targetMs < 0) {
      return sanitizeCaption(rawCaption);
    }
    long targetSec = targetMs / 1000;
    String displayTime = formatTime(targetMs);
    String safeCaption = sanitizeCaption(rawCaption.isBlank() ? "关键画面" : rawCaption);
    FrameCandidate chosen = findNearest(frames, targetMs, EXACT_SNAP_DISTANCE_MS);
    if (chosen == null) chosen = onDemandCache.get(targetSec);
    if (chosen == null && !onDemandCache.isEmpty()) {
      chosen =
          onDemandCache.values().stream()
              .min(Comparator.comparingLong(c -> Math.abs(c.timestampMs() - targetMs)))
              .filter(c -> Math.abs(c.timestampMs() - targetMs) <= MAX_SNAP_DISTANCE_MS)
              .orElse(null);
    }
    if (chosen == null) chosen = findNearest(frames, targetMs, MAX_SNAP_DISTANCE_MS);
    if (chosen != null) {
      try {
        String url = minioUtils.readableSource(chosen.objectName());
        if (url != null && !url.isBlank()) {
          long frameSec = chosen.timestampMs() / 1000;
          String frameTime = formatTime(chosen.timestampMs());
          return "[!["
              + safeCaption
              + " · "
              + frameTime
              + "]("
              + url
              + " \"video-frame:"
              + frameSec
              + "\")](#video-t="
              + frameSec
              + ")";
        }
      } catch (RuntimeException e) {
        log.warn("guide_frame_presign_failed object={} target={}", chosen.objectName(), rawTime, e);
      }
    }
    return "[" + displayTime + "](" + "#video-t=" + targetSec + ") " + safeCaption;
  }

  private VideoContext loadContext(Long mediaId) {
    try {
      return checkpointService.loadContext(mediaId);
    } catch (RuntimeException e) {
      log.warn("guide_frame_context_load_failed mediaId={}", mediaId, e);
      return null;
    }
  }

  private List<FrameCandidate> extractPreloadedFrames(VideoContext context) {
    if (context == null || context.segments().isEmpty()) return List.of();
    List<FrameCandidate> candidates = new ArrayList<>();
    for (VideoContext.VideoSegment segment : context.segments()) {
      List<String> rawFrames = segment.evidenceFrames();
      int count = rawFrames.size();
      long span = Math.max(1L, segment.endMs() - segment.startMs());
      for (int i = 0; i < count; i++) {
        String entry = rawFrames.get(i);
        String objectName = VideoContext.frameObject(entry);
        if (objectName.isBlank()
            || objectName.startsWith("#")
            || objectName.contains("#timestampMs=")) continue;
        long fallbackMs = segment.startMs() + (span * i) / Math.max(1, count);
        long ts = VideoContext.frameTimestampMs(entry, fallbackMs);
        candidates.add(new FrameCandidate(ts, objectName));
      }
    }
    candidates.sort(Comparator.comparingLong(FrameCandidate::timestampMs));
    return candidates;
  }

  private FrameCandidate findNearest(
      List<FrameCandidate> frames, long targetMs, long maxDistanceMs) {
    FrameCandidate best = null;
    long bestDiff = Long.MAX_VALUE;
    for (FrameCandidate frame : frames) {
      long diff = Math.abs(frame.timestampMs() - targetMs);
      if (diff < bestDiff) {
        bestDiff = diff;
        best = frame;
      }
    }
    return best != null && bestDiff <= maxDistanceMs ? best : null;
  }

  static long parseTimestampMs(String raw) {
    if (raw == null || raw.isBlank()) return -1L;
    String value = raw.trim();
    if (value.length() > 14) return -1L;
    if (value.matches("\\d+")) {
      long num = Long.parseLong(value);
      return num >= 1000 ? num : num * 1000L;
    }
    if (value.endsWith("ms") && value.substring(0, value.length() - 2).matches("\\d+")) {
      return Long.parseLong(value.substring(0, value.length() - 2));
    }
    if (value.endsWith("s") && value.substring(0, value.length() - 1).matches("\\d+")) {
      return Long.parseLong(value.substring(0, value.length() - 1)) * 1000L;
    }
    String[] parts = value.split(":");
    if (parts.length == 2 || parts.length == 3) {
      try {
        long seconds = 0;
        for (String part : parts) {
          long partVal = Long.parseLong(part.trim());
          if (partVal < 0) return -1L;
          seconds = seconds * 60 + partVal;
        }
        return seconds * 1000L;
      } catch (NumberFormatException ignored) {
        return -1L;
      }
    }
    return -1L;
  }

  private static String sanitizeCaption(String caption) {
    return caption.replaceAll("[\\[\\]\"\\r\\n]+", " ").replaceAll("\\s+", " ").trim();
  }

  private static String formatTime(long timestampMs) {
    long totalSeconds = Math.max(0L, timestampMs / 1000L);
    long hours = totalSeconds / 3600;
    long minutes = (totalSeconds % 3600) / 60;
    long seconds = totalSeconds % 60;
    if (hours > 0) {
      return String.format("%02d:%02d:%02d", hours, minutes, seconds);
    }
    return String.format("%02d:%02d", minutes, seconds);
  }

  private record FrameCandidate(long timestampMs, String objectName) {}
}
