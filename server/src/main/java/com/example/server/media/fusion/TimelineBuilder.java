package com.example.server.media.fusion;

import com.example.server.dto.TranscriptSegment;
import com.example.server.dto.VideoContext;
import com.example.server.media.vision.VisualFrame;
import java.util.*;

/** Align speech and frames on the source timeline without changing their original timestamps. */
public final class TimelineBuilder {
  private TimelineBuilder() {}

  private static final long SEGMENT_MS = 60_000L;

  public static List<VideoContext.VideoSegment> merge(
      List<TranscriptSegment> transcripts, List<VisualFrame> frames, long durationMs) {
    Map<Long, SegmentBuilder> windows = new TreeMap<>();
    for (TranscriptSegment transcript : transcripts) {
      long windowStart = windowStart(transcript.startMs());
      if (transcript.startMs() >= durationMs) continue;
      var segment = windows.computeIfAbsent(windowStart, SegmentBuilder::new);
      segment.speech.add(
          new TranscriptSegment(
              transcript.startMs(), Math.min(durationMs, transcript.endMs()), transcript.text()));
      segment.transcripts.add(transcript.text());
    }
    for (VisualFrame frame : frames) {
      if (frame.timestampMs() < 0 || frame.timestampMs() >= durationMs) continue;
      long windowStart = windowStart(frame.timestampMs());
      SegmentBuilder segment = windows.computeIfAbsent(windowStart, SegmentBuilder::new);
      if (frame.text() == null) segment.missing.add(frame.timestampMs());
      else if (!frame.text().isBlank()) {
        segment.ocrTexts.add(frame.text());
        segment.ocrTimes.add(frame.timestampMs());
      }
      segment.evidenceFrames.add(VideoContext.encodeFrame(frame.timestampMs(), frame.reference()));
    }
    return windows.values().stream().map(s -> s.build(durationMs)).toList();
  }

  private static long windowStart(long timestampMs) {
    return timestampMs / SEGMENT_MS * SEGMENT_MS;
  }

  private static class SegmentBuilder {
    private final long startMs;
    private final List<TranscriptSegment> speech = new ArrayList<>();
    private final List<Long> missing = new ArrayList<>();
    private final List<Long> ocrTimes = new ArrayList<>();
    private final List<String> transcripts = new ArrayList<>();
    private final List<String> ocrTexts = new ArrayList<>();
    private final List<String> evidenceFrames = new ArrayList<>();

    private SegmentBuilder(long startMs) {
      this.startMs = startMs;
    }

    private VideoContext.VideoSegment build(long durationMs) {
      return new VideoContext.VideoSegment(
          startMs,
          Math.min(durationMs, startMs + SEGMENT_MS),
          String.join("\n", transcripts),
          ocrTexts,
          evidenceFrames,
          speech,
          ocrTimes,
          missing);
    }
  }
}
