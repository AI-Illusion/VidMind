package com.example.server.utils;

import com.alibaba.fastjson2.JSON;
import com.alibaba.fastjson2.JSONArray;
import com.alibaba.fastjson2.JSONObject;
import com.example.server.service.AgentExecutionBudget;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Semaphore;
import java.util.concurrent.ThreadLocalRandom;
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

@Component
public class EmbeddingUtils {

  private static final Logger log = LoggerFactory.getLogger(EmbeddingUtils.class);
  private static final int MAX_ATTEMPTS = 4;
  private static final int DEFAULT_MAX_CONCURRENCY = 4;
  private static final long DEFAULT_BASE_RETRY_DELAY_MS = 500L;
  private static final long MAX_RETRY_WAIT_MS = 15_000L;
  private static final long MAX_RETRY_AFTER_MS = 60_000L;
  private static final MediaType JSON_MEDIA_TYPE =
      MediaType.parse("application/json; charset=utf-8");

  private final com.example.server.service.AgentTelemetry telemetry;
  private final String apiKey;
  private final String baseUrl;
  private final String model;
  private final Semaphore permits;
  private final long baseRetryDelayMs;

  private final OkHttpClient client = buildClient();

  private static OkHttpClient buildClient() {
    okhttp3.Dispatcher dispatcher = new okhttp3.Dispatcher();
    dispatcher.setMaxRequests(64);
    dispatcher.setMaxRequestsPerHost(16);
    return new OkHttpClient.Builder()
        .dispatcher(dispatcher)
        .connectTimeout(30, TimeUnit.SECONDS)
        .readTimeout(120, TimeUnit.SECONDS)
        .retryOnConnectionFailure(true)
        .build();
  }

  public EmbeddingUtils(String apiKey, String baseUrl, String model) {
    this(apiKey, baseUrl, model, DEFAULT_MAX_CONCURRENCY, DEFAULT_BASE_RETRY_DELAY_MS);
  }

  @Autowired
  public EmbeddingUtils(
      @Value("${ai.embedding.api-key}") String apiKey,
      @Value("${ai.embedding.base-url}") String baseUrl,
      @Value("${ai.embedding.model:text-embedding-v4}") String model,
      @Value("${ai.embedding.concurrency:4}") int maxConcurrency,
      com.example.server.service.AgentTelemetry telemetry) {
    this(apiKey, baseUrl, model, maxConcurrency, DEFAULT_BASE_RETRY_DELAY_MS, telemetry);
  }

  EmbeddingUtils(
      String apiKey, String baseUrl, String model, int maxConcurrency, long baseRetryDelayMs) {
    this(apiKey, baseUrl, model, maxConcurrency, baseRetryDelayMs, null);
  }

  private EmbeddingUtils(
      String apiKey,
      String baseUrl,
      String model,
      int maxConcurrency,
      long baseRetryDelayMs,
      com.example.server.service.AgentTelemetry telemetry) {
    this.telemetry = telemetry;
    this.apiKey = apiKey;
    this.baseUrl = baseUrl.replaceAll("/+$", "");
    this.model = model;
    this.permits = new Semaphore(Math.max(1, maxConcurrency), true);
    this.baseRetryDelayMs = Math.max(0L, baseRetryDelayMs);
  }

  public List<Double> embed(String text) {
    if (text == null || text.isBlank()) return List.of();
    JSONObject requestJson = new JSONObject();
    requestJson.put("model", model);
    requestJson.put("input", text);
    Request request =
        new Request.Builder()
            .url(baseUrl + "/embeddings")
            .addHeader("Authorization", "Bearer " + apiKey)
            .post(RequestBody.create(requestJson.toString(), JSON_MEDIA_TYPE))
            .build();

    Exception lastError = null;
    for (int attempt = 0; attempt < MAX_ATTEMPTS; attempt++) {
      try {
        AgentExecutionBudget.check("向量化");
        if (telemetry != null) telemetry.checkTotalLimit();
        return executeWithPermit(request);
      } catch (IOException e) {
        lastError = e;
        log.warn("embedding_attempt_failed attempt={} reason={}", attempt + 1, e.getMessage());
        if (attempt < MAX_ATTEMPTS - 1) waitBeforeRetry(attempt, e);
      } catch (RuntimeException e) {
        AgentExecutionBudget.propagateCancellation(e);
        if (e instanceof IllegalArgumentException) throw e;
        throw new IllegalStateException("Embedding 生成失败", e);
      }
    }
    throw new IllegalStateException("Embedding 生成失败", lastError);
  }

