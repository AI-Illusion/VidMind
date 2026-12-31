package com.example.server.service;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.example.server.dto.AnalysisTaskMsg;
import com.example.server.utils.MediaProcessRunner;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import org.apache.rocketmq.spring.core.RocketMQTemplate;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionTemplate;

class InfrastructureSmokeTest {
  @Test
  @EnabledIfEnvironmentVariable(named = "VIDMIND_MEDIA_IT", matches = "1")
  void realVideoDurationAndStreamDetection(@TempDir Path temp) throws Exception {
    var tools = new MediaProcessRunner(1, 1, "");
    String output = temp.resolve("short.mp4").toString();
    tools.ffmpeg(
        List.of(
            "-y", "-f", "lavfi", "-i", "color=c=black:s=160x90:r=10:d=2", "-c:v", "mpeg4", output),
        null,
        Duration.ofSeconds(30));
    var meta = tools.probe(output);
    assertEquals(2000L, meta.durationMs());
    assertFalse(meta.hasAudio());
  }

  @Test
  @EnabledIfEnvironmentVariable(named = "VIDMIND_MEDIA_IT", matches = "1")
  void realFfmpegPreservesDeadlineAndReleasesProcessSlot() throws Exception {
    var runner = new MediaProcessRunner(1, 1, "");
    try (var budget = AgentExecutionBudget.open(400)) {
      assertThrows(
          AgentExecutionBudget.DeadlineExceededException.class,
          () ->
              runner.ffmpeg(
                  List.of(
                      "-v",
                      "error",
                      "-re",
                      "-f",
                      "lavfi",
                      "-i",
                      "color=c=black:s=160x90:r=10:d=6",
                      "-f",
                      "null",
                      "-"),
                  null,
                  Duration.ofSeconds(10)));
    }
    runner.ffmpeg(
        List.of(
            "-v",
            "error",
            "-f",
            "lavfi",
            "-i",
            "color=c=black:s=160x90:r=10:d=1",
            "-f",
            "null",
            "-"),
        null,
        Duration.ofSeconds(5));
  }

