package com.example.server.utils;

import com.alibaba.fastjson2.JSON;
import com.alibaba.fastjson2.JSONArray;
import com.alibaba.fastjson2.JSONObject;
import com.example.server.service.AgentExecutionBudget;
import java.io.IOException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.RequestBody;
import okhttp3.Response;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * 支持 DashScope 原生和 Jina/Cohere 风格的重排接口。
 *
 * <p>未配置 {@code ai.rerank.url} 或远程服务不可用时自动降级返回空映射，不影响既有 RRF 混合检索主链路。
 */
@Component
public class RerankerUtils {

  private static final Logger log = LoggerFactory.getLogger(RerankerUtils.class);
  private static final int DEFAULT_TIMEOUT_SECONDS = 30;
  private static final int DEFAULT_MAX_CONCURRENCY = 2;
  private static final MediaType JSON_MEDIA_TYPE =
      MediaType.parse("application/json; charset=utf-8");

  private final GatewayAvailability gateway = new GatewayAvailability();
  private final com.example.server.service.AgentTelemetry telemetry;
  private final String url;
  private final String apiKey;
  private final String model;
  private final boolean standard;
  private final long timeoutMs;
  private final Semaphore permits;
  private final OkHttpClient client;

  public RerankerUtils(String url, String apiKey, String model) {
    this(url, apiKey, model, DEFAULT_TIMEOUT_SECONDS, DEFAULT_MAX_CONCURRENCY, null, "dashscope");
  }

  @Autowired
  public RerankerUtils(
      @Value("${ai.rerank.url:}") String url,
      @Value("${ai.rerank.api-key:}") String apiKey,
      @Value("${ai.rerank.model:qwen3.7-text-rerank}") String model,
      @Value("${ai.rerank.timeout-seconds:30}") int timeoutSeconds,
      @Value("${ai.rerank.concurrency:2}") int maxConcurrency,
      com.example.server.service.AgentTelemetry telemetry,
      @Value("${ai.rerank.protocol:dashscope}") String protocol) {
    this.standard =
        switch (protocol.trim().toLowerCase(java.util.Locale.ROOT)) {
          case "dashscope" -> false;
          case "standard", "jina", "cohere" -> true;
          default -> throw new IllegalArgumentException("RERANK_PROTOCOL 应为 dashscope 或 standard");
        };
    this.telemetry = telemetry;
    this.url = url == null ? "" : url.trim();
    this.apiKey = apiKey == null ? "" : apiKey.trim();
    this.model = model == null ? "" : model.trim();
    this.timeoutMs = TimeUnit.SECONDS.toMillis(Math.max(3, timeoutSeconds));
    this.permits = new Semaphore(Math.max(1, maxConcurrency), true);
    this.client = buildClient(Math.max(3, timeoutSeconds));
  }

  private static OkHttpClient buildClient(int timeoutSeconds) {
    okhttp3.Dispatcher dispatcher = new okhttp3.Dispatcher();
    dispatcher.setMaxRequests(32);
    dispatcher.setMaxRequestsPerHost(8);
    return new OkHttpClient.Builder()
        .dispatcher(dispatcher)
        .connectTimeout(Math.min(10, timeoutSeconds), TimeUnit.SECONDS)
        .readTimeout(timeoutSeconds, TimeUnit.SECONDS)
        .writeTimeout(Math.min(15, timeoutSeconds), TimeUnit.SECONDS)
        .retryOnConnectionFailure(false)
        .build();
  }

  public boolean isEnabled() {
    return !apiKey.isBlank() && !url.isBlank() && !model.isBlank();
  }

