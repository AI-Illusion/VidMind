package com.example.server.service;

import com.example.server.dto.AgentFeedback;
import com.example.server.dto.AgentState;
import com.example.server.dto.AnalysisMode;
import com.example.server.dto.TaskStage;
import com.example.server.dto.TaskStatus;
import com.example.server.dto.VideoChunk;
import com.example.server.dto.VideoContext;
import com.example.server.repository.AgentCheckpointRepository;
import com.example.server.utils.AnalysisTaskKeys;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** 按媒体、目标、模式和 Agent 版本隔离文稿及调查进度，预处理结果独立复用。 */
@Service
public class AgentCheckpointService {

  private static final Logger log = LoggerFactory.getLogger(AgentCheckpointService.class);
  private static final int MAX_FEEDBACK_SAMPLES = 200;
  private static final Duration FEEDBACK_TTL = Duration.ofDays(30);

  private final StringRedisTemplate redisTemplate;
  private final ObjectMapper objectMapper;
  private final AgentCheckpointRepository checkpointRepository;
  private final org.springframework.jdbc.core.JdbcTemplate db;

  public AgentCheckpointService(
      StringRedisTemplate redisTemplate,
      ObjectMapper objectMapper,
      AgentCheckpointRepository checkpointRepository,
      org.springframework.jdbc.core.JdbcTemplate db) {
    this.db = db;
    this.redisTemplate = redisTemplate;
    this.objectMapper = objectMapper;
    this.checkpointRepository = checkpointRepository;
  }

  public VideoContext loadContext(Long mediaId) {
    return checkpointRepository.read(
        mediaId, mediaCheckpoint("context"), checkpointKey(mediaId), "context", VideoContext.class);
  }

  public AgentState loadResult(Long mediaId, String goal) {
    return loadResult(mediaId, goal, AnalysisMode.GENERAL);
  }

  public AgentState loadResult(Long mediaId, String goal, AnalysisMode mode) {
    return checkpointRepository.read(
        mediaId,
        goalCheckpoint(goal, mode, "result"),
        goalKey(mediaId, goal, mode),
        "result",
        AgentState.class);
  }

  public AgentState.AgentPlan loadPlan(Long mediaId, String goal) {
    return loadPlan(mediaId, goal, AnalysisMode.GENERAL);
  }

  public AgentState.AgentPlan loadPlan(Long mediaId, String goal, AnalysisMode mode) {
    return checkpointRepository.read(
        mediaId,
        goalCheckpoint(goal, mode, "plan"),
        goalKey(mediaId, goal, mode),
        "plan",
        AgentState.AgentPlan.class);
  }

  public TaskStage loadStage(Long mediaId, String goal) {
    return loadStage(mediaId, goal, AnalysisMode.GENERAL);
  }

  public TaskStage loadStage(Long mediaId, String goal, AnalysisMode mode) {
    return checkpointRepository.readStage(
        mediaId, goalCheckpoint(goal, mode, "stage"), goalKey(mediaId, goal, mode));
  }

  public void saveStage(Long mediaId, String goal, TaskStage stage) {
    saveStage(mediaId, goal, AnalysisMode.GENERAL, stage);
  }

  public void saveStage(Long mediaId, String goal, AnalysisMode mode, TaskStage stage) {
    AnalysisRuns.renewCurrent();
    String key = goalKey(mediaId, goal, mode);
    checkpointRepository.writeStage(mediaId, goalCheckpoint(goal, mode, "stage"), key, stage);
    rememberGoalKey(mediaId, key);
  }

  private String version = "agent3";

  @org.springframework.beans.factory.annotation.Autowired
  void configureAgent(
      @org.springframework.beans.factory.annotation.Value("${ai.deepseek.model:deepseek-flash}")
          String model,
      @org.springframework.beans.factory.annotation.Value("${agent.revision:1}") String revision) {
    version = "agent3-" + AnalysisTaskKeys.goalDigest(model + "|" + revision).substring(0, 16);
  }

