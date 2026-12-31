package com.example.server.service;

import com.example.server.utils.AnalysisTaskKeys;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Duration;
import java.time.Instant;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.DoubleAdder;
import java.util.concurrent.atomic.LongAdder;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;

@Service
public class AgentTelemetry {

  private static final Logger log = LoggerFactory.getLogger(AgentTelemetry.class);
  private static final int MAX_TRACES = 500;
  private static final Duration TRACE_TTL = Duration.ofDays(7);

  private final Map<String, TraceData> running = new ConcurrentHashMap<>();
  private final Map<String, TraceData> traces = new ConcurrentHashMap<>();
  private final Map<String, String> latestTraceByTask = new ConcurrentHashMap<>();
  private final ThreadLocal<String> currentTrace = new ThreadLocal<>();
  private final StringRedisTemplate redisTemplate;
  private final ObjectMapper objectMapper;

  public AgentTelemetry(StringRedisTemplate redisTemplate, ObjectMapper objectMapper) {
    this.redisTemplate = redisTemplate;
    this.objectMapper = objectMapper;
  }

  private long totalTokenLimit;

  @org.springframework.beans.factory.annotation.Autowired
  void configureTotalLimit(
      @org.springframework.beans.factory.annotation.Value("${agent.budget.total-tokens:0}")
          long limit) {
    if (limit < 0) throw new IllegalArgumentException("综合用量上限不能为负数");
    this.totalTokenLimit = limit;
  }

  private long totalRemaining() {
    var trace = currentTrace.get() == null ? null : find(currentTrace.get());
    if (totalTokenLimit == 0 || trace == null) return Long.MAX_VALUE;
    return totalTokenLimit
        - trace.counterValue("budgetTokens")
        - trace.counterValue("auxiliaryTokens");
  }

  public void checkTotalLimit() {
    if (totalRemaining() <= 0)
      throw new AgentLoopService.BudgetExceededException("本次执行已达综合 Token 上限，已停止发起新的模型请求");
  }

  public String start(Long taskId, String goal) {
    String goalDigest = AnalysisTaskKeys.goalDigest(goal);
    String taskKey = taskKey(taskId, goalDigest);
    if (traces.size() >= MAX_TRACES) {
      traces.values().stream()
          .min(Comparator.comparing(trace -> trace.startedAt))
          .ifPresent(
              trace -> {
                traces.remove(trace.traceId);
                latestTraceByTask.remove(trace.taskKey, trace.traceId);
              });
    }
    String traceId = UUID.randomUUID().toString();
    var data = new TraceData(traceId, taskId, goalDigest, taskKey);
    traces.put(traceId, data);
    running.put(traceId, data);
    latestTraceByTask.put(taskKey, traceId);
    currentTrace.set(traceId);
    persist(data, true);
    log.info("agent_trace traceId={} taskId={} stage=START status=SUCCESS", traceId, taskId);
    return traceId;
  }

  private TraceData find(String id) {
    return running.getOrDefault(id, traces.get(id));
  }

  public void bind(String traceId) {
    currentTrace.set(traceId);
  }

  public String currentTraceId() {
    return currentTrace.get();
  }

  /**
   * Temporarily bind a trace ID in a child worker thread without removing it from {@code running}
   * on exit, keeping parent trace ownership intact across parallel subtasks.
   */
  public Scope bindScope(String traceId) {
    String previous = currentTrace.get();
    if (traceId == null) {
      currentTrace.remove();
    } else {
      currentTrace.set(traceId);
    }
    return () -> {
      if (previous == null) {
        currentTrace.remove();
      } else {
        currentTrace.set(previous);
      }
    };
  }

  @FunctionalInterface
  public interface Scope extends AutoCloseable {
    @Override
    void close();
  }

  public void clear() {
    if (currentTrace.get() != null) running.remove(currentTrace.get());
    currentTrace.remove();
  }

  public void flush(String traceId) {
    TraceData trace = find(traceId);
    if (trace != null) persist(trace, false);
  }

