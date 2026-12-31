package com.example.server.service;

import com.example.server.dto.ActiveTaskView;
import com.example.server.dto.MediaSummary;
import com.example.server.entity.MediaFile;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.sql.Timestamp;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

/** Aggregates live background tasks and per-video analysis states from durable storage. */
@Service
public class MediaTaskOverviewService {

  private static final Logger log = LoggerFactory.getLogger(MediaTaskOverviewService.class);
  private static final Set<String> PAUSED_STAGES = Set.of("PAUSED", "PARTIAL", "BUDGET_EXHAUSTED");
  private static final Set<String> FAILED_STAGES =
      Set.of(
          "FAILED",
          "DEAD_LETTERED",
          "DISPATCH_FAILED",
          "MODEL_GPU",
          "MODEL_MEMORY",
          "MODEL_AUTH",
          "MODEL_QUOTA",
          "MODEL_UNAVAILABLE");

  private final JdbcTemplate db;
  private final ObjectMapper objectMapper;
  private final AgentTelemetry telemetry;

  public MediaTaskOverviewService(
      JdbcTemplate db, ObjectMapper objectMapper, AgentTelemetry telemetry) {
    this.db = db;
    this.objectMapper = objectMapper;
    this.telemetry = telemetry;
  }

  public List<ActiveTaskView> listActiveTasks(Long userId) {
    if (userId == null) return List.of();
    List<ActiveTaskView> tasks = new ArrayList<>();
    tasks.addAll(loadActiveAnalysisRuns(userId, null));
    tasks.addAll(loadActiveTranscriptions(userId, null));
    tasks.addAll(loadActiveLinkImports(userId));
    tasks.sort(
        Comparator.comparing(
            ActiveTaskView::startedAt, Comparator.nullsLast(Comparator.reverseOrder())));
    return tasks;
  }

  public List<MediaSummary> enrichSummaries(Long userId, List<MediaFile> files) {
    if (files == null || files.isEmpty()) return List.of();
    List<Long> mediaIds = files.stream().map(MediaFile::getId).filter(id -> id != null).toList();
    if (mediaIds.isEmpty()) {
      return files.stream().map(MediaSummary::from).toList();
    }

    Map<Long, ActiveTaskView> activeAiByMedia = new HashMap<>();
    for (ActiveTaskView task : loadActiveAnalysisRuns(userId, mediaIds)) {
      if (task.mediaId() != null) activeAiByMedia.putIfAbsent(task.mediaId(), task);
    }
    Map<Long, ActiveTaskView> activeTxByMedia = new HashMap<>();
    for (ActiveTaskView task : loadActiveTranscriptions(userId, mediaIds)) {
      if (task.mediaId() != null) activeTxByMedia.putIfAbsent(task.mediaId(), task);
    }

    Map<Long, DocStats> docsByMedia = loadDocumentStats(mediaIds);
    Map<Long, CheckpointSummary> checkpointsByMedia = loadGoalStageSummaries(mediaIds);
    Map<Long, LocalDateTime> failedTasksByMedia = loadFailedTasks(mediaIds);

    List<MediaSummary> summaries = new ArrayList<>(files.size());
    for (MediaFile file : files) {
      Long mediaId = file.getId();
      DocStats doc = docsByMedia.getOrDefault(mediaId, DocStats.EMPTY);
      ActiveTaskView aiTask = activeAiByMedia.get(mediaId);
      ActiveTaskView txTask = activeTxByMedia.get(mediaId);
      CheckpointSummary cp = checkpointsByMedia.get(mediaId);
      LocalDateTime failedTaskAt = failedTasksByMedia.get(mediaId);

      ActiveTaskView active = aiTask != null ? aiTask : txTask;
      String analysisState = resolveAnalysisState(aiTask, txTask, doc, cp, failedTaskAt);
      summaries.add(
          new MediaSummary(
              file.getId(),
              file.getFilename(),
              file.getStatus(),
              file.getCoverUrl(),
              file.getUploadTime(),
              analysisState,
              doc.count(),
              active));
    }
    return summaries;
  }

  static String resolveAnalysisState(
      ActiveTaskView aiTask,
      ActiveTaskView txTask,
      DocStats doc,
      CheckpointSummary cp,
      LocalDateTime failedTaskAt) {
    if (aiTask != null) {
      return "QUEUED".equals(aiTask.state()) ? "QUEUED" : "ANALYZING";
    }
    if (txTask != null) {
      return "TRANSCRIBING";
    }
    LocalDateTime latestDoc = doc == null ? null : doc.latestAt();
    LocalDateTime pausedAt = cp == null ? null : cp.pausedAt();
    if (pausedAt != null && (latestDoc == null || pausedAt.isAfter(latestDoc))) {
      return "PAUSED";
    }
    LocalDateTime latestFail = maxTime(cp == null ? null : cp.failedAt(), failedTaskAt);
    if (latestFail != null && (latestDoc == null || latestFail.isAfter(latestDoc))) {
      return "FAILED";
    }
    if (doc != null && doc.count() > 0) {
      return "DONE";
    }
    return "IDLE";
  }

