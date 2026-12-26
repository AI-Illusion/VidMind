package com.example.server.service;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.example.server.config.LegacySchemaPreflight;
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
  void freshMigrationsThenIdempotentDeliveryAndLegacyColumns() throws Exception {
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
    var fly = Flyway.configure().dataSource(ds).callbacks(new LegacySchemaPreflight()).load();
    assertTrue(fly.migrate().migrationsExecuted >= 8);
    assertEquals(0, fly.migrate().migrationsExecuted);
    db.update(
        "INSERT INTO media_files(id,user_id,filename,status,file_path) VALUES(7,1,'test.mp4','COMPLETED','fixture')");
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
      var mode = com.example.server.dto.AnalysisMode.LEARNING;
      tx.executeWithoutResult(
          done -> {
            store.saveResult(7L, draft, mode);
            store.saveResult(7L, draft, mode);
          });
      assertEquals(
          draft.result().toMarkdown(),
          db.queryForObject("select ai_summary from media_files where id=7", String.class));
      var versions = store.versions(7L, "goal", mode);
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
    db.execute(
        "ALTER TABLE media_files DROP INDEX idx_media_content_hash,DROP COLUMN content_hash");
    db.execute("ALTER TABLE failed_analysis_tasks DROP COLUMN mode");
    assertEquals(0, fly.migrate().migrationsExecuted);
    db.queryForList("select content_hash from media_files");
    db.queryForList("select mode from failed_analysis_tasks");
    db.execute(
        "ALTER TABLE failed_analysis_tasks MODIFY mode VARCHAR(32) NOT NULL DEFAULT 'OTHER'");
    try (var connection = ds.getConnection()) {
      assertThrows(IllegalStateException.class, () -> LegacySchemaPreflight.prepare(connection));
    }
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
