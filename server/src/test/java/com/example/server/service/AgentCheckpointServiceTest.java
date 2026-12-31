package com.example.server.service;

import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.example.server.dto.AgentState;
import com.example.server.dto.TaskStage;
import com.example.server.repository.AgentCheckpointRepository;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.data.redis.core.StringRedisTemplate;

class AgentCheckpointServiceTest {

  @Test
  void persistsRevisionBeforeReplacingGoalCheckpoints() {
    StringRedisTemplate redis = mock(StringRedisTemplate.class);
    AgentCheckpointRepository repository = mock(AgentCheckpointRepository.class);
    AgentCheckpointService service =
        new AgentCheckpointService(
            redis,
            new ObjectMapper(),
            repository,
            mock(org.springframework.jdbc.core.JdbcTemplate.class));
    AgentState.AgentPlan plan = new AgentState.AgentPlan("重新审查", List.of("核验第一条结论"));

    service.stageRevision(7L, "审查视频", plan);

    ArgumentCaptor<Object> revision = ArgumentCaptor.forClass(Object.class);
    verify(repository)
        .writeStandalone(
            eq(7L),
            anyString(),
            anyString(),
            eq("revision"),
            eq(TaskStage.REVISION_PENDING),
            revision.capture());
    when(repository.read(anyLong(), anyString(), anyString(), eq("revision"), any(Class.class)))
        .thenReturn(revision.getValue());

    assertTrue(service.beginStagedRevision(7L, "审查视频"));
    verify(repository).deleteByPrefix(eq(7L), anyString());
    verify(repository)
        .write(
            eq(7L),
            anyString(),
            anyString(),
            anyString(),
            eq("plan"),
            eq(TaskStage.PLAN_COMPLETED),
            eq(plan));
    verify(repository)
        .writeStandalone(
            eq(7L),
            anyString(),
            anyString(),
            eq("revision"),
            eq(TaskStage.REVISION_APPLIED),
            any());
  }

  @Test
  void aDifferentModelOrPromptRevisionCannotResumeAnOldNotebook() {
    var redis = mock(StringRedisTemplate.class);
    var repo = mock(AgentCheckpointRepository.class);
    var service =
        new AgentCheckpointService(
            redis,
            new ObjectMapper(),
            repo,
            mock(org.springframework.jdbc.core.JdbcTemplate.class));
    service.configureAgent("model1", "one");
    String before = service.version();
    service.configureAgent("model2", "one");
    org.junit.jupiter.api.Assertions.assertNotEquals(before, service.version());
    String after = service.version();
    service.configureAgent("model2", "two");
    org.junit.jupiter.api.Assertions.assertNotEquals(after, service.version());
  }

  @Test
  void switchingVisionProviderIsolatesMediaSchemaVersion() {
    var redis = mock(StringRedisTemplate.class);
    var repo = mock(AgentCheckpointRepository.class);
    var db = mock(org.springframework.jdbc.core.JdbcTemplate.class);

    var dsService = new AgentCheckpointService(redis, new ObjectMapper(), repo, db);
    var dsVision =
        new com.example.server.utils.VisionClient(
            "ds-key", "https://api.deepseek.com/v1/chat/completions", "deepseek-flash", 3, null);
    dsService.configureMediaSchema(
        "qwen3-asr-0.6b", "http://127.0.0.1:18000/v1/chat/completions", "1", dsVision);
    dsService.isolateSchema();

    var qwenService = new AgentCheckpointService(redis, new ObjectMapper(), repo, db);
    var qwenVision =
        new com.example.server.utils.VisionClient(
            "qwen-key",
            "https://dashscope.aliyuncs.com/compatible-mode/v1/chat/completions",
            "qwen3.7-flash",
            3,
            null);
    qwenService.configureMediaSchema(
        "qwen3-asr-0.6b", "http://127.0.0.1:18000/v1/chat/completions", "1", qwenVision);
    qwenService.isolateSchema();

    org.junit.jupiter.api.Assertions.assertNotEquals(dsService.version(), qwenService.version());
  }

  @Test
  void repairedContextReplacesCachedEvidenceAndInvalidatesOnlyItsDerivatives() {
    var redis = mock(StringRedisTemplate.class);
    org.springframework.data.redis.core.HashOperations<String, Object, Object> hashes =
        mock(org.springframework.data.redis.core.HashOperations.class);
    when(redis.opsForHash()).thenReturn(hashes);
    var mapper = mock(com.example.server.mapper.AgentCheckpointMapper.class);
    var json = new ObjectMapper();
    var repo = new AgentCheckpointRepository(redis, json, mapper);
    var checkpoints = new AgentCheckpointService(redis, json, repo, null);
    var hot = new java.util.HashMap<Object, Object>();
    org.mockito.Mockito.doAnswer(
            call -> {
              hot.putAll(call.getArgument(1, java.util.Map.class));
              return null;
            })
        .when(hashes)
        .putAll(eq("agent:checkpoint:7"), any());
    when(hashes.get(eq("agent:checkpoint:7"), any()))
        .thenAnswer(call -> hot.get(call.getArgument(1)));
    org.mockito.Mockito.doAnswer(
            call -> {
              var keys = (Object[]) call.getRawArguments()[1];
              for (var key : keys) hot.remove(key);
              return (long) keys.length;
            })
        .when(hashes)
        .delete(eq("agent:checkpoint:7"), any(Object[].class));
    var context =
        new com.example.server.dto.VideoContext(
            "source",
            "temporary",
            List.of(
                new com.example.server.dto.VideoContext.VideoSegment(
                    0, 60000, "语音", List.of("已恢复"), List.of("frame"))),
            125000);
    checkpoints.saveChunks(
        7L,
        List.of(
            new com.example.server.dto.VideoChunk(
                0, 60000, "旧稿", List.of(), List.of(), List.of(1.0))));
    checkpoints.saveInsight(7L, new com.example.server.dto.VideoInsight("旧概览", List.of("问题")));
    hot.put("other", "preserve");
    org.junit.jupiter.api.Assertions.assertNotNull(checkpoints.loadChunks(7L));
    org.junit.jupiter.api.Assertions.assertNotNull(checkpoints.insight(7L));
    checkpoints.saveRepairedContext(7L, context);
    org.junit.jupiter.api.Assertions.assertNull(checkpoints.loadChunks(7L));
    org.junit.jupiter.api.Assertions.assertNull(checkpoints.insight(7L));
    org.junit.jupiter.api.Assertions.assertEquals(
        context.withGoal(""), checkpoints.loadContext(7L));
    org.junit.jupiter.api.Assertions.assertEquals("preserve", hot.get("other"));
    verify(mapper).delete(7L, "media:chunks:v3");
    verify(mapper).delete(7L, "media:insight:chunks:v3:agent5");
    verify(mapper).delete(7L, checkpoints.pendingVectorKey());
    org.mockito.Mockito.verify(mapper, org.mockito.Mockito.times(3)).delete(anyLong(), anyString());
  }
}