  private List<ActiveTaskView> loadActiveAnalysisRuns(Long userId, List<Long> mediaIds) {
    StringBuilder sql =
        new StringBuilder(
            """
            SELECT r.run_id, r.media_id, m.filename, r.attempts, r.control, r.created_at,
                   CAST(r.message AS CHAR CHARACTER SET utf8mb4) AS payload
            FROM analysis_runs r
            JOIN media_files m ON m.id = r.media_id
            WHERE m.user_id = ?
            """);
    List<Object> params = new ArrayList<>();
    params.add(userId);
    if (mediaIds != null && !mediaIds.isEmpty()) {
      sql.append(" AND r.media_id IN (").append(placeholders(mediaIds.size())).append(')');
      params.addAll(mediaIds);
    }
    sql.append(" ORDER BY r.created_at DESC");

    List<ActiveTaskView> rows = new ArrayList<>();
    try {
      db.query(
          sql.toString(),
          rs -> {
            String runId = rs.getString("run_id");
            long mediaId = rs.getLong("media_id");
            String filename = rs.getString("filename");
            int attempts = rs.getInt("attempts");
            String control = rs.getString("control");
            LocalDateTime startedAt = toLocalDateTime(rs.getTimestamp("created_at"));
            String goal = extractGoal(rs.getString("payload"));

            String state;
            String phase;
            Integer percent = null;
            if ("CANCEL".equalsIgnoreCase(control)) {
              state = "PAUSING";
              phase = "正在取消任务";
            } else if ("PAUSE".equalsIgnoreCase(control)) {
              state = "PAUSING";
              phase = "正在暂停并保存进度";
            } else if (attempts <= 0) {
              state = "QUEUED";
              phase = "排队等待执行";
            } else {
              state = "RUNNING";
              AgentTelemetry.MediaProgress progress =
                  telemetry == null ? null : telemetry.mediaProgress(mediaId, goal, runId);
              phase =
                  progress != null && progress.phase() != null && !progress.phase().isBlank()
                      ? progress.phase()
                      : "正在分析视频";
              phase += activity(progress);
            }
            rows.add(
                new ActiveTaskView(
                    runId, mediaId, filename, "ai", state, goal, phase, percent, null, startedAt));
          },
          params.toArray());
    } catch (RuntimeException e) {
      log.warn("active_analysis_runs_query_failed userId={}", userId, e);
    }
    return rows;
  }

  private List<ActiveTaskView> loadActiveTranscriptions(Long userId, List<Long> mediaIds) {
    StringBuilder sql =
        new StringBuilder(
            """
            SELECT t.media_id, m.filename, t.created_at
            FROM transcription_jobs t
            JOIN media_files m ON m.id = t.media_id
            WHERE m.user_id = ?
            """);
    List<Object> params = new ArrayList<>();
    params.add(userId);
    if (mediaIds != null && !mediaIds.isEmpty()) {
      sql.append(" AND t.media_id IN (").append(placeholders(mediaIds.size())).append(')');
      params.addAll(mediaIds);
    }
    sql.append(" ORDER BY t.created_at DESC");

    List<ActiveTaskView> rows = new ArrayList<>();
    try {
      db.query(
          sql.toString(),
          rs -> {
            long mediaId = rs.getLong("media_id");
            rows.add(
                new ActiveTaskView(
                    "tx-" + mediaId,
                    mediaId,
                    rs.getString("filename"),
                    "transcription",
                    "RUNNING",
                    "",
                    "正在提取语音文字",
                    null,
                    null,
                    toLocalDateTime(rs.getTimestamp("created_at"))));
          },
          params.toArray());
    } catch (RuntimeException e) {
      log.warn("active_transcriptions_query_failed userId={}", userId, e);
    }
    return rows;
  }

  private List<ActiveTaskView> loadActiveLinkImports(Long userId) {
    List<ActiveTaskView> rows = new ArrayList<>();
    try {
      db.query(
          """
          SELECT id, media_id, source_url, state, due
          FROM link_imports
          WHERE user_id = ? AND state IN ('QUEUED', 'RUNNING')
          ORDER BY due DESC
          """,
          rs -> {
            String state = rs.getString("state");
            String sourceUrl = rs.getString("source_url");
            long rawMediaId = rs.getLong("media_id");
            Long mediaId = rs.wasNull() ? null : rawMediaId;
            rows.add(
                new ActiveTaskView(
                    "import-" + rs.getString("id"),
                    mediaId,
                    compactUrlLabel(sourceUrl),
                    "import",
                    "QUEUED".equalsIgnoreCase(state) ? "QUEUED" : "RUNNING",
                    "",
                    "QUEUED".equalsIgnoreCase(state) ? "排队等待导入链接" : "正在下载在线视频",
                    null,
                    null,
                    toLocalDateTime(rs.getTimestamp("due"))));
          },
          userId);
    } catch (RuntimeException e) {
      log.warn("active_link_imports_query_failed userId={}", userId, e);
    }
    return rows;
  }

