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

  @Value("${analysis.total-timeout-ms:14400000}")
  private long totalTimeoutMs = 14400000;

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

  @Value("${analysis.queue-timeout-ms:7200000}")
  private long queueTimeoutMs = 7200000;

  @Transactional
  public void create(String key, AnalysisTaskMsg msg, Runnable stage, Long replayId) {
    if (db.queryForList(
            "SELECT id FROM media_files WHERE id=? FOR SHARE", Long.class, msg.getMediaId())
        .isEmpty()) throw new IllegalArgumentException("媒体已删除");
    msg.setTraceparent(com.example.server.config.TraceScope.current());
    msg.setDeadlineEpochMs(System.currentTimeMillis() + queueTimeoutMs);
    msg.setRunId(java.util.UUID.randomUUID().toString());
    try {
      db.update(
          "INSERT INTO analysis_runs(task_key,run_id,media_id,message,steering,next_send) VALUES(?,?,?,?,'',NOW(3)+INTERVAL 30 SECOND)",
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

  private static final long LEASE_RENEW_INTERVAL_NANOS =
      java.util.concurrent.TimeUnit.SECONDS.toNanos(60);

  @Transactional
  public int begin(String key, String id) {
    if (db.update(
            "UPDATE analysis_runs SET attempts=attempts+1,next_send=NOW(3)+INTERVAL 15 MINUTE WHERE task_key=? AND run_id=?",
            key,
            id)
        == 0) return 0;
    return db.queryForObject(
        "SELECT attempts FROM analysis_runs WHERE run_id=?", Integer.class, id);
  }

  // The incremented attempt is a fencing token. Hold the run row only during short commits.
  private static final class Claim {
    private final String run;
    private final int attempt;
    private final JdbcTemplate db;
    private String expected;
    private long lastRenewedNanos;

    private Claim(String run, int attempt, JdbcTemplate db) {
      this.run = run;
      this.attempt = attempt;
      this.db = db;
      this.lastRenewedNanos = System.nanoTime();
    }
  }

  private static final ThreadLocal<Claim> CURRENT = new ThreadLocal<>();

  public long deadline(String id) {
    db.update(
        "update analysis_runs set execution_deadline=coalesce(execution_deadline,?) where run_id=?",
        System.currentTimeMillis() + totalTimeoutMs,
        id);
    return db.queryForObject(
        "select execution_deadline from analysis_runs where run_id=?", Long.class, id);
  }

  boolean control(String key, String run, String action) {
    return db.update(
            "update analysis_runs set control=? where task_key=? and run_id=? and sealed=false and control='RUN'",
            action,
            key,
            run)
        == 1;
  }

  public static final class Stop extends RuntimeException {
    public final boolean cancel;

    Stop(boolean cancel) {
      super(cancel ? "任务已取消" : "已暂停，保留当前进度");
      this.cancel = cancel;
    }
  }

  public static void checkControl() {
    Claim c = CURRENT.get();
    if (c == null) return;
    String state =
        c.db.queryForObject(
            "select control from analysis_runs where run_id=? and attempts=?",
            String.class,
            c.run,
            c.attempt);
    if (!"RUN".equals(state)) throw new Stop("CANCEL".equals(state));
  }

  public void bind(String id, int attempt) {
    CURRENT.set(new Claim(id, attempt, db));
  }

  public static void clearClaim() {
    CURRENT.remove();
  }

  public static String claimedRun() {
    var claim = CURRENT.get();
    return claim == null ? null : claim.run;
  }

  public static void renewCurrent() {
    renewCurrent(false);
  }

  static void renewCurrent(boolean force) {
    var claim = CURRENT.get();
    if (claim == null) return;
    long now = System.nanoTime();
    if (!force && now - claim.lastRenewedNanos < LEASE_RENEW_INTERVAL_NANOS) return;
    try {
      claim.db.update(
          "UPDATE analysis_runs SET next_send=NOW(3)+INTERVAL 15 MINUTE WHERE run_id=? AND attempts=?",
          claim.run,
          claim.attempt);
      claim.lastRenewedNanos = now;
    } catch (RuntimeException e) {
      LoggerFactory.getLogger(AnalysisRuns.class)
          .warn("analysis_run_lease_renew_failed run={}", claim.run, e);
    }
  }

  public static void guard() {
    var claim = CURRENT.get();
    if (claim != null
        && claim
            .db
            .queryForList(
                "select 1 from analysis_runs where run_id=? and attempts=? for update",
                Integer.class,
                claim.run,
                claim.attempt)
            .isEmpty()) throw new IllegalStateException("任务已结束或由新执行者接管");
  }

  String currentRun(String task) {
    return db.query(
        "select run_id from analysis_runs where task_key=? and sealed=false",
        rs -> {
          return rs.next() ? rs.getString(1) : null;
        },
        task);
  }

  boolean steer(String task, String run, String note) {
    return db.update(
            "update analysis_runs set steering=concat_ws(char(10),nullif(steering,''),?) where task_key=? and run_id=? and sealed=false and control='RUN' and char_length(steering)+char_length(?)<=16000",
            note,
            task,
            run,
            note)
        == 1;
  }

  public static String steering() {
    checkControl();
    return pendingDirections();
  }

  static String pendingDirections() {
    Claim c = CURRENT.get();
    if (c == null) return "";
    return c.db.query(
        "select steering from analysis_runs where run_id=? and attempts=?",
        rs -> {
          if (!rs.next()) throw new IllegalStateException("任务已被接管");
          return rs.getString(1);
        },
        c.run,
        c.attempt);
  }

  static void expectSteering(String value) {
    Claim c = CURRENT.get();
    if (c != null) c.expected = value;
  }

  static final class DirectionChanged extends RuntimeException {}

  // Same row lock and transaction as the document commit.
  static void seal() {
    Claim c = CURRENT.get();
    if (c == null || c.expected == null) return;
    checkControl();
    if (!c.expected.equals(steering())) throw new DirectionChanged();
    c.db.update(
        "update analysis_runs set sealed=true where run_id=? and attempts=?", c.run, c.attempt);
  }

  public void finish(String id) {
    var claim = CURRENT.get();
    if (claim != null) {
      db.update("delete from analysis_runs where run_id=? and attempts=?", id, claim.attempt);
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
            "SELECT run_id,attempts,CAST(message AS CHAR CHARACTER SET utf8mb4) AS payload FROM analysis_runs WHERE next_send <= NOW(3) ORDER BY next_send LIMIT 10")) {
      String id = row.get("run_id").toString();
      Object rawAttempts = row.get("attempts");
      int attempts = rawAttempts instanceof Number n ? n.intValue() : 0;
      String delay = attempts > 0 ? "INTERVAL 5 MINUTE" : "INTERVAL 1 MINUTE";
      if (db.update(
              "UPDATE analysis_runs SET next_send=NOW(3)+"
                  + delay
                  + " WHERE run_id=? AND next_send<=NOW(3)",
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
      return db.update("delete from analysis_runs where run_id=? and attempts=?", id, claim.attempt)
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