  public String version() {
    return version;
  }

  private String chunkField = "chunks:v3";

  @org.springframework.beans.factory.annotation.Autowired
  void configureChunkSchema(
      @org.springframework.beans.factory.annotation.Value("${ai.embedding.model}") String model,
      @org.springframework.beans.factory.annotation.Value("${ai.embedding.revision:1}")
          String revision) {
    chunkField = "chunks:v3:" + AnalysisTaskKeys.goalDigest(model + "|" + revision);
  }

  public List<VideoChunk> loadChunks(Long mediaId) {
    return checkpointRepository.read(
        mediaId,
        mediaCheckpoint(chunkField),
        checkpointKey(mediaId),
        chunkField,
        new TypeReference<List<VideoChunk>>() {});
  }

  public void saveContext(Long mediaId, VideoContext context) {
    AnalysisRuns.renewCurrent();
    VideoContext reusableContext = new VideoContext(context.source(), "", context.segments());
    checkpointRepository.write(
        mediaId,
        mediaCheckpoint("context"),
        mediaCheckpoint("stage"),
        checkpointKey(mediaId),
        "context",
        TaskStage.CONTEXT_COMPLETED,
        reusableContext);
  }

  String pendingVectorKey() {
    return "vector:pending:" + chunkField;
  }

  @Transactional
  public void saveChunks(Long mediaId, List<VideoChunk> chunks) {
    AnalysisRuns.renewCurrent();
    checkpointRepository.write(
        mediaId,
        mediaCheckpoint(chunkField),
        mediaCheckpoint("stage"),
        checkpointKey(mediaId),
        chunkField,
        TaskStage.CHUNKS_COMPLETED,
        List.copyOf(chunks));
    if (chunks.stream().anyMatch(chunk -> !chunk.embedding().isEmpty())) {
      checkpointRepository.writeStandalone(
          mediaId,
          pendingVectorKey(),
          checkpointKey(mediaId),
          "vectorPending",
          TaskStage.CHUNKS_COMPLETED,
          Boolean.TRUE);
    }
  }

  @Transactional
  public void saveResult(Long mediaId, AgentState state) {
    saveResult(mediaId, state, AnalysisMode.GENERAL);
  }

  public record Version(long id, String title, java.time.LocalDateTime createdAt) {}

  public List<Version> versions(Long media, String goal, AnalysisMode mode) {
    return db.query(
        "select id,title,created_at from document_versions where media_id=? and goal_hash=? order by id desc limit 30",
        (rs, i) ->
            new Version(rs.getLong(1), rs.getString(2), rs.getTimestamp(3).toLocalDateTime()),
        media,
        AnalysisTaskKeys.goalDigest(goal, mode));
  }

  public record HistoryEntry(
      long id, String title, java.time.LocalDateTime createdAt, boolean archived) {}

  public List<HistoryEntry> history(Long media) {
    return db.query(
        "select id,title,created_at,schema_version from document_versions where media_id=? order by created_at desc,id desc limit 30",
        (rs, i) ->
            new HistoryEntry(
                rs.getLong(1),
                rs.getString(2),
                rs.getTimestamp(3).toLocalDateTime(),
                "archive-v6".equals(rs.getString(4))),
        media);
  }

  public String document(Long media, long id) {
    var rows =
        db.queryForList(
            "select markdown from document_versions where media_id=? and id=?",
            String.class,
            media,
            id);
    if (rows.isEmpty()) throw new java.util.NoSuchElementException("文稿版本不存在");
    return rows.getFirst();
  }