  public void stage(String traceId, String stage, long startedNanos, boolean success) {
    TraceData trace = find(traceId);
    if (trace == null) return;
    long durationMs = (System.nanoTime() - startedNanos) / 1_000_000;
    trace.stageDurations.merge(stage, durationMs, Long::sum);
    trace.increment(stage + "Calls", 1);
    if (!success) OperationCounter.STAGE_ERRORS.increment();
    if (!success) trace.increment("failedStages", 1);
    log.info(
        "agent_trace traceId={} taskId={} stage={} durationMs={} status={}",
        traceId,
        trace.taskId,
        stage,
        durationMs,
        success ? "SUCCESS" : "FAILED");
    persist(trace, false);
  }

  public void increment(String traceId, String metric, long amount) {
    if (traceId == null) return;
    TraceData trace = find(traceId);
    if (trace != null) trace.increment(metric, amount);
  }

  // Counters are shared by both media branches and their virtual threads.
  public void phase(String label) {
    var id = currentTrace.get();
    var trace = id == null ? null : find(id);
    if (trace == null) return;
    trace.phase = label;
    progress(trace, "phaseChanges", 1, true);
  }

  public void progress(String id, String key, long delta) {
    var data = id == null ? null : find(id);
    if (data != null) progress(data, key, delta, key.endsWith("Total"));
  }

  private void progress(TraceData data, String key, long delta, boolean force) {
    data.increment(key, delta);
    long now = System.currentTimeMillis();
    data.lastUpdate = now;
    long previous = data.lastPublished.get();
    if ((force || now - previous >= 1500)
        && data.lastPublished.compareAndSet(previous, now)
        && redisTemplate != null) {
      try {
        synchronized (data) {
          redisTemplate
              .opsForValue()
              .set(
                  traceKey(data.traceId),
                  objectMapper.writeValueAsString(data.snapshot()),
                  TRACE_TTL);
        }
      } catch (RuntimeException | com.fasterxml.jackson.core.JsonProcessingException e) {
        log.debug("progress_unavailable traceId={}", data.traceId, e);
      }
    }
  }

  void notebookProgress(AgentNotebook book) {
    var trace = currentTrace.get() == null ? null : find(currentTrace.get());
    if (trace == null) return;
    trace.notebook =
        Map.of(
            "agentSteps",
            (long) book.steps(),
            "chapters",
            (long) book.blocks().size(),
            "tasksTotal",
            (long) book.tasks().size(),
            "tasksDone",
            book.tasks().values().stream()
                .filter(task -> task.status() == AgentNotebook.Status.DONE)
                .count(),
            "tasksUnresolved",
            book.tasks().values().stream()
                .filter(task -> task.status() == AgentNotebook.Status.UNRESOLVED)
                .count(),
            "tasksExcluded",
            book.tasks().values().stream()
                .filter(task -> task.status() == AgentNotebook.Status.EXCLUDED)
                .count());
    progress(trace, "notebookUpdates", 1, false);
  }

  public record MediaProgress(String phase, long updatedAt, Map<String, Long> counts) {}

  public MediaProgress mediaProgress(Long media, String goal, String runId) {
    if (runId == null) return null;
    var digest = AnalysisTaskKeys.goalDigest(goal);
    var id = latestTraceByTask.get(taskKey(media, digest));
    var local = id == null ? null : find(id);
    var snap =
        local != null && runId.equals(local.runId) && running.containsKey(id)
            ? local.snapshot()
            : latest(media, goal);
    if (!runId.equals(snap.get("runId"))) return null;
    Map<String, Long> numbers = new LinkedHashMap<>();
    if (snap.get("counters") instanceof Map<?, ?> counters)
      counters.forEach(
          (k, v) -> {
            if (k instanceof String key
                && key.matches(
                    "(asr|ocr|chunk)(Done|Total|Failed|CacheHits|Retries)|agentSteps|chapters|tasks(Total|Done|Unresolved|Excluded)|rerankFallbacks|rerankConfigurationErrors")
                && v instanceof Number n) numbers.put(key, n.longValue());
          });
    return new MediaProgress(
        String.valueOf(snap.getOrDefault("phase", "准备分析")),
        snap.get("updatedAt") instanceof Number n ? n.longValue() : 0,
        numbers);
  }