  private List<Double> executeWithPermit(Request request) throws IOException {
    long waitMs = Math.min(120_000L, AgentExecutionBudget.remainingMillis());
    boolean acquired;
    try {
      acquired = permits.tryAcquire(Math.max(1L, waitMs), TimeUnit.MILLISECONDS);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException("Embedding 等待并发槽位被中断", e);
    }
    if (!acquired) {
      AgentExecutionBudget.check("向量化并发等待");
      throw new IOException("Embedding 并发等待超时");
    }
    try {
      var call = client.newCall(request);
      long timeoutMs = Math.min(120_000L, AgentExecutionBudget.remainingMillis());
      call.timeout().timeout(Math.max(1L, timeoutMs), TimeUnit.MILLISECONDS);
      try (Response response = call.execute()) {
        String body = response.body() == null ? "" : response.body().string();
        if (!response.isSuccessful()) {
          if (response.code() == 429 || response.code() >= 500) {
            throw new RetryableEmbeddingException(response.code(), response.header("Retry-After"));
          }
          throw new IllegalArgumentException("Embedding API rejected: " + response.code());
        }
        if (body.isBlank()) throw new IllegalStateException("Embedding response body is empty");
        JSONObject json = JSON.parseObject(body);
        if (json != null)
          BailianUsage.record(telemetry, "embedding", model, json.getJSONObject("usage"));
        JSONArray data = json == null ? null : json.getJSONArray("data");
        if (data == null || data.isEmpty())
          throw new IllegalStateException("Embedding data is empty");
        JSONArray values = data.getJSONObject(0).getJSONArray("embedding");
        if (values == null || values.isEmpty())
          throw new IllegalStateException("Embedding vector is empty");
        List<Double> embedding = new ArrayList<>(values.size());
        for (Object value : values) {
          embedding.add(((Number) value).doubleValue());
        }
        return embedding;
      }
    } finally {
      permits.release();
    }
  }

  private void waitBeforeRetry(int attempt, IOException error) {
    long requested =
        error instanceof RetryableEmbeddingException r
            ? GatewayAvailability.retryAfterMillis(r.retryAfter)
            : 0L;
    if (requested > MAX_RETRY_AFTER_MS) {
      throw new IllegalStateException("Embedding 服务要求稍后重试", error);
    }
    long backoff =
        baseRetryDelayMs <= 0L
            ? 0L
            : Math.min(MAX_RETRY_WAIT_MS, baseRetryDelayMs << Math.min(attempt, 4));
    long jitter =
        baseRetryDelayMs <= 0L
            ? 0L
            : ThreadLocalRandom.current().nextLong(Math.max(1L, baseRetryDelayMs / 2));
    long waitMs = Math.max(requested, backoff + jitter);
    if (waitMs <= 0L) return;
    if (AgentExecutionBudget.remainingMillis() <= waitMs) {
      throw new AgentExecutionBudget.DeadlineExceededException("Embedding 重试超出任务时间预算");
    }
    try {
      Thread.sleep(waitMs);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException("Embedding retry interrupted", e);
    }
  }

  private static class RetryableEmbeddingException extends IOException {
    private final String retryAfter;

    private RetryableEmbeddingException(int code, String retryAfter) {
      super("Embedding transient HTTP " + code);
      this.retryAfter = retryAfter;
    }
  }
}
