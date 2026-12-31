package com.example.server.controller;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import com.example.server.dto.AgentFeedback;
import com.example.server.dto.KnowledgeAskRequest;
import com.example.server.dto.KnowledgeAskResponse;
import com.example.server.entity.MediaFile;
import com.example.server.service.*;
import java.util.List;
import org.junit.jupiter.api.Test;

class AnalysisControllerTest {
  @Test
  void documentHistoryChecksOwnershipBeforeListingVersions() {
    var media = mock(MediaService.class);
    var store = mock(AgentCheckpointService.class);
    var controller =
        new AnalysisController(
            mock(AiService.class),
            mock(AnalysisDispatchService.class),
            store,
            mock(AgentEvaluationService.class),
            mock(AgentTelemetry.class),
            media,
            mock(TaskEventService.class),
            mock(AnalysisStatusService.class),
            Runnable::run);
    when(media.requireOwnedMetadata(7L, 4L)).thenThrow(new SecurityException());
    org.junit.jupiter.api.Assertions.assertThrows(
        SecurityException.class, () -> controller.history(7L, 4L));
    verifyNoInteractions(store);
    var entries =
        List.of(
            new AgentCheckpointService.HistoryEntry(8L, "archived", java.time.LocalDateTime.now()));
    when(store.history(7L)).thenReturn(entries);
    assertEquals(entries, controller.history(7L, 3L).data());
    verify(media).requireOwnedMetadata(7L, 3L);
  }

  @Test
  void revisionUsesBodyModeWhenQueryIsMissingAndAllowsExplicitQueryOverride() {
    AiService ai = mock(AiService.class);
    AnalysisDispatchService dispatch = mock(AnalysisDispatchService.class);
    MediaService media = mock(MediaService.class);
    MediaFile owned = new MediaFile();
    owned.setId(7L);
    when(media.requireOwnedMetadata(7L, 3L)).thenReturn(owned);
    when(ai.revisionGoal(any())).thenReturn("goal");
    when(dispatch.submit(any(), anyString(), any(), any()))
        .thenReturn(AnalysisDispatchService.SubmissionResult.ACCEPTED);
    when(dispatch.currentRun(7L, "goal")).thenReturn("11111111-1111-1111-1111-111111111111");
    when(dispatch.lookup(owned, "goal", "req-revise-1"))
        .thenReturn(null)
        .thenReturn("22222222-2222-2222-2222-222222222222");
    AnalysisController controller =
        new AnalysisController(
            ai,
            dispatch,
            mock(AgentCheckpointService.class),
            mock(AgentEvaluationService.class),
            mock(AgentTelemetry.class),
            media,
            mock(TaskEventService.class),
            mock(AnalysisStatusService.class),
            Runnable::run);
    AgentFeedback feedback =
        new AgentFeedback(
            7L, "goal", null, null, null, null, List.of("new task"), null, null, null, null);

    var first = controller.reviseAgentResult(feedback, null, 3L);
    assertEquals(202, first.getStatusCode().value());
    assertEquals("11111111-1111-1111-1111-111111111111", first.getHeaders().getFirst("X-Run-Id"));
    verify(dispatch).submit(owned, "goal", feedback, null);
    var second = controller.reviseAgentResult(feedback, "req-revise-1", 3L);
    assertEquals(202, second.getStatusCode().value());
    assertEquals("22222222-2222-2222-2222-222222222222", second.getHeaders().getFirst("X-Run-Id"));
    verify(dispatch).submit(owned, "goal", feedback, "req-revise-1");
  }

  @Test
  void knowledgeBaseAskChecksQuotaAndDelegatesNormalizedQuestion() {
    AnalysisDispatchService dispatch = mock(AnalysisDispatchService.class);
    CrossVideoKnowledgeService kb = mock(CrossVideoKnowledgeService.class);
    KnowledgeAskResponse expected = new KnowledgeAskResponse("综合回答", List.of(), 2, 2, 2, 320L);
    when(kb.ask(3L, "对比注意力机制", List.of(4L, 6L))).thenReturn(expected);
    AnalysisController controller =
        new AnalysisController(
            mock(AiService.class),
            dispatch,
            mock(AgentCheckpointService.class),
            mock(AgentEvaluationService.class),
            mock(AgentTelemetry.class),
            mock(MediaService.class),
            mock(TaskEventService.class),
            mock(AnalysisStatusService.class),
            kb,
            Runnable::run);

    var result =
        controller
            .askKnowledgeBase(new KnowledgeAskRequest("  对比注意力机制  ", List.of(4L, 6L)), 3L)
            .join();
    assertEquals(expected, result.data());
    verify(dispatch).requireAiQuota(3L);
    verify(kb).ask(3L, "对比注意力机制", List.of(4L, 6L));
  }
}
