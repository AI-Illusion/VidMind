package com.example.server.utils;

import com.alibaba.fastjson2.JSON;
import com.alibaba.fastjson2.JSONArray;
import com.alibaba.fastjson2.JSONObject;
import com.example.server.dto.TranscriptSegment;
import com.example.server.media.audio.SpeechModel;
import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.util.Base64;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.Semaphore;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import okhttp3.MediaType;
import okhttp3.MultipartBody;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.RequestBody;
import okhttp3.Response;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public class AsrClient implements SpeechModel {

  private static final Logger log = LoggerFactory.getLogger(AsrClient.class);
  private static final int MAX_ATTEMPTS = 5;
  private static final int DEFAULT_MAX_CONCURRENCY = 4;
  private static final long DEFAULT_BASE_RETRY_DELAY_MS = 1_000L;
  private static final long MAX_RETRY_WAIT_MS = 20_000L;
  private static final long MAX_RETRY_AFTER_MS = 60_000L;

  private final GatewayAvailability gateway = new GatewayAvailability();

  private final com.example.server.service.AgentTelemetry telemetry;

  private final String apiKey;
  private final String transcriptionUrl;
  private final String model;
  private final Semaphore permits;
  private final long baseRetryDelayMs;
  private final AtomicLong rateLimitUntilNanos = new AtomicLong();
  private final OkHttpClient client = buildClient();

  private static OkHttpClient buildClient() {
    okhttp3.Dispatcher dispatcher = new okhttp3.Dispatcher();
    dispatcher.setMaxRequests(64);
    dispatcher.setMaxRequestsPerHost(16);
    return new OkHttpClient.Builder()
        .dispatcher(dispatcher)
        .callTimeout(180, TimeUnit.SECONDS)
        .connectTimeout(30, TimeUnit.SECONDS)
        .readTimeout(3, TimeUnit.MINUTES)
        .writeTimeout(3, TimeUnit.MINUTES)
        .retryOnConnectionFailure(true)
        .build();
  }

  public AsrClient(String apiKey, String transcriptionUrl, String model) {
    this(apiKey, transcriptionUrl, model, DEFAULT_MAX_CONCURRENCY, DEFAULT_BASE_RETRY_DELAY_MS);
  }

  public AsrClient(
      String apiKey,
      String transcriptionUrl,
      String model,
      int maxConcurrency,
      com.example.server.service.AgentTelemetry telemetry) {
    this(apiKey, transcriptionUrl, model, maxConcurrency, DEFAULT_BASE_RETRY_DELAY_MS, telemetry);
  }

  AsrClient(
      String apiKey,
      String transcriptionUrl,
      String model,
      int maxConcurrency,
      long baseRetryDelayMs) {
    this(apiKey, transcriptionUrl, model, maxConcurrency, baseRetryDelayMs, null);
  }

  private AsrClient(
      String apiKey,
      String transcriptionUrl,
      String model,
      int maxConcurrency,
      long baseRetryDelayMs,
      com.example.server.service.AgentTelemetry telemetry) {
    this.telemetry = telemetry;
    this.apiKey = apiKey;
    this.transcriptionUrl = transcriptionUrl;
    this.model = model;
    this.permits = new Semaphore(Math.max(1, maxConcurrency), true);
    this.baseRetryDelayMs = Math.max(0L, baseRetryDelayMs);
  }

  public record Speech(String text, List<TranscriptSegment> segments) {
    public Speech {
      text = text == null ? "" : text.trim();
      segments = segments == null ? List.of() : List.copyOf(segments);
    }
  }

  @Override
  public Speech transcribe(String filePath) {
    return transcribe(filePath, MAX_ATTEMPTS);
  }

  public Speech transcribeOnce(String filePath) {
    return transcribe(filePath, 1);
  }

  private Speech transcribe(String filePath, int attempts) {
    File file = new File(filePath);
    // 这里的音频是本流水线上一步用 ffmpeg 切出来的，缺失属于「意外状态」而非「调用方参数错误」，
    // 重跑流水线可以重新生成，因此用 IllegalStateException 保持它可重试，
    // 不要和下面表示「请求本身不合法、重试无意义」的 IllegalArgumentException 混用。
    if (!file.isFile()) throw new IllegalStateException("ASR audio file does not exist");

    Exception lastError = null;
    long budgetMs =
        Math.min(
            attempts == 1 ? TimeUnit.SECONDS.toMillis(60) : TimeUnit.MINUTES.toMillis(4),
            com.example.server.service.AgentExecutionBudget.remainingMillis());
    long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(Math.max(1L, budgetMs));
    for (int attempt = 0; attempt < attempts; attempt++) {
      try {
        waitForRateLimitCooldown(deadline);
        if (Thread.currentThread().isInterrupted() || System.nanoTime() >= deadline)
          throw new IllegalStateException("ASR 已中断或超时");
        boolean probe = gateway.enter();
        boolean failed = false;
        Speech text;
        try {
          if (attempt > 0 && telemetry != null)
            telemetry.progress(telemetry.currentTraceId(), "asrRetries", 1);
          text = executeWithPermit(file, deadline);
        } catch (IOException error) {
          failed = !(error instanceof RetryableAsrException r && r.statusCode == 429);
          throw error;
        } finally {
          gateway.finish(probe, failed);
        }
        return text;
      } catch (IOException e) {
        lastError = e;
        if (e instanceof RetryableAsrException retryable && retryable.statusCode == 429) {
          recordRateLimitCooldown(attempt, retryable.retryAfter);
        }
        log.warn("asr_attempt_failed attempt={} file={}", attempt + 1, file.getName(), e);
        if (attempt < attempts - 1) waitBeforeRetry(attempt, e, deadline);
      }
    }
    throw new IllegalStateException("ASR 调用失败，已达到最大重试次数", lastError);
  }

  private Speech executeWithPermit(File file, long deadline) throws IOException {
    long remainingNanos = deadline - System.nanoTime();
    if (remainingNanos <= 0) throw new IllegalStateException("ASR 已超时");
    boolean acquired;
    try {
      acquired = permits.tryAcquire(remainingNanos, TimeUnit.NANOSECONDS);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException("ASR 等待并发槽位被中断", e);
    }
    if (!acquired) throw new IllegalStateException("ASR 等待并发槽位超时");
    try {
      return execute(file, deadline);
    } finally {
      permits.release();
    }
  }

  private Speech execute(File file, long deadline) throws IOException {
    RequestBody requestBody =
        isChatCompletionsEndpoint() ? buildChatAudioRequest(file) : buildMultipartRequest(file);
    Request request =
        new Request.Builder()
            .url(transcriptionUrl)
            .addHeader("Authorization", "Bearer " + apiKey)
            .post(requestBody)
            .build();

    var call = client.newCall(request);
    call.timeout().deadlineNanoTime(deadline);
    var result = new java.util.concurrent.CompletableFuture<Speech>();
    call.enqueue(
        new okhttp3.Callback() {
          @Override
          public void onFailure(okhttp3.Call ignored, IOException e) {
            result.completeExceptionally(e);
          }

          @Override
          public void onResponse(okhttp3.Call ignored, Response response) {
            try (response) {
              result.complete(readResponse(response));
            } catch (Exception e) {
              result.completeExceptionally(e);
            }
          }
        });
    try {
      return result.get(Math.max(1, deadline - System.nanoTime()), TimeUnit.NANOSECONDS);
    } catch (InterruptedException e) {
      call.cancel();
      Thread.currentThread().interrupt();
      throw new IllegalStateException("ASR 调用中断", e);
    } catch (java.util.concurrent.TimeoutException e) {
      call.cancel();
      throw new IllegalStateException("ASR 调用超时", e);
    } catch (java.util.concurrent.ExecutionException e) {
      if (e.getCause() instanceof IOException io) throw io;
      if (e.getCause() instanceof RuntimeException runtime) throw runtime;
      throw new IllegalStateException(e.getCause());
    }
  }

  private boolean isChatCompletionsEndpoint() {
    if (transcriptionUrl == null) return false;
    String normalized = transcriptionUrl.trim().replaceAll("/+$", "").toLowerCase(Locale.ROOT);
    return normalized.endsWith("/chat/completions");
  }

  private RequestBody buildMultipartRequest(File file) {
    return new MultipartBody.Builder()
        .setType(MultipartBody.FORM)
        .addFormDataPart(
            "file",
            file.getName(),
            RequestBody.create(file, MediaType.parse("application/octet-stream")))
        .addFormDataPart("model", model)
        .build();
  }

  private RequestBody buildChatAudioRequest(File file) throws IOException {
    String base64 = Base64.getEncoder().encodeToString(Files.readAllBytes(file.toPath()));
    JSONObject inputAudio = new JSONObject();
    inputAudio.put("data", "data:" + audioMimeType(file.getName()) + ";base64," + base64);

    JSONObject audioPart = new JSONObject();
    audioPart.put("type", "input_audio");
    audioPart.put("input_audio", inputAudio);

    JSONObject userMessage = new JSONObject();
    userMessage.put("role", "user");
    userMessage.put("content", new JSONArray(audioPart));

    JSONObject payload = new JSONObject();
    payload.put("model", model);
    payload.put("messages", new JSONArray(userMessage));
    payload.put("stream", false);

    return RequestBody.create(
        payload.toString(), MediaType.parse("application/json; charset=utf-8"));
  }

  private String audioMimeType(String filename) {
    String lower = filename == null ? "" : filename.toLowerCase(Locale.ROOT);
    if (lower.endsWith(".wav")) return "audio/wav";
    if (lower.endsWith(".m4a")) return "audio/mp4";
    if (lower.endsWith(".ogg") || lower.endsWith(".opus")) return "audio/ogg";
    if (lower.endsWith(".flac")) return "audio/flac";
    return "audio/mp3";
  }

  private Speech readResponse(Response response) throws IOException {

    com.example.server.service.InferenceBlocked.check(response);
    String body = response.body() == null ? "" : response.body().string();
    if (response.isSuccessful()) {
      JSONObject json = JSON.parseObject(body);
      String text = isChatCompletionsEndpoint() ? extractChatContent(json) : json.getString("text");
      if (text == null) throw new IOException("ASR missing transcript");
      var parts = json.getJSONArray("segments");
      if (parts == null || parts.isEmpty()) return new Speech(text, List.of());
      var segments = new java.util.ArrayList<TranscriptSegment>();
      long previous = 0;
      StringBuilder joined = new StringBuilder();
      for (int i = 0; i < parts.size(); i++) {
        var part = parts.getJSONObject(i);
        long start = time(part, "start"), end = time(part, "end");
        String content = part.getString("text");
        if (start < previous || end <= start || content == null || content.isBlank())
          throw new IOException("Invalid ASR time range");
        segments.add(new TranscriptSegment(start, end, content));
        joined.append(content);
        previous = end;
      }
      if (!joined.toString().replaceAll("\\s+", "").equals(text.replaceAll("\\s+", "")))
        throw new IOException("ASR segment text mismatch");
      return new Speech(text, segments);
    }
    if (response.code() == 429 || response.code() >= 500) {
      throw new RetryableAsrException(response.code(), response.header("Retry-After"));
    }
    // 非 429/5xx 的失败源于请求本身（参数、鉴权、音频格式不支持），重投多少次都不会变好。
    // 用 IllegalArgumentException 让上层能识别为「不可重试」，避免整条流水线空转重试。
    throw new IllegalArgumentException("ASR request rejected with HTTP " + response.code());
  }

  private static long time(JSONObject part, String name) {
    if (part.containsKey(name + "Ms")) return part.getLongValue(name + "Ms", -1);
    Double seconds = part.getDouble(name);
    if (seconds == null) return -1;
    return Double.isFinite(seconds) ? Math.round(seconds * 1000) : -1;
  }

  private String extractChatContent(JSONObject json) throws IOException {
    if (json == null) throw new IOException("ASR missing response");
    JSONArray choices = json.getJSONArray("choices");
    if (choices == null || choices.isEmpty()) {
      JSONObject output = json.getJSONObject("output");
      choices = output == null ? null : output.getJSONArray("choices");
    }
    if (choices == null || choices.isEmpty()) throw new IOException("ASR missing choices");
    JSONObject message = choices.getJSONObject(0).getJSONObject("message");
    if (message == null || message.get("content") == null)
      throw new IOException("ASR missing message content");
    Object content = message.get("content");
    if (content instanceof String text) return text;
    if (content instanceof JSONArray parts) {
      StringBuilder sb = new StringBuilder();
      for (int i = 0; i < parts.size(); i++) {
        JSONObject part = parts.getJSONObject(i);
        if (part != null) {
          String partText = part.getString("text");
          if (partText != null && !partText.isBlank()) {
            if (!sb.isEmpty()) sb.append('\n');
            sb.append(partText.trim());
          }
        }
      }
      return sb.toString();
    }
    throw new IOException("Invalid ASR response");
  }

  private void recordRateLimitCooldown(int attempt, String retryAfter) {
    long requested = GatewayAvailability.retryAfterMillis(retryAfter);
    long fallback =
        baseRetryDelayMs <= 0L
            ? 0L
            : Math.min(MAX_RETRY_WAIT_MS, baseRetryDelayMs << Math.min(attempt, 3));
    long cooldownMs = Math.min(MAX_RETRY_WAIT_MS, Math.max(requested, fallback));
    if (cooldownMs <= 0L) return;
    long until = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(cooldownMs);
    rateLimitUntilNanos.accumulateAndGet(until, Math::max);
  }

  private void waitForRateLimitCooldown(long deadline) {
    long now = System.nanoTime();
    long until = rateLimitUntilNanos.get();
    long waitNanos = until - now;
    if (waitNanos <= 0L) return;
    if (deadline - now <= waitNanos) throw new IllegalStateException("ASR 限流退避超时");
    long waitMs = TimeUnit.NANOSECONDS.toMillis(waitNanos);
    if (waitMs <= 0L) return;
    try {
      Thread.sleep(waitMs);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException("ASR cooldown interrupted", e);
    }
  }

  private void waitBeforeRetry(int attempt, IOException error, long deadline) {
    long requested =
        error instanceof RetryableAsrException r
            ? GatewayAvailability.retryAfterMillis(r.retryAfter)
            : 0L;
    if (requested > MAX_RETRY_AFTER_MS) {
      throw new IllegalStateException("ASR 服务要求稍后重试", error);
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
    if (deadline - System.nanoTime() <= TimeUnit.MILLISECONDS.toNanos(waitMs))
      throw new IllegalStateException("ASR 重试超时", error);
    try {
      Thread.sleep(waitMs);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException("ASR retry interrupted", e);
    }
  }

  private static class RetryableAsrException extends IOException {
    private final int statusCode;
    private final String retryAfter;

    private RetryableAsrException(int statusCode, String retryAfter) {
      super("ASR transient HTTP " + statusCode);
      this.statusCode = statusCode;
      this.retryAfter = retryAfter;
    }
  }
}
