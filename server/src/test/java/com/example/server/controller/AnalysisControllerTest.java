package com.example.server.controller;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import com.example.server.dto.AgentFeedback;
import com.example.server.dto.AnalysisMode;
import com.example.server.dto.KnowledgeAskRequest;
import com.example.server.dto.KnowledgeAskResponse;
import com.example.server.entity.MediaFile;
import com.example.server.service.*;
import com.example.server.service.mode.ModeRouter;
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
            mock(ModeRouter.class),
            Runnable::run);
    when(media.requireOwnedMetadata(7L, 4L)).thenThrow(new SecurityException());
    org.junit.jupiter.api.Assertions.assertThrows(
        SecurityException.class, () -> controller.history(7L, 4L));
    verifyNoInteractions(store);
    var entries =
        List.of(
            new AgentCheckpointService.HistoryEntry(
                8L, "archived", java.time.LocalDateTime.now(), true));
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
    when(media.requireOwnedMetadata(7L, 3L)).thenReturn(owned);
    when(ai.revisionGoal(any())).thenReturn("goal");
    when(dispatch.submit(any(), anyString(), any(), any()))
        .thenReturn(AnalysisDispatchService.SubmissionResult.ACCEPTED);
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
            mock(ModeRouter.class),
            Runnable::run);
    AgentFeedback feedback =
        new AgentFeedback(
            7L,
            "goal",
            "LEARNING",
            null,
            null,
            null,
            null,
            List.of("new task"),
            null,
            null,
            null,
            null);

    assertEquals(202, controller.reviseAgentResult(feedback, null, 3L).getStatusCode().value());
    verify(dispatch).submit(owned, "goal", feedback, AnalysisMode.LEARNING);
    assertEquals(202, controller.reviseAgentResult(feedback, "REVIEW", 3L).getStatusCode().value());
    verify(dispatch).submit(owned, "goal", feedback, AnalysisMode.REVIEW);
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
            mock(ModeRouter.class),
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
