package com.example.server.service;

import com.example.server.dto.AnalysisTaskMsg;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.apache.rocketmq.spring.core.RocketMQTemplate;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** One outstanding run per media and goal. Rows survive an ambiguous broker acknowledgement. */
@Service
public class AnalysisRuns {
  private final JdbcTemplate db;
  private final ObjectMapper json;
  private final RocketMQTemplate mq;
  private final String topic;

  @Value("${analysis.total-timeout-ms:4500000}")
  private long totalTimeoutMs = 4500000;

  public AnalysisRuns(
      JdbcTemplate db,
      ObjectMapper json,
      RocketMQTemplate mq,
      @Value("${rocketmq.topic.video-analysis:video-analysis-topic}") String topic) {
    this.db = db;
    this.json = json;
    this.mq = mq;
    this.topic = topic;
  }

  @Transactional
  public void create(String key, AnalysisTaskMsg msg, Runnable stage, Long replayId) {
    if (db.queryForList(
            "SELECT id FROM media_files WHERE id=? FOR SHARE", Long.class, msg.getMediaId())
        .isEmpty()) throw new IllegalArgumentException("媒体已删除");
    msg.setTraceparent(com.example.server.config.TraceScope.current());
    msg.setDeadlineEpochMs(System.currentTimeMillis() + totalTimeoutMs);
    msg.setRunId(java.util.UUID.randomUUID().toString());
    try {
      db.update(
          "INSERT INTO analysis_runs(task_key,run_id,media_id,message,next_send) VALUES(?,?,?,?,NOW(3)+INTERVAL 30 SECOND)",
          key,
          msg.getRunId(),
          msg.getMediaId(),
          json.writeValueAsString(msg));
    } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
      throw new IllegalArgumentException("无法序列化任务", e);
    }
    if (replayId != null
        && db.update(
                "UPDATE failed_analysis_tasks SET status='REQUEUED' WHERE id=? AND status='FAILED'",
                replayId)
            != 1) throw new IllegalArgumentException("该任务已重放");
    stage.run();
  }

  public record Receipt(String taskKey, String runId) {}

  public Receipt receipt(Long user, String request) {
    return db.query(
        "select task_key,run_id from analysis_requests where user_id=? and request_id=?",
        rs -> rs.next() ? new Receipt(rs.getString(1), rs.getString(2)) : null,
        user,
        request);
  }

  void remember(Long user, String request, String key, String run) {
    db.update(
        "insert into analysis_requests(user_id,request_id,task_key,run_id) values(?,?,?,?)",
        user,
        request,
        key,
        run);
  }

  @Scheduled(fixedDelay = 3600000)
  public void pruneReceipts() {
    db.update("delete from analysis_requests where created_at<now()-interval 7 day limit 10000");
  }

  public boolean active(String key) {
    return !db.queryForList("SELECT 1 FROM analysis_runs WHERE task_key=?", Integer.class, key)
        .isEmpty();
  }

  @Transactional
  public int begin(String key, String id) {
    if (db.update(
            "UPDATE analysis_runs SET attempts=attempts+1,next_send=NOW(3)+INTERVAL 5 MINUTE WHERE task_key=? AND run_id=?",
            key,
            id)
        == 0) return 0;
    return db.queryForObject(
        "SELECT attempts FROM analysis_runs WHERE run_id=?", Integer.class, id);
  }

  // The incremented attempt is a fencing token. Hold the run row only during short commits.
  private record Claim(String run, int attempt, JdbcTemplate db) {}

  private static final ThreadLocal<Claim> CURRENT = new ThreadLocal<>();

  public void bind(String id, int attempt) {
    CURRENT.set(new Claim(id, attempt, db));
  }

  public static void clearClaim() {
    CURRENT.remove();
  }

  public static String claimedRun() {
    var claim = CURRENT.get();
    return claim == null ? null : claim.run();
  }

  public static void guard() {
    var claim = CURRENT.get();
    if (claim != null
        && claim
            .db()
            .queryForList(
                "select 1 from analysis_runs where run_id=? and attempts=? for update",
                Integer.class,
                claim.run(),
                claim.attempt())
            .isEmpty()) throw new IllegalStateException("任务已结束或由新执行者接管");
  }

  public void finish(String id) {
    var claim = CURRENT.get();
    if (claim != null) {
      db.update("delete from analysis_runs where run_id=? and attempts=?", id, claim.attempt());
      return;
    }
    db.update("DELETE FROM analysis_runs WHERE run_id=?", id);
  }

  public void dispatch(AnalysisTaskMsg msg) {
    if (msg.getDeadlineEpochMs() > 0
        && msg.getDeadlineEpochMs() <= System.currentTimeMillis()
        && !db.queryForList(
                "SELECT 1 FROM analysis_runs WHERE run_id=? AND attempts=0",
                Integer.class,
                msg.getRunId())
            .isEmpty()) return;
    try {
      mq.convertAndSend(topic, msg);
      db.update(
          "UPDATE analysis_runs SET next_send=NOW(3)+INTERVAL 5 MINUTE WHERE run_id=? AND attempts=0",
          msg.getRunId());
    } catch (RuntimeException e) {
      OperationCounter.DISPATCH_ERRORS.increment();
      LoggerFactory.getLogger(getClass())
          .warn("analysis_delivery_pending run={}", msg.getRunId(), e);
    }
  }

  @Scheduled(fixedDelay = 15000)
  public void retry() {
    for (var row :
        db.queryForList(
            "SELECT run_id,CAST(message AS CHAR CHARACTER SET utf8mb4) AS payload FROM analysis_runs WHERE next_send <= NOW(3) ORDER BY next_send LIMIT 10")) {
      String id = row.get("run_id").toString();
      if (db.update(
              "UPDATE analysis_runs SET next_send=NOW(3)+INTERVAL 1 MINUTE WHERE run_id=? AND next_send<=NOW(3)",
              id)
          != 1) continue;
      try {
        dispatch(json.readValue(row.get("payload").toString(), AnalysisTaskMsg.class));
      } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
        LoggerFactory.getLogger(getClass()).error("analysis_message_invalid run={}", id, e);
      }
    }
  }

  public String currentId(String key) {
    return db.query(
        "SELECT run_id FROM analysis_runs WHERE task_key=?",
        rs -> rs.next() ? rs.getString(1) : null,
        key);
  }

  boolean removeFailed(String id, boolean onlyUnclaimed) {
    var claim = CURRENT.get();
    if (claim != null && !onlyUnclaimed)
      return db.update(
              "delete from analysis_runs where run_id=? and attempts=?", id, claim.attempt())
          == 1;
    String gate = onlyUnclaimed ? " AND attempts=0" : "";
    return db.update("DELETE FROM analysis_runs WHERE run_id=?" + gate, id) == 1;
  }

  public java.util.List<AnalysisTaskMsg> expiredUnclaimed() {
    return db.query(
        """
        SELECT CAST(message AS CHAR CHARACTER SET utf8mb4) FROM analysis_runs
        WHERE attempts=0 AND next_send<=NOW(3)+INTERVAL 5 MINUTE
          AND CAST(message->>'$.deadlineEpochMs' AS UNSIGNED) BETWEEN 1 AND ?
        ORDER BY next_send LIMIT 20
        """,
        (rs, i) -> {
          try {
            return json.readValue(rs.getString(1), AnalysisTaskMsg.class);
          } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
            throw new java.sql.SQLException("Malformed queued run", e);
          }
        },
        System.currentTimeMillis());
  }
}