  @Transactional
  public void saveResult(Long mediaId, AgentState state, AnalysisMode mode) {
    AnalysisRuns.guard();
    if (db.queryForList("select id from media_files where id=? for update", Long.class, mediaId)
        .isEmpty()) throw new java.util.NoSuchElementException("媒体已删除");
    var run = AnalysisRuns.claimedRun();
    db.update(
        "insert into document_versions(media_id,goal_hash,schema_version,run_id,title,markdown) select id,?,?,?,?,? from media_files where id=? on duplicate key update run_id=run_id",
        AnalysisTaskKeys.goalDigest(state.goal(), mode),
        version,
        run == null ? java.util.UUID.randomUUID().toString() : run,
        state.result().title(),
        TaskStatus.completed(state).result(),
        mediaId);
    if (run != null)
      db.update(
          "update media_files set ai_summary=? where id=?", state.result().toMarkdown(), mediaId);
    TaskStage stage =
        state.uncertainty().isBlank()
            ? TaskStage.ANALYSIS_COMPLETED
            : TaskStage.ANALYSIS_COMPLETED_WITH_WARNINGS;
    String key = goalKey(mediaId, state.goal(), mode);
    checkpointRepository.write(
        mediaId,
        goalCheckpoint(state.goal(), mode, "result"),
        goalCheckpoint(state.goal(), mode, "stage"),
        key,
        "result",
        stage,
        state);
    rememberGoalKey(mediaId, key);
  }

  @Transactional
  public void publish(Long mediaId, AgentState state, AnalysisMode mode, AgentNotebook book) {
    AnalysisRuns.guard();
    if (book != null) saveNotebook(mediaId, state.goal(), mode, book);
    if (state.plan() != null) savePlan(mediaId, state.goal(), mode, state.plan());
    saveResult(mediaId, state, mode);
  }

  public void savePlan(Long mediaId, String goal, AgentState.AgentPlan plan) {
    savePlan(mediaId, goal, AnalysisMode.GENERAL, plan);
  }

  public void savePlan(Long mediaId, String goal, AnalysisMode mode, AgentState.AgentPlan plan) {
    String key = goalKey(mediaId, goal, mode);
    checkpointRepository.write(
        mediaId,
        goalCheckpoint(goal, mode, "plan"),
        goalCheckpoint(goal, mode, "stage"),
        key,
        "plan",
        TaskStage.PLAN_COMPLETED,
        plan);
    rememberGoalKey(mediaId, key);
  }

  public AgentNotebook notebook(Long id, String goal, AnalysisMode mode) {
    return checkpointRepository.read(
        id,
        goalCheckpoint(goal, mode, "notebook"),
        goalKey(id, goal, mode),
        "notebook",
        AgentNotebook.class);
  }

  public void saveNotebook(Long id, String goal, AnalysisMode mode, AgentNotebook notebook) {
    AnalysisRuns.renewCurrent();
    String key = goalKey(id, goal, mode);
    checkpointRepository.writeStandalone(
        id,
        goalCheckpoint(goal, mode, "notebook"),
        key,
        "notebook",
        TaskStage.AGENT_LOOP,
        notebook);
    rememberGoalKey(id, key);
  }

  public void stageRevision(Long mediaId, String goal, AgentState.AgentPlan plan) {
    stageRevision(mediaId, goal, AnalysisMode.GENERAL, plan);
  }

  public void stageRevision(
      Long mediaId, String goal, AnalysisMode mode, AgentState.AgentPlan plan) {
    stageRevision(mediaId, goal, mode, plan, null);
  }

  public void stageRevision(
      Long mediaId, String goal, AnalysisMode mode, AgentState.AgentPlan plan, String target) {
    if (target != null) {
      var current = notebook(mediaId, goal, mode);
      if (current == null) throw new IllegalArgumentException("该文稿没有可编辑章节");
      current.section(target);
    }
    String key = revisionKey(mediaId, goal, mode);
    checkpointRepository.writeStandalone(
        mediaId,
        revisionCheckpoint(goal, mode),
        key,
        "revision",
        TaskStage.REVISION_PENDING,
        new RevisionCheckpoint(plan, false, target));
    rememberGoalKey(mediaId, key);
  }