  public void incrementCurrent(String metric, long amount) {
    String traceId = currentTrace.get();
    if (traceId != null) increment(traceId, metric, amount);
  }

  public void valueCurrent(String metric, double value) {
    String traceId = currentTrace.get();
    TraceData trace = traceId == null ? null : find(traceId);
    if (trace != null) trace.values.put(metric, value);
  }

  public void failCurrentStage(String stage, long startedNanos) {
    String traceId = currentTrace.get();
    if (traceId != null) stage(traceId, stage, startedNanos, false);
  }

  public void modelCall(
      String stage,
      String prompt,
      String response,
      double inputPricePerMillion,
      double outputPricePerMillion,
      long startedNanos,
      dev.langchain4j.model.output.TokenUsage usage) {
    long estimatedIn = estimateTokens(prompt), estimatedOut = estimateTokens(response);
    boolean reported =
        usage != null
            && usage.inputTokenCount() != null
            && usage.inputTokenCount() >= 0
            && usage.outputTokenCount() != null
            && usage.outputTokenCount() >= 0
            && ((long) usage.inputTokenCount() + usage.outputTokenCount()) > 0;
    long inputTokens = reported ? usage.inputTokenCount() : estimatedIn;
    long outputTokens = reported ? usage.outputTokenCount() : estimatedOut;
    OperationCounter.MODEL_CALLS.increment();
    OperationCounter.MODEL_TOKENS.add(inputTokens + outputTokens);
    String traceId = currentTrace.get();
    TraceData trace = traceId == null ? null : find(traceId);
    if (trace == null) return;
    trace.increment("budgetTokens", inputTokens + outputTokens);
    if (reported) {
      trace.increment("inputTokensReported", inputTokens);
      trace.increment("outputTokensReported", outputTokens);
    } else trace.increment("usageFallbackCalls", 1);

    trace.increment("modelCalls", 1);
    if (inputPricePerMillion <= 0 || outputPricePerMillion <= 0)
      trace.increment("unpricedCalls", 1);
    trace.increment("inputTokensEstimated", estimatedIn);
    trace.increment("outputTokensEstimated", estimatedOut);
    trace.estimatedCost.add(
        inputTokens * inputPricePerMillion / 1_000_000D
            + outputTokens * outputPricePerMillion / 1_000_000D);
    stage(traceId, stage, startedNanos, true);
  }

  public BudgetUsage currentUsage() {
    String traceId = currentTrace.get();
    TraceData trace = traceId == null ? null : find(traceId);
    return trace == null
        ? new BudgetUsage(0, 0)
        : new BudgetUsage(trace.counterValue("budgetTokens"), trace.estimatedCost.sum());
  }

  public record BudgetUsage(long estimatedTokens, double estimatedCost) {}

  public Map<String, Object> latest(Long taskId, String goal) {
    String goalDigest = AnalysisTaskKeys.goalDigest(goal);
    String taskKey = taskKey(taskId, goalDigest);
    String traceId = latestTraceByTask.get(taskKey);
    TraceData trace = traceId == null ? null : find(traceId);
    try {
      traceId = redisTemplate.opsForValue().get(latestTraceKey(taskId, goalDigest));
      if (traceId == null && trace != null) return trace.snapshot();
      String snapshot = traceId == null ? null : redisTemplate.opsForValue().get(traceKey(traceId));
      return snapshot == null
          ? Map.of()
          : objectMapper.readValue(snapshot, new TypeReference<Map<String, Object>>() {});
    } catch (Exception e) {
      log.warn("agent_trace_read_failed taskId={}", taskId, e);
      return Map.of();
    }
  }

