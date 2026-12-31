package com.example.server.service;

import com.example.server.dto.AgentFeedback;
import com.example.server.dto.AgentState;
import com.example.server.dto.TaskStage;
import com.example.server.dto.TaskStatus;
import com.example.server.dto.VideoChunk;
import com.example.server.dto.VideoContext;
import com.example.server.media.vision.VisionModel;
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
        mediaId,
        mediaCheckpoint(contextField),
        checkpointKey(mediaId),
        contextField,
        VideoContext.class);
  }

  public boolean needsFrameRepair(Long id) {
    var context = loadContext(id);
    return context != null && context.hasMissingFrames();
  }

  public AgentState loadResult(Long mediaId, String goal) {
    return NoteOutline.forDisplay(
        checkpointRepository.read(
            mediaId,
            goalCheckpoint(goal, "result"),
            goalKey(mediaId, goal),
            "result",
            AgentState.class));
  }

  public AgentState.AgentPlan loadPlan(Long mediaId, String goal) {
    return checkpointRepository.read(
        mediaId,
        goalCheckpoint(goal, "plan"),
        goalKey(mediaId, goal),
        "plan",
        AgentState.AgentPlan.class);
  }

  public TaskStage loadStage(Long mediaId, String goal) {
    return checkpointRepository.readStage(
        mediaId, goalCheckpoint(goal, "stage"), goalKey(mediaId, goal));
  }

  public void saveStage(Long mediaId, String goal, TaskStage stage) {
    AnalysisRuns.renewCurrent();
    String key = goalKey(mediaId, goal);
    checkpointRepository.writeStage(mediaId, goalCheckpoint(goal, "stage"), key, stage);
    rememberGoalKey(mediaId, key);
  }

  private String contextField = "context";

  private String mediaSchema = "";

  @org.springframework.beans.factory.annotation.Autowired
  void configureMediaSchema(
      @org.springframework.beans.factory.annotation.Value("${ai.asr.model}") String asrModel,
      @org.springframework.beans.factory.annotation.Qualifier("speechCacheScope") String asrCacheId,
      @org.springframework.beans.factory.annotation.Value("${media.revision:1}")
          String mediaRevision,
      VisionModel visionModel) {
    this.mediaSchema =
        asrModel + "|" + visionModel.schemaKey() + "|" + asrCacheId + "|" + mediaRevision;
  }

  @jakarta.annotation.PostConstruct
  void isolateSchema() {
    String suffix = ":" + AnalysisTaskKeys.goalDigest(mediaSchema).substring(0, 16);
    contextField += suffix;
    version += "-" + suffix.substring(1);
    chunkField += suffix;
  }

  private String version = "agent5";

  @org.springframework.beans.factory.annotation.Autowired
  void configureAgent(
      @org.springframework.beans.factory.annotation.Value("${ai.chat.model:deepseek-flash}")
          String model,
      @org.springframework.beans.factory.annotation.Value("${agent.revision:1}${LLM_BASE_URL:}")
          String revision) {
    version = "agent5-" + AnalysisTaskKeys.goalDigest(model + "|" + revision).substring(0, 16);
  }

  public String version() {
    return version;
  }

  private String chunkField = "chunks:v3";

  @org.springframework.beans.factory.annotation.Autowired
  void configureChunkSchema(
      @org.springframework.beans.factory.annotation.Value("${ai.embedding.scope}") String scope) {
    chunkField = "chunks:v3:" + AnalysisTaskKeys.goalDigest(scope);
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
    VideoContext reusableContext = context.withGoal("");
    checkpointRepository.write(
        mediaId,
        mediaCheckpoint(contextField),
        mediaCheckpoint("stage"),
        checkpointKey(mediaId),
        contextField,
        TaskStage.CONTEXT_COMPLETED,
        reusableContext);
  }

  private String insightKey() {
    return "insight:" + chunkField + ":" + version;
  }

  @Transactional
  public void saveRepairedContext(Long mediaId, VideoContext context) {
    AnalysisRuns.guard();
    checkpointRepository.invalidate(
        mediaId,
        checkpointKey(mediaId),
        java.util.Map.of(
            mediaCheckpoint(chunkField),
            chunkField,
            mediaCheckpoint(insightKey()),
            insightKey(),
            pendingVectorKey(),
            "vectorPending"));
    saveContext(mediaId, context);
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

  public record Version(long id, String title, java.time.LocalDateTime createdAt) {}

  public List<Version> versions(Long media, String goal) {
    return db.query(
        "select id,title,created_at from document_versions where media_id=? and goal_hash=? order by id desc limit 30",
        (rs, i) ->
            new Version(rs.getLong(1), rs.getString(2), rs.getTimestamp(3).toLocalDateTime()),
        media,
        AnalysisTaskKeys.goalDigest(goal));
  }

  public record HistoryEntry(long id, String title, java.time.LocalDateTime createdAt) {}

  public List<HistoryEntry> history(Long media) {
    return db.query(
        "select id,title,created_at from document_versions where media_id=? order by created_at desc,id desc limit 30",
        (rs, i) ->
            new HistoryEntry(rs.getLong(1), rs.getString(2), rs.getTimestamp(3).toLocalDateTime()),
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
  public void saveResult(Long mediaId, AgentState state) {
    AnalysisRuns.guard();
    if (db.queryForList("select id from media_files where id=? for update", Long.class, mediaId)
        .isEmpty()) throw new java.util.NoSuchElementException("媒体已删除");
    var run = AnalysisRuns.claimedRun();
    db.update(
        "insert into document_versions(media_id,goal_hash,schema_version,run_id,title,markdown) select id,?,?,?,?,? from media_files where id=? on duplicate key update run_id=run_id",
        AnalysisTaskKeys.goalDigest(state.goal()),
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
    String key = goalKey(mediaId, state.goal());
    checkpointRepository.write(
        mediaId,
        goalCheckpoint(state.goal(), "result"),
        goalCheckpoint(state.goal(), "stage"),
        key,
        "result",
        stage,
        state);
    rememberGoalKey(mediaId, key);
  }

  @Transactional
  public void publish(Long mediaId, AgentState state, AgentNotebook book) {
    AnalysisRuns.guard();
    AnalysisRuns.seal();
    if (book != null) saveNotebook(mediaId, state.goal(), book);
    if (state.plan() != null) savePlan(mediaId, state.goal(), state.plan());
    saveResult(mediaId, state);
  }

  public void savePlan(Long mediaId, String goal, AgentState.AgentPlan plan) {
    String key = goalKey(mediaId, goal);
    checkpointRepository.write(
        mediaId,
        goalCheckpoint(goal, "plan"),
        goalCheckpoint(goal, "stage"),
        key,
        "plan",
        TaskStage.PLAN_COMPLETED,
        plan);
    rememberGoalKey(mediaId, key);
  }

  @Transactional
  public void historyStep(
      Long id, String goal, AgentNotebook b, String tool, String text, AgentSession.Turn turn) {
    AnalysisRuns.guard();
    db.update(
        """
        INSERT INTO agent_history(media_id, session_id, step_no, tool, content, turn_message)
        VALUES(?,?,?,?,?,?)
        ON DUPLICATE KEY UPDATE content=VALUES(content), tool=VALUES(tool), turn_message=VALUES(turn_message)
        """,
        id,
        b.session(),
        b.steps(),
        tool,
        text,
        turn == null ? null : objectMapper.valueToTree(turn).toString());
    saveNotebook(id, goal, b);
  }

  public String readStep(Long id, String session, int step) {
    var rows =
        db.queryForList(
            "select content from agent_history where media_id=? and session_id=? and step_no=?",
            String.class,
            id,
            session,
            step);
    return rows.isEmpty() ? "未找到" : rows.getFirst();
  }

  public String findSteps(Long id, String session, String query, int throughStep) {
    return db.queryForList(
            "select step_no,tool from agent_history where media_id=? and session_id=? and step_no<=? and locate(?,content)>0 order by step_no",
            id,
            session,
            throughStep,
            query)
        .toString();
  }

  @Transactional
  public void stop(Long id, String goal, boolean cancel) {
    AnalysisRuns.guard();
    if (cancel) {
      boolean wasRevision = hasStagedRevision(id, goal);
      completeStagedRevision(id, goal);
      if (loadResult(id, goal) != null) return;
      var original = wasRevision ? previous(id, goal) : null;
      var book = notebook(id, goal);
      if (book != null)
        db.update(
            "delete from agent_history where media_id=? and session_id=?", id, book.session());
      checkpointRepository.deleteByPrefix(id, goalCheckpoint(goal, ""));
      redisTemplate.delete(goalKey(id, goal));
      if (original != null) {
        checkpointRepository.write(
            id,
            goalCheckpoint(goal, "result"),
            goalCheckpoint(goal, "stage"),
            goalKey(id, goal),
            "result",
            TaskStage.COMPLETED,
            original);
        if (original.plan() != null) savePlan(id, goal, original.plan());
        saveStage(id, goal, TaskStage.COMPLETED);
        return;
      }
    } else {
      var b = notebook(id, goal);
      String pending = AnalysisRuns.pendingDirections();
      if (!pending.isBlank()) {
        if (b == null) b = AgentNotebook.empty();
        saveNotebook(id, goal, b.withDirections(AgentSession.merge(b.directions(), pending)));
      }
    }
    saveStage(id, goal, cancel ? TaskStage.CANCELLED : TaskStage.PAUSED);
  }

  public com.example.server.dto.VideoInsight insight(Long id) {
    var key = insightKey();
    return checkpointRepository.read(
        id,
        mediaCheckpoint(key),
        checkpointKey(id),
        key,
        com.example.server.dto.VideoInsight.class);
  }

  public void saveInsight(Long id, com.example.server.dto.VideoInsight value) {
    var key = insightKey();
    checkpointRepository.writeStandalone(
        id, mediaCheckpoint(key), checkpointKey(id), key, TaskStage.CHUNKS_COMPLETED, value);
  }

  public AgentNotebook notebook(Long id, String goal) {
    return checkpointRepository.read(
        id, goalCheckpoint(goal, "notebook"), goalKey(id, goal), "notebook", AgentNotebook.class);
  }

  public void saveNotebook(Long id, String goal, AgentNotebook notebook) {
    AnalysisRuns.renewCurrent();
    String key = goalKey(id, goal);
    checkpointRepository.writeStandalone(
        id, goalCheckpoint(goal, "notebook"), key, "notebook", TaskStage.AGENT_LOOP, notebook);
    rememberGoalKey(id, key);
  }

  public void stageRevision(Long mediaId, String goal, AgentState.AgentPlan plan) {
    stageRevision(mediaId, goal, plan, null);
  }

  public void stageRevision(Long mediaId, String goal, AgentState.AgentPlan plan, String target) {
    if (target != null) {
      var current = notebook(mediaId, goal);
      if (current == null) throw new IllegalArgumentException("该文稿没有可编辑章节");
      current.section(target);
    }
    String key = revisionKey(mediaId, goal);
    checkpointRepository.writeStandalone(
        mediaId,
        revisionCheckpoint(goal),
        key,
        "revision",
        TaskStage.REVISION_PENDING,
        new RevisionCheckpoint(plan, false, target));
    rememberGoalKey(mediaId, key);
  }

  public boolean personalized(Long id, String goal) {
    var b = notebook(id, goal);
    return b != null && (!b.directions().isBlank() || b.target() != null);
  }

  public boolean hasStagedRevision(Long id, String goal) {
    return checkpointRepository.read(
            id,
            revisionCheckpoint(goal),
            revisionKey(id, goal),
            "revision",
            RevisionCheckpoint.class)
        != null;
  }

  public boolean isRevisionPending(Long mediaId, String goal) {
    RevisionCheckpoint revision =
        checkpointRepository.read(
            mediaId,
            revisionCheckpoint(goal),
            revisionKey(mediaId, goal),
            "revision",
            RevisionCheckpoint.class);
    return revision != null && !revision.applied();
  }

  @Transactional
  public boolean beginStagedRevision(Long mediaId, String goal) {
    String key = revisionKey(mediaId, goal);
    RevisionCheckpoint revision =
        checkpointRepository.read(
            mediaId, revisionCheckpoint(goal), key, "revision", RevisionCheckpoint.class);
    if (revision == null) return false;
    AnalysisRuns.guard();
    if (revision.applied()) return true;

    AgentState prior = loadResult(mediaId, goal);
    if (prior != null && prior.result() != null) {
      String archive = key + ":previous";
      checkpointRepository.writeStandalone(
          mediaId,
          "previous:" + version + ":" + AnalysisTaskKeys.goalDigest(goal),
          archive,
          "previous",
          TaskStage.COMPLETED,
          prior);
      rememberGoalKey(mediaId, archive);
    }
    var current = revision.target() == null ? null : notebook(mediaId, goal);
    if (revision.target() != null && current == null) throw new IllegalStateException("原稿已失效");
    checkpointRepository.deleteByPrefix(mediaId, goalCheckpoint(goal, ""));
    redisTemplate.delete(goalKey(mediaId, goal));
    if (current != null)
      saveNotebook(mediaId, goal, AgentNotebook.revision(current.blocks(), revision.target()));
    if (revision.plan() != null) savePlan(mediaId, goal, revision.plan());
    checkpointRepository.writeStandalone(
        mediaId,
        revisionCheckpoint(goal),
        key,
        "revision",
        TaskStage.REVISION_APPLIED,
        new RevisionCheckpoint(revision.plan(), true, revision.target()));
    return true;
  }

  public void completeStagedRevision(Long mediaId, String goal) {
    checkpointRepository.delete(mediaId, revisionCheckpoint(goal), revisionKey(mediaId, goal));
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
    String key = goalKey(mediaId, goal);
    checkpointRepository.writeStage(mediaId, goalCheckpoint(goal, "stage"), key, TaskStage.FAILED);
    checkpointRepository.writeStandalone(
        mediaId,
        goalCheckpoint(goal, "failure"),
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
      String history = "followup:index:v5:" + mediaId;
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

  private String goalKey(Long mediaId, String goal) {
    return checkpointKey(mediaId) + ":goal:" + version + ":" + AnalysisTaskKeys.goalDigest(goal);
  }

  private String feedbackKey(Long mediaId) {
    return "agent:feedback:v5:" + mediaId;
  }

  private String revisionKey(Long mediaId, String goal) {
    return goalKey(mediaId, goal) + ":revision";
  }

  private String revisionCheckpoint(String goal) {
    return "revision:" + version + ":" + AnalysisTaskKeys.goalDigest(goal);
  }

  private String goalIndexKey(Long mediaId) {
    return checkpointKey(mediaId) + ":goals";
  }

  private String mediaCheckpoint(String field) {
    return "media:" + field;
  }

  private String goalCheckpoint(String goal, String field) {
    return "goal:" + version + ":" + AnalysisTaskKeys.goalDigest(goal) + ":" + field;
  }

  private record RevisionCheckpoint(AgentState.AgentPlan plan, boolean applied, String target) {}

  public AgentState previous(Long mediaId, String goal) {
    return checkpointRepository.read(
        mediaId,
        "previous:" + version + ":" + AnalysisTaskKeys.goalDigest(goal),
        revisionKey(mediaId, goal) + ":previous",
        "previous",
        AgentState.class);
  }
}
