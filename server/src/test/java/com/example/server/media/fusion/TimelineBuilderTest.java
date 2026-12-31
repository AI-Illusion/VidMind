package com.example.server.media.fusion;

import static org.junit.jupiter.api.Assertions.*;

import com.example.server.dto.TranscriptSegment;
import com.example.server.dto.VideoContext;
import com.example.server.media.vision.VisualFrame;
import java.util.List;
import org.junit.jupiter.api.Test;

class TimelineBuilderTest {
  @Test
  void alignsBothTracksAtMinuteBoundaryAndClampsLastSpeech() {
    var segments =
        TimelineBuilder.merge(
            List.of(
                new TranscriptSegment(30000, 60000, "前段"),
                new TranscriptSegment(60000, 90000, "后段")),
            List.of(
                new VisualFrame(59999, "标题", "a"),
                new VisualFrame(60000, "", "b"),
                new VisualFrame(60100, null, "c"),
                new VisualFrame(61500, "忽略", "d")),
            61000);
    assertEquals(2, segments.size());
    assertEquals(List.of(59999L), segments.getFirst().ocrTimes());
    assertEquals("前段", segments.getFirst().transcript());
    var last = segments.getLast();
    assertEquals(60000, last.startMs());
    assertEquals(61000, last.endMs());
    assertEquals(61000, last.speechParts().getFirst().endMs());
    assertTrue(last.ocrTexts().isEmpty());
    assertEquals(List.of(60100L), last.missingOcr());
    assertEquals(2, last.evidenceFrames().size());
  }

  @Test
  void preservesFrameOnlyAndSpeechOnlyWindowsWithoutInventingGaps() {
    var segments =
        TimelineBuilder.merge(
            List.of(new TranscriptSegment(120000, 125000, "内容")),
            List.of(new VisualFrame(2000, "", "a")),
            125000);
    assertEquals(
        List.of(0L, 120000L), segments.stream().map(VideoContext.VideoSegment::startMs).toList());
    assertTrue(new VideoContext("video", "goal", segments).hasCompleteVisualEvidence());
    assertTrue(segments.getFirst().transcript().isBlank());
    assertTrue(segments.getLast().evidenceFrames().isEmpty());
  }
}