  @Test
  @EnabledIfEnvironmentVariable(named = "VIDMIND_IT_PORT", matches = "[0-9]+")
  void migrateModeBasedDataThenTestIdempotencyAndSteering() throws Exception {
    String url =
        "jdbc:mysql://127.0.0.1:"
            + System.getenv("VIDMIND_IT_PORT")
            + "/vidmind_ci?allowPublicKeyRetrieval=true&useSSL=false";
    var ds =
        new DriverManagerDataSource(
            url, "root", System.getenv().getOrDefault("VIDMIND_IT_PASSWORD", ""));
    var db = new JdbcTemplate(ds);
    assertEquals(
        0,
        db.queryForObject(
            "select count(*) from information_schema.tables where table_schema=database()",
            Integer.class),
        "requires an empty disposable vidmind_ci");
    var fly = Flyway.configure().dataSource(ds).load();
    Flyway.configure().dataSource(ds).target("9").load().migrate();
    db.update(
        "insert into agent_checkpoints(media_id,checkpoint_key,stage) values(1,'goal:old','FAILED'),(1,'media:context','CONTEXT_COMPLETED'),(2,'media:context:4267a4c5cc5aefb9','CONTEXT_COMPLETED'),(1,'media:stage','CONTEXT_COMPLETED')");
    db.update(
        "insert into failed_analysis_tasks(media_id,action,content_hash,user_goal,attempt_count,error_type) values(1,'START_ANALYSIS','old','obsolete',1,'old')");
    db.update(
        "INSERT INTO media_files(id,user_id,filename,status,file_path,ai_summary) VALUES(9,1,'keep.mp4','COMPLETED','fixture','old')");
    db.update(
        "INSERT INTO document_versions(media_id,goal_hash,schema_version,run_id,title,markdown) VALUES(9,'old','agent4',UUID(),'old','obsolete')");
    assertEquals(
        1, Flyway.configure().dataSource(ds).target("10").load().migrate().migrationsExecuted);
    assertEquals(0, db.queryForObject("SELECT count(*) FROM document_versions", Integer.class));
    assertEquals(
        1,
        db.queryForObject(
            "SELECT count(*) FROM media_files WHERE id=9 AND ai_summary IS NULL AND filename='keep.mp4'",
            Integer.class));
    db.update("DELETE FROM media_files WHERE id=9");
    assertEquals(
        "media:context:4267a4c5cc5aefb9",
        db.queryForObject("select checkpoint_key from agent_checkpoints", String.class));
    assertEquals(0, db.queryForObject("select count(*) from failed_analysis_tasks", Integer.class));

    db.update(
        "INSERT INTO media_files(id,user_id,filename,status,file_path) VALUES(7,1,'test.mp4','COMPLETED','fixture')");
    var saved = AgentNotebook.empty().observe("fixture", "", "", 0, 0);
    var history = new AgentCheckpointService(null, new ObjectMapper(), null, db);
    String insert =
        "insert into agent_history(media_id,session_id,step_no,tool,content) values(7,?,?,?,?)";
    db.update(insert, saved.session(), 1, "readEvidence", "E2 1000-2000ms ASR 证据");
    db.update(
        insert, java.util.UUID.randomUUID().toString(), 1, "readEvidence", "E4 0-1ms ASR 其他会话");
    db.update(insert, saved.session(), 2, "readEvidence", "E3 0-1000ms ASR 未提交");
    assertEquals(1, fly.migrate().migrationsExecuted);
    assertTrue(history.readStep(7L, saved.session(), 1).startsWith("E2 "));
    assertFalse(history.findSteps(7L, saved.session(), "未提交", 1).contains("readEvidence"));
    assertEquals("[]", history.findSteps(7L, saved.session(), "其他会话", saved.steps()));
    var recorder = spy(history);
    doNothing().when(recorder).saveNotebook(anyLong(), anyString(), any());
    var turn =
        new AgentSession.Turn(
            "课程",
            "补充",
            new AgentModel.Action(
                "readEvidence", new ObjectMapper().createObjectNode().put("id", "E1")));
    var fresh = AgentNotebook.empty().observe("简略视图", "", "", 0, 0);
    recorder.historyStep(7L, "课程", fresh, "readEvidence", "完整原文", turn);
    assertEquals("完整原文", recorder.readStep(7L, fresh.session(), 1));
    assertEquals(
        "E1",
        db.queryForObject(
            "SELECT JSON_UNQUOTE(JSON_EXTRACT(turn_message, '$.decision.arguments.id')) FROM agent_history WHERE media_id=7 AND session_id=? AND step_no=1",
            String.class,
            fresh.session()));
    db.update("delete from agent_history where media_id=7");
    var mq = mock(RocketMQTemplate.class);
    var runs = new AnalysisRuns(db, new ObjectMapper(), mq, "analysis");
    var msg = new AnalysisTaskMsg(7L, AnalysisTaskMsg.START_ANALYSIS, "hash", "中文摘要");
    var tx = new TransactionTemplate(new DataSourceTransactionManager(ds));
    assertThrows(
        IllegalStateException.class,
        () ->
            tx.executeWithoutResult(
                s ->
                    runs.create(
                        "test",
                        msg,
                        () -> {
                          throw new IllegalStateException("stage failed");
                        },
                        null)));
    assertFalse(runs.active("test"));
    tx.executeWithoutResult(s -> runs.create("test", msg, () -> {}, null));
    assertTrue(runs.active("test"));
    var ledger = new UploadLedger(db, null, null, null, null);
    String upload = java.util.UUID.randomUUID().toString();
    ledger.begin(upload, 1L, 2, "sample.mp4", 6000000L, "b".repeat(64));
    assertEquals("sample.mp4", ledger.metadata(upload).get("filename"));
    assertFalse(ledger.alreadyStored(upload, 0, "a".repeat(64)));
    assertTrue(ledger.parts(upload).isEmpty());
    ledger.markReady(upload, 0);
    assertTrue(ledger.alreadyStored(upload, 0, "a".repeat(64)));
    assertEquals("a".repeat(64), ledger.parts(upload).get(0));
    assertThrows(
        com.example.server.exception.BusinessException.class,
        () -> ledger.alreadyStored(upload, 0, "c".repeat(64)));
    var assets = new MediaCleanup(db, null, null, null);
    String hash = "e".repeat(64);
    tx.executeWithoutResult(
        ignore -> {
          assertEquals("source", assets.acquire(hash, "source"));
          assertEquals("source", assets.acquire(hash, "copy"));
          assertNull(assets.release(hash, "source"));
          assertEquals("source", assets.release(hash, "source"));
        });
    runs.remember(1L, "req", "test", msg.getRunId());
    assertEquals(msg.getRunId(), runs.receipt(1L, "req").runId());
    assertNull(runs.receipt(2L, "req"));
    assertThrows(
        org.springframework.dao.DuplicateKeyException.class,
        () -> runs.remember(1L, "req", "test", "duplicate"));
    doThrow(new IllegalStateException("ambiguous ack"))
        .doNothing()
        .when(mq)
        .convertAndSend(eq("analysis"), any(AnalysisTaskMsg.class));
    runs.dispatch(msg);
    db.update("UPDATE analysis_runs SET next_send=NOW(3)");
    runs.retry();
    verify(mq, times(2))
        .convertAndSend(
            eq("analysis"),
            org.mockito.ArgumentMatchers.<AnalysisTaskMsg>argThat(
                m -> msg.getRunId().equals(m.getRunId()) && "中文摘要".equals(m.getUserGoal())));
    assertEquals(1, runs.begin("test", msg.getRunId()));
    runs.bind(msg.getRunId(), 1);
    try {
      AnalysisRuns.guard();
      var traceStore =
          new AgentTelemetry(
              mock(
                  org.springframework.data.redis.core.StringRedisTemplate.class,
                  RETURNS_DEEP_STUBS),
              new ObjectMapper().findAndRegisterModules());
      var trace = traceStore.start(7L, "goal");
      traceStore.phase("识别中");
      traceStore.progress(trace, "asrTotal", 120);
      traceStore.progress(trace, "asrDone", 12);
      traceStore.progress(trace, "ocrTotal", 300);
      traceStore.progress(trace, "ocrDone", 7);
      traceStore.progress(trace, "ocrRetries", 1);
      var progress = traceStore.mediaProgress(7L, "goal", msg.getRunId());
      assertEquals("识别中", progress.phase());
      assertEquals(12L, progress.counts().get("asrDone"));
      assertEquals(300L, progress.counts().get("ocrTotal"));
      assertEquals(1L, progress.counts().get("ocrRetries"));
      assertNull(traceStore.mediaProgress(7L, "goal", "previous"));
      traceStore.clear();
      assertFalse(runs.steer("test", "missing", "其他任务"));
      assertTrue(runs.steer("test", msg.getRunId(), "保留结尾"));
      AnalysisRuns.expectSteering(AnalysisRuns.steering());
      assertTrue(runs.steer("test", msg.getRunId(), "加一题"));
      assertThrows(
          AnalysisRuns.DirectionChanged.class,
          () -> tx.executeWithoutResult(ignore -> AnalysisRuns.seal()));
      assertEquals("保留结尾\n加一题", AnalysisRuns.steering());
      AnalysisRuns.expectSteering(AnalysisRuns.steering());
      tx.executeWithoutResult(ignore -> AnalysisRuns.seal());
      assertFalse(runs.steer("test", msg.getRunId(), "迟到的补充"));
      var store =
          new AgentCheckpointService(
              mock(
                  org.springframework.data.redis.core.StringRedisTemplate.class,
                  RETURNS_DEEP_STUBS),
              new ObjectMapper(),
              mock(com.example.server.repository.AgentCheckpointRepository.class),
              db);
      var draft =
          new com.example.server.dto.AgentState(
              "goal",
              null,
              new com.example.server.dto.AnalysisResult(
                  "历史测试", List.of(), List.of(), List.of(), List.of(), "测试正文"),
              "",
              1);
      tx.executeWithoutResult(
          done -> {
            store.saveResult(7L, draft);
            store.saveResult(7L, draft);
          });
      assertEquals(
          draft.result().toMarkdown(),
          db.queryForObject("select ai_summary from media_files where id=7", String.class));
      var versions = store.versions(7L, "goal");
      assertEquals(1, versions.size());
      assertTrue(store.document(7L, versions.getFirst().id()).contains("测试正文"));
      assertThrows(
          java.util.NoSuchElementException.class,
          () -> store.document(8L, versions.getFirst().id()));

      assertEquals(2, runs.begin("test", msg.getRunId()));
      assertThrows(IllegalStateException.class, AnalysisRuns::guard);
      runs.finish(msg.getRunId());
      assertTrue(runs.active("test"));
    } finally {
      AnalysisRuns.clearClaim();
    }
    runs.finish(msg.getRunId());
    String old = msg.getRunId();
    runs.create("test", msg, () -> {}, null);
    assertEquals(0, runs.begin("test", old));
    runs.finish(old);
    assertTrue(runs.active("test"));
    assertTrue(runs.expiredUnclaimed().isEmpty());
    db.update("UPDATE analysis_runs SET message=JSON_SET(message,'$.deadlineEpochMs',1)");
    var expired = runs.expiredUnclaimed().getFirst();
    assertEquals(msg.getRunId(), expired.getRunId());
    runs.dispatch(expired);
    verifyNoMoreInteractions(mq);
    var mapper = mock(com.example.server.mapper.FailedAnalysisTaskMapper.class);
    var failures = new FailedAnalysisTaskService(mapper, runs, null);
    var fault = new IllegalStateException("failure");
    doThrow(fault)
        .doReturn(1)
        .when(mapper)
        .insert(any(com.example.server.entity.FailedAnalysisTask.class));
    assertThrows(
        IllegalStateException.class,
        () ->
            tx.executeWithoutResult(
                s -> failures.recordAndFinish(expired, 0, fault, true, () -> {})));
    assertTrue(runs.active("test"));
    assertEquals(1, runs.begin("test", msg.getRunId()));
    assertFalse(
        failures.recordAndFinish(expired, 0, fault, true, () -> fail("claimed while expiring")));
    tx.executeWithoutResult(
        s -> assertTrue(failures.recordAndFinish(msg, 1, fault, false, () -> {})));
    assertFalse(runs.active("test"));
    assertFalse(failures.recordAndFinish(msg, 1, fault, false, () -> fail("duplicate")));
    assertEquals(0, fly.migrate().migrationsExecuted);
    db.queryForList("select content_hash from media_files");
    assertThrows(
        org.springframework.dao.DataAccessException.class,
        () -> db.queryForList("select mode from failed_analysis_tasks"));
  }

  @Test
  @EnabledIfEnvironmentVariable(named = "VIDMIND_REDIS_IT_PORT", matches = "[0-9]+")
  void atomicTokenBucketsNeverChargeTheOtherBucketOnRejection() {
    var factory =
        new org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory(
            "127.0.0.1", Integer.parseInt(System.getenv("VIDMIND_REDIS_IT_PORT")));
    factory.afterPropertiesSet();
    try {
      var redis = new org.springframework.data.redis.core.StringRedisTemplate(factory);
      var prefix = "test:{" + java.util.UUID.randomUUID() + "}:";
      var keys = List.of(prefix + "user", prefix + "global");
      assertTrue(TokenBuckets.take(redis, keys, "1", "2"));
      assertFalse(TokenBuckets.take(redis, keys, "1", "2"));
      assertTrue(TokenBuckets.take(redis, List.of(prefix + "other", prefix + "global"), "1", "2"));
      assertFalse(TokenBuckets.take(redis, List.of(prefix + "third", prefix + "global"), "1", "2"));
      assertFalse(Boolean.TRUE.equals(redis.hasKey(prefix + "third")));
    } finally {
      factory.destroy();
    }
  }
}
