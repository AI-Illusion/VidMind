package com.example.server.service;

import static org.junit.jupiter.api.Assertions.assertEquals;

import com.example.server.dto.AgentState;
import com.example.server.dto.AnalysisResult;
import com.example.server.dto.VideoContext;
import java.util.List;
import org.junit.jupiter.api.Test;

class AgentEvaluationServiceTest {
  @Test
  void countsEachReferencedSegmentOnceIncludingMidSegmentAnchors() {
    var context =
        new VideoContext(
            "course",
            "goal",
            List.of(
                new VideoContext.VideoSegment(0, 60000, "甲", List.of(), List.of()),
                new VideoContext.VideoSegment(60000, 120000, "乙", List.of(), List.of()),
                new VideoContext.VideoSegment(120000, 180000, "丙", List.of(), List.of())));
    var result =
        new AnalysisResult(
            "课",
            List.of("结论"),
            List.of(
                new AnalysisResult.Evidence(20000, "ASR", "甲", "甲"),
                new AnalysisResult.Evidence(30000, "ASR", "甲", "甲"),
                new AnalysisResult.Evidence(60000, "ASR", "乙", "乙"),
                new AnalysisResult.Evidence(180000, "ASR", "丙", "越界")),
            List.of(),
            List.of());
    var service = new AgentEvaluationService(null, new EvidenceVerificationService());
    var metrics = service.evaluate(context, new AgentState("goal", null, result, "", 1));
    assertEquals(2L, metrics.get("referencedSegments"));
    assertEquals(2.0 / 3, metrics.get("segmentReferenceRate"));
    assertEquals(0.75, metrics.get("timestampCoverageRate"));
    assertEquals(0L, service.evaluate(context, null).get("referencedSegments"));
  }
}