  /** 对候选文档执行交叉编码器重排，返回 {@code 原文档下标 -> [0, 1] 相关度分数}；禁用或失败时返回空映射。 */
  public Map<Integer, Double> rerank(String query, List<String> documents) {
    if (!isEnabled()
        || query == null
        || query.isBlank()
        || documents == null
        || documents.isEmpty()) {
      return Map.of();
    }
    AgentExecutionBudget.check("重排");
    if (telemetry != null) telemetry.checkTotalLimit();

    JSONObject payload = new JSONObject();
    payload.put("model", model);
    if (standard) {
      payload.put("query", query);
      payload.put("documents", documents);
      payload.put("top_n", documents.size());
    } else {
      payload.put("input", Map.of("query", query, "documents", documents));
      payload.put("parameters", Map.of("top_n", documents.size(), "return_documents", false));
    }

    Request.Builder builder =
        new Request.Builder()
            .url(url)
            .post(RequestBody.create(payload.toString(), JSON_MEDIA_TYPE));
    builder.addHeader("Authorization", "Bearer " + apiKey);

    long waitMs = Math.min(timeoutMs, AgentExecutionBudget.remainingMillis());
    boolean acquired;
    try {
      acquired = permits.tryAcquire(Math.max(1L, waitMs), TimeUnit.MILLISECONDS);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      AgentExecutionBudget.propagateCancellation(e);
      return Map.of();
    }
    if (!acquired) {
      if (telemetry != null) telemetry.incrementCurrent("rerankFallbacks", 1);
      log.warn("rerank_permit_timeout docs={}", documents.size());
      return Map.of();
    }
    boolean probe;
    try {
      probe = gateway.enter();
    } catch (com.example.server.service.InferenceBlocked blocked) {
      permits.release();
      if (telemetry != null) telemetry.incrementCurrent("rerankFallbacks", 1);
      return Map.of();
    }
    boolean failed = true;
    try {
      var call = client.newCall(builder.build());
      long callTimeoutMs = Math.min(timeoutMs, AgentExecutionBudget.remainingMillis());
      call.timeout().timeout(Math.max(1L, callTimeoutMs), TimeUnit.MILLISECONDS);
      try (Response response = call.execute()) {
        String body = response.body() == null ? "" : response.body().string();
        if (!response.isSuccessful() || body.isBlank()) {
          boolean config = java.util.Set.of(401, 403, 404).contains(response.code());
          if (telemetry != null && config)
            telemetry.incrementCurrent("rerankConfigurationErrors", 1);
          log.warn(
              "rerank_http_fallback status={} configurationError={} docs={}",
              response.code(),
              config,
              documents.size());
          return Map.of();
        }
        var scores = parseScores(body, documents.size());
        failed = scores.size() != documents.size();
        return failed ? Map.of() : scores;
      }
    } catch (IOException e) {
      AgentExecutionBudget.propagateCancellation(e);
      log.warn(
          "rerank_io_fallback docs={} reason={}", documents.size(), e.getClass().getSimpleName());
      return Map.of();
    } catch (RuntimeException e) {
      AgentExecutionBudget.propagateCancellation(e);
      log.warn(
          "rerank_runtime_fallback docs={} reason={}",
          documents.size(),
          e.getClass().getSimpleName());
      return Map.of();
    } finally {
      try {
        if (telemetry != null)
          telemetry.incrementCurrent(failed ? "rerankFallbacks" : "rerankSuccesses", 1);
        gateway.finish(probe, failed);
      } catch (com.example.server.service.InferenceBlocked blocked) {
        log.warn("rerank_circuit_open fallback=rrf");
      } finally {
        permits.release();
      }
    }
  }

  private Map<Integer, Double> parseScores(String body, int documentCount) {
    JSONObject json = JSON.parseObject(body);
    if (json == null) return Map.of();
    BailianUsage.record(telemetry, "rerank", model, json.getJSONObject("usage"));
    JSONObject output = standard ? json : json.getJSONObject("output");
    JSONArray results = output == null ? null : output.getJSONArray("results");
    if (results == null || results.isEmpty()) return Map.of();
    Map<Integer, Double> scores = new LinkedHashMap<>();
    for (int i = 0; i < results.size(); i++) {
      JSONObject item = results.getJSONObject(i);
      if (item == null) continue;
      Integer index = item.getInteger("index");
      Double rawScore = item.getDouble("relevance_score");
      if (index == null || rawScore == null || index < 0 || index >= documentCount) continue;
      if (Double.isNaN(rawScore) || Double.isInfinite(rawScore)) continue;
      scores.put(index, Math.clamp(rawScore, 0.0, 1.0));
    }
    return scores;
  }
}