  public void deleteTask(Long taskId) {
    String prefix = taskId + ":";
    Set<String> traceIds = new HashSet<>();
    latestTraceByTask
        .entrySet()
        .removeIf(
            entry -> {
              if (!entry.getKey().startsWith(prefix)) return false;
              traceIds.add(entry.getValue());
              return true;
            });
    try {
      Set<String> latestKeys = redisTemplate.opsForSet().members(traceIndexKey(taskId));
      String ids = traceIndexKey(taskId) + ":ids";
      Set<String> all = redisTemplate.opsForSet().members(ids);
      if (all != null) traceIds.addAll(all);
      redisTemplate.delete(ids);
      if (latestKeys != null) {
        for (String latestKey : latestKeys) {
          String traceId = redisTemplate.opsForValue().get(latestKey);
          if (traceId != null) traceIds.add(traceId);
        }
        redisTemplate.delete(latestKeys);
      }
      traceIds.forEach(traceId -> redisTemplate.delete(traceKey(traceId)));
      redisTemplate.delete(traceIndexKey(taskId));
    } catch (RuntimeException e) {
      log.warn("agent_trace_cleanup_failed taskId={}", taskId, e);
    }
    traces.values().removeIf(t -> t.taskId.equals(taskId));
    running.values().removeIf(t -> t.taskId.equals(taskId));
  }

  private void persist(TraceData trace, boolean started) {
    synchronized (trace) {
      try {
        redisTemplate
            .opsForValue()
            .set(
                traceKey(trace.traceId),
                objectMapper.writeValueAsString(trace.snapshot()),
                TRACE_TTL);
        String ids = traceIndexKey(trace.taskId) + ":ids";
        redisTemplate.opsForSet().add(ids, trace.traceId);
        redisTemplate.expire(ids, TRACE_TTL);
        String latestKey = latestTraceKey(trace.taskId, trace.goalDigest);
        // A late flush from an older attempt must not advance the latest pointer.
        if (started) redisTemplate.opsForValue().set(latestKey, trace.traceId, TRACE_TTL);
        redisTemplate.opsForSet().add(traceIndexKey(trace.taskId), latestKey);
        redisTemplate.expire(traceIndexKey(trace.taskId), TRACE_TTL);
      } catch (Exception e) {
        log.warn("agent_trace_persist_failed traceId={} taskId={}", trace.traceId, trace.taskId, e);
      }
    }
  }

  private String traceKey(String traceId) {
    return "agent:trace:v5:" + traceId;
  }

  private String latestTraceKey(Long taskId, String goalDigest) {
    return "agent:trace:v5:task:" + taskId + ":" + goalDigest;
  }

  private String traceIndexKey(Long taskId) {
    return "agent:trace:v5:task:" + taskId + ":goals";
  }

  private String taskKey(Long taskId, String goalDigest) {
    return taskId + ":" + goalDigest;
  }

  public static long estimateTokens(String text) {
    if (text == null || text.isEmpty()) return 0;
    long nonAscii = text.codePoints().filter(codePoint -> codePoint > 127).count();
    long ascii = text.codePoints().count() - nonAscii;
    return Math.max(1, nonAscii + (ascii + 3) / 4);
  }

  private static class TraceData {
    private final java.util.concurrent.atomic.AtomicLong sequence =
        new java.util.concurrent.atomic.AtomicLong();
    private final String runId = AnalysisRuns.claimedRun();
    private volatile String phase = "准备分析";
    private volatile long lastUpdate = System.currentTimeMillis();
    private final java.util.concurrent.atomic.AtomicLong lastPublished =
        new java.util.concurrent.atomic.AtomicLong();
    private final String traceId;
    private final Long taskId;
    private final String goalDigest;
    private final String taskKey;
    private final String distributedTraceId = com.example.server.config.TraceScope.traceId();
    private final Instant startedAt = Instant.now();
    private final Map<String, Long> stageDurations = new ConcurrentHashMap<>();
    private final Map<String, LongAdder> counters = new ConcurrentHashMap<>();
    private final Map<String, Double> values = new ConcurrentHashMap<>();
    private final DoubleAdder estimatedCost = new DoubleAdder();
    private volatile long tokenBudgetOverride = 0;
    private volatile double costBudgetOverride = 0;