  public boolean beginStagedRevision(Long mediaId, String goal) {
    return beginStagedRevision(mediaId, goal, AnalysisMode.GENERAL);
  }

  public boolean isRevisionPending(Long mediaId, String goal, AnalysisMode mode) {
    RevisionCheckpoint revision =
        checkpointRepository.read(
            mediaId,
            revisionCheckpoint(goal, mode),
            revisionKey(mediaId, goal, mode),
            "revision",
            RevisionCheckpoint.class);
    return revision != null && !revision.applied();
  }

  @Transactional
  public boolean beginStagedRevision(Long mediaId, String goal, AnalysisMode mode) {
    String key = revisionKey(mediaId, goal, mode);
    RevisionCheckpoint revision =
        checkpointRepository.read(
            mediaId, revisionCheckpoint(goal, mode), key, "revision", RevisionCheckpoint.class);
    if (revision == null) return false;
    AnalysisRuns.guard();
    if (revision.applied()) return true;

    AgentState prior = loadResult(mediaId, goal, mode);
    if (prior != null && prior.result() != null) {
      String archive = key + ":previous";
      checkpointRepository.writeStandalone(
          mediaId,
          "previous:" + version + ":" + AnalysisTaskKeys.goalDigest(goal, mode),
          archive,
          "previous",
          TaskStage.COMPLETED,
          prior);
      rememberGoalKey(mediaId, archive);
    }
    var current = revision.target() == null ? null : notebook(mediaId, goal, mode);
    if (revision.target() != null && current == null) throw new IllegalStateException("原稿已失效");
    checkpointRepository.deleteByPrefix(mediaId, goalCheckpoint(goal, mode, ""));
    redisTemplate.delete(goalKey(mediaId, goal, mode));
    if (current != null)
      saveNotebook(
          mediaId,
          goal,
          mode,
          new AgentNotebook(
              current.blocks(),
              List.of(),
              List.of("原章节 " + current.section(revision.target()).body()),
              0,
              revision.target()));
    if (revision.plan() != null) savePlan(mediaId, goal, mode, revision.plan());
    checkpointRepository.writeStandalone(
        mediaId,
        revisionCheckpoint(goal, mode),
        key,
        "revision",
        TaskStage.REVISION_APPLIED,
        new RevisionCheckpoint(revision.plan(), true, revision.target()));
    return true;
  }

  public void completeStagedRevision(Long mediaId, String goal, AnalysisMode mode) {
    checkpointRepository.delete(
        mediaId, revisionCheckpoint(goal, mode), revisionKey(mediaId, goal, mode));
  }

  public void cancelStagedRevision(Long mediaId, String goal) {
    cancelStagedRevision(mediaId, goal, AnalysisMode.GENERAL);
  }

  public void cancelStagedRevision(Long mediaId, String goal, AnalysisMode mode) {
    checkpointRepository.delete(
        mediaId, revisionCheckpoint(goal, mode), revisionKey(mediaId, goal, mode));
  }

  public void saveFeedback(AgentFeedback feedback) {
    try {
      redisTemplate
          .opsForList()
          .rightPush(
              feedbackKey(feedback.mediaId()),
              objectMapper.writeValueAsString(feedback.normalized()));
      redisTemplate.opsForList().trim(feedbackKey(feedback.mediaId()), -MAX_FEEDBACK_SAMPLES, -1);
      redisTemplate.expire(feedbackKey(feedback.mediaId()), FEEDBACK_TTL);
    } catch (Exception e) {
      throw new IllegalStateException("保存 Agent 用户反馈失败", e);
    }
  }

  public List<AgentFeedback> loadFeedback(Long mediaId) {
    List<String> values = redisTemplate.opsForList().range(feedbackKey(mediaId), 0, -1);
    if (values == null) return List.of();
    return values.stream()
        .map(
            value -> {
              try {
                return objectMapper.readValue(value, AgentFeedback.class);
              } catch (Exception e) {
                log.warn("agent_feedback_deserialize_failed mediaId={}", mediaId, e);
                return null;
              }
            })
        .filter(java.util.Objects::nonNull)
        .toList();
  }