  private Map<Long, DocStats> loadDocumentStats(List<Long> mediaIds) {
    Map<Long, DocStats> out = new LinkedHashMap<>();
    String sql =
        "SELECT media_id, COUNT(*) AS cnt, MAX(created_at) AS latest_at "
            + "FROM document_versions WHERE media_id IN ("
            + placeholders(mediaIds.size())
            + ") GROUP BY media_id";
    try {
      db.query(
          sql,
          rs -> {
            out.put(
                rs.getLong("media_id"),
                new DocStats(rs.getInt("cnt"), toLocalDateTime(rs.getTimestamp("latest_at"))));
          },
          mediaIds.toArray());
    } catch (RuntimeException e) {
      log.warn("document_stats_query_failed", e);
    }
    return out;
  }

  private Map<Long, CheckpointSummary> loadGoalStageSummaries(List<Long> mediaIds) {
    Map<Long, LocalDateTime> pausedMap = new HashMap<>();
    Map<Long, LocalDateTime> failedMap = new HashMap<>();
    String sql =
        "SELECT media_id, stage, updated_at FROM agent_checkpoints WHERE media_id IN ("
            + placeholders(mediaIds.size())
            + ") AND checkpoint_key LIKE 'goal:%:stage'";
    try {
      db.query(
          sql,
          rs -> {
            long mediaId = rs.getLong("media_id");
            String stage = rs.getString("stage");
            LocalDateTime updatedAt = toLocalDateTime(rs.getTimestamp("updated_at"));
            if (stage == null) return;
            if (PAUSED_STAGES.contains(stage)) {
              pausedMap.merge(mediaId, updatedAt, MediaTaskOverviewService::maxTime);
            } else if (FAILED_STAGES.contains(stage)) {
              failedMap.merge(mediaId, updatedAt, MediaTaskOverviewService::maxTime);
            }
          },
          mediaIds.toArray());
    } catch (RuntimeException e) {
      log.warn("goal_stage_summary_query_failed", e);
    }
    Map<Long, CheckpointSummary> out = new HashMap<>();
    for (Long id : mediaIds) {
      LocalDateTime paused = pausedMap.get(id);
      LocalDateTime failed = failedMap.get(id);
      if (paused != null || failed != null) {
        out.put(id, new CheckpointSummary(paused, failed));
      }
    }
    return out;
  }

  private Map<Long, LocalDateTime> loadFailedTasks(List<Long> mediaIds) {
    Map<Long, LocalDateTime> out = new HashMap<>();
    String sql =
        "SELECT media_id, MAX(updated_at) AS latest_fail FROM failed_analysis_tasks "
            + "WHERE media_id IN ("
            + placeholders(mediaIds.size())
            + ") AND status = 'FAILED' GROUP BY media_id";
    try {
      db.query(
          sql,
          rs -> {
            out.put(rs.getLong("media_id"), toLocalDateTime(rs.getTimestamp("latest_fail")));
          },
          mediaIds.toArray());
    } catch (RuntimeException e) {
      log.warn("failed_tasks_summary_query_failed", e);
    }
    return out;
  }

  private String extractGoal(String payload) {
    if (payload == null || payload.isBlank()) return "";
    try {
      JsonNode node = objectMapper.readTree(payload);
      return node.path("userGoal").asText("");
    } catch (Exception e) {
      return "";
    }
  }

  static String activity(AgentTelemetry.MediaProgress progress) {
    if (progress == null || progress.counts() == null) return "";
    var counts = progress.counts();
    if (counts.containsKey("chapters"))
      return " · 已写 " + counts.get("chapters") + " 章 · 第 " + counts.get("agentSteps") + " 步";
    if (progress.phase() == null || progress.phase().contains("概览")) return "";
    StringBuilder details = new StringBuilder();
    for (String key : counts.containsKey("chunkTotal") ? List.of("chunk") : List.of("asr", "ocr")) {
      long total = counts.getOrDefault(key + "Total", 0L);
      if (total > 0)
        details
            .append(" · ")
            .append(
                switch (key) {
                  case "asr" -> "语音 ";
                  case "ocr" -> "画面 ";
                  default -> "分块 ";
                })
            .append(counts.getOrDefault(key + "Done", 0L))
            .append("/")
            .append(total);
    }
    return details.toString();
  }

  private static String compactUrlLabel(String url) {
    if (url == null || url.isBlank()) return "在线视频导入";
    String trimmed = url.trim();
    return trimmed.length() > 64 ? trimmed.substring(0, 64) + "…" : trimmed;
  }

  private static String placeholders(int count) {
    return String.join(",", Collections.nCopies(count, "?"));
  }

  private static LocalDateTime toLocalDateTime(Timestamp ts) {
    return ts == null ? null : ts.toLocalDateTime();
  }

  private static LocalDateTime maxTime(LocalDateTime a, LocalDateTime b) {
    if (a == null) return b;
    if (b == null) return a;
    return a.isAfter(b) ? a : b;
  }

  record DocStats(int count, LocalDateTime latestAt) {
    static final DocStats EMPTY = new DocStats(0, null);
  }

  record CheckpointSummary(LocalDateTime pausedAt, LocalDateTime failedAt) {}
}