    private TraceData(String traceId, Long taskId, String goalDigest, String taskKey) {
      this.traceId = traceId;
      this.taskId = taskId;
      this.goalDigest = goalDigest;
      this.taskKey = taskKey;
    }

    private void increment(String metric, long amount) {
      counters.computeIfAbsent(metric, key -> new LongAdder()).add(amount);
    }

    private long counterValue(String metric) {
      LongAdder value = counters.get(metric);
      return value == null ? 0 : value.sum();
    }

    private volatile Map<String, Long> notebook = Map.of();

    private Map<String, Object> snapshot() {
      Map<String, Long> counterSnapshot = new LinkedHashMap<>();
      counters.forEach((key, value) -> counterSnapshot.put(key, value.sum()));
      Map<String, Object> result = new LinkedHashMap<>();
      result.put("traceId", traceId);
      if (runId != null) result.put("runId", runId);
      result.put("phase", phase);
      result.put("updatedAt", lastUpdate);
      if (distributedTraceId != null) result.put("distributedTraceId", distributedTraceId);
      result.put("sequence", sequence.incrementAndGet());
      result.put("taskId", taskId);
      result.put("goalDigest", goalDigest);
      result.put("startedAt", startedAt);
      result.put("stageDurationMs", new LinkedHashMap<>(stageDurations));
      counterSnapshot.putAll(notebook);
      result.put("counters", counterSnapshot);
      result.put("values", new LinkedHashMap<>(values));
      result.put("estimatedCost", estimatedCost.sum());
      result.put("totalTokens", counterValue("budgetTokens") + counterValue("auxiliaryTokens"));
      result.put("auxiliaryEstimatedCny", counterValue("auxiliaryNanoCny") / 1_000_000_000D);
      return result;
    }
  }

  public void setBudgetOverride(long tokenBudget, double costBudget) {
    String traceId = currentTrace.get();
    TraceData trace = traceId == null ? null : find(traceId);
    if (trace == null) return;
    if (tokenBudget > 0) {
      trace.tokenBudgetOverride = tokenBudget;
      trace.values.put("effectiveTokenBudget", (double) tokenBudget);
    }
    if (costBudget > 0) {
      trace.costBudgetOverride = costBudget;
      trace.values.put("effectiveCostBudget", costBudget);
    }
  }

  public long effectiveTokenBudget(long fallback) {
    String traceId = currentTrace.get();
    TraceData trace = traceId == null ? null : find(traceId);
    return trace != null && trace.tokenBudgetOverride > 0 ? trace.tokenBudgetOverride : fallback;
  }

  public double effectiveCostBudget(double fallback) {
    String traceId = currentTrace.get();
    TraceData trace = traceId == null ? null : find(traceId);
    return trace != null && trace.costBudgetOverride > 0 ? trace.costBudgetOverride : fallback;
  }

  public int outputLimit(
      String prompt, long tokenBudget, double costBudget, double inputPrice, double outputPrice) {
    return outputLimit(prompt, tokenBudget, costBudget, inputPrice, outputPrice, 32768);
  }

  public int outputLimit(
      String prompt,
      long tokenBudget,
      double costBudget,
      double inputPrice,
      double outputPrice,
      int maxOutputTokens) {
    long resolvedTokenBudget = effectiveTokenBudget(tokenBudget);
    double resolvedCostBudget = effectiveCostBudget(costBudget);
    BudgetUsage usage = currentUsage();
    long estimate = estimateTokens(prompt);
    long available =
        Math.min(totalRemaining(), resolvedTokenBudget - usage.estimatedTokens()) - estimate;
    if (resolvedCostBudget > 0) {
      double remaining =
          (resolvedCostBudget - usage.estimatedCost()) * 1_000_000D - estimate * inputPrice;
      available = Math.min(available, (long) Math.floor(remaining / outputPrice));
    }
    if (available < 1) {
      OperationCounter.BUDGET_REJECTIONS.increment();
      throw new AgentLoopService.BudgetExceededException("模型请求预计超出剩余 Token 或成本预算");
    }
    return (int) Math.min(Math.max(1, maxOutputTokens), available);
  }
}