  public void saveFailure(Long mediaId, String goal, TaskStage failedStage, Exception error) {
    saveFailure(mediaId, goal, AnalysisMode.GENERAL, failedStage, error);
  }

  public void saveFailure(
      Long mediaId, String goal, AnalysisMode mode, TaskStage failedStage, Exception error) {
    String key = goalKey(mediaId, goal, mode);
    checkpointRepository.writeStage(
        mediaId, goalCheckpoint(goal, mode, "stage"), key, TaskStage.FAILED);
    checkpointRepository.writeStandalone(
        mediaId,
        goalCheckpoint(goal, mode, "failure"),
        key,
        "failure",
        TaskStage.FAILED,
        java.util.Map.of("stage", failedStage.name(), "type", error.getClass().getSimpleName()));
    rememberGoalKey(mediaId, key);
  }

  public void deleteMedia(Long mediaId) {
    checkpointRepository.deleteByMediaId(mediaId);
    try {
      Set<String> goalKeys = redisTemplate.opsForSet().members(goalIndexKey(mediaId));
      List<String> keys = new ArrayList<>();
      keys.add(checkpointKey(mediaId));
      keys.add(feedbackKey(mediaId));
      String history = "followup:index:" + mediaId;
      Set<String> related = redisTemplate.opsForSet().members(history);
      if (related != null) keys.addAll(related);
      keys.add(history);
      keys.add(goalIndexKey(mediaId));
      if (goalKeys != null) keys.addAll(goalKeys);
      redisTemplate.delete(keys);
    } catch (RuntimeException e) {
      log.warn("agent_checkpoint_cache_cleanup_failed mediaId={}", mediaId, e);
    }
  }

  private void rememberGoalKey(Long mediaId, String key) {
    try {
      redisTemplate.opsForSet().add(goalIndexKey(mediaId), key);
      redisTemplate.expire(goalIndexKey(mediaId), Duration.ofDays(7));
    } catch (RuntimeException e) {
      log.warn("agent_checkpoint_index_write_failed mediaId={} key={}", mediaId, key, e);
    }
  }

  private String checkpointKey(Long mediaId) {
    return "agent:checkpoint:" + mediaId;
  }

  private String goalKey(Long mediaId, String goal, AnalysisMode mode) {
    return checkpointKey(mediaId)
        + ":goal:"
        + version
        + ":"
        + AnalysisTaskKeys.goalDigest(goal, mode);
  }

  private String feedbackKey(Long mediaId) {
    return "agent:feedback:" + mediaId;
  }

  private String revisionKey(Long mediaId, String goal, AnalysisMode mode) {
    return goalKey(mediaId, goal, mode) + ":revision";
  }

  private String revisionCheckpoint(String goal, AnalysisMode mode) {
    return "revision:" + version + ":" + AnalysisTaskKeys.goalDigest(goal, mode);
  }

  private String goalIndexKey(Long mediaId) {
    return checkpointKey(mediaId) + ":goals";
  }

  private String mediaCheckpoint(String field) {
    return "media:" + field;
  }

  private String goalCheckpoint(String goal, AnalysisMode mode, String field) {
    return "goal:" + version + ":" + AnalysisTaskKeys.goalDigest(goal, mode) + ":" + field;
  }

  private record RevisionCheckpoint(AgentState.AgentPlan plan, boolean applied, String target) {}

  public AgentState previous(Long mediaId, String goal, AnalysisMode mode) {
    return checkpointRepository.read(
        mediaId,
        "previous:" + version + ":" + AnalysisTaskKeys.goalDigest(goal, mode),
        revisionKey(mediaId, goal, mode) + ":previous",
        "previous",
        AgentState.class);
  }
}
