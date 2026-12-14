package com.example.server.service;

import com.example.server.dto.AgentState;
import com.example.server.dto.TaskStatus;
import com.example.server.dto.VideoContext;
import com.example.server.utils.MinioUtils;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

/** 将精讲正文中的 [[frame:MM:SS|说明]] 占位符实时解析为可点击跳转的 MinIO 预签名关键帧图片。 */
@Service
public class GuideFrameRenderer {

  private static final Logger log = LoggerFactory.getLogger(GuideFrameRenderer.class);
  private static final Pattern FRAME_TOKEN =
      Pattern.compile("\\[\\[frame:([^\\]|]+?)(?:\\|([^\\]]*))?\\]\\]");
  private static final long MAX_SNAP_DISTANCE_MS = 90_000L;

  private final AgentCheckpointService checkpointService;
  private final MinioUtils minioUtils;

  public GuideFrameRenderer(AgentCheckpointService checkpointService, MinioUtils minioUtils) {
    this.checkpointService = checkpointService;
    this.minioUtils = minioUtils;
  }

  public TaskStatus renderCompleted(Long mediaId, AgentState agentState) {
    TaskStatus base = TaskStatus.completed(agentState);
    if (mediaId == null || base.result() == null || !base.result().contains("[[frame:")) {
      return base;
    }
    String resolved = resolveFrames(mediaId, base.result());
    return new TaskStatus(base.state(), resolved, base.message());
  }

  public String resolveFrames(Long mediaId, String markdown) {
    if (mediaId == null || markdown == null || !markdown.contains("[[frame:")) {
      return markdown;
    }
    List<FrameCandidate> frames = loadFrames(mediaId);
    Matcher matcher = FRAME_TOKEN.matcher(markdown);
    StringBuilder out = new StringBuilder();
    while (matcher.find()) {
      String rawTime = matcher.group(1).trim();
      String rawCaption = matcher.group(2) == null ? "" : matcher.group(2).trim();
      long targetMs = parseTimestampMs(rawTime);
      String replacement = buildReplacement(targetMs, rawTime, rawCaption, frames);
      matcher.appendReplacement(out, Matcher.quoteReplacement(replacement));
    }
    matcher.appendTail(out);
    return out.toString();
  }

  private String buildReplacement(
      long targetMs, String rawTime, String rawCaption, List<FrameCandidate> frames) {
    if (targetMs < 0) {
      return rawCaption.isBlank() ? "" : rawCaption;
    }
    long targetSec = targetMs / 1000;
    String displayTime = formatTime(targetMs);
    String safeCaption = sanitizeCaption(rawCaption.isBlank() ? "关键画面" : rawCaption);
    FrameCandidate nearest = findNearest(frames, targetMs);
    if (nearest != null) {
      try {
        String url = minioUtils.readableSource(nearest.objectName());
        if (url != null && !url.isBlank()) {
          long frameSec = nearest.timestampMs() / 1000;
          String frameTime = formatTime(nearest.timestampMs());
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
        log.warn(
            "guide_frame_presign_failed object={} target={}", nearest.objectName(), rawTime, e);
      }
    }
    return "[" + displayTime + "](" + "#video-t=" + targetSec + ") " + safeCaption;
  }

  private List<FrameCandidate> loadFrames(Long mediaId) {
    VideoContext context;
    try {
      context = checkpointService.loadContext(mediaId);
    } catch (RuntimeException e) {
      log.warn("guide_frame_context_load_failed mediaId={}", mediaId, e);
      return List.of();
    }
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

  private FrameCandidate findNearest(List<FrameCandidate> frames, long targetMs) {
    FrameCandidate best = null;
    long bestDiff = Long.MAX_VALUE;
    for (FrameCandidate frame : frames) {
      long diff = Math.abs(frame.timestampMs() - targetMs);
      if (diff < bestDiff) {
        bestDiff = diff;
        best = frame;
      }
    }
    return best != null && bestDiff <= MAX_SNAP_DISTANCE_MS ? best : null;
  }

  static long parseTimestampMs(String raw) {
    if (raw == null || raw.isBlank()) return -1L;
    String value = raw.trim();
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
