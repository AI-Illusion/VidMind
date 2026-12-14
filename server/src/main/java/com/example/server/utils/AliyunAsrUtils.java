package com.example.server.utils;

import com.alibaba.fastjson2.JSON;
import com.alibaba.fastjson2.JSONArray;
import com.alibaba.fastjson2.JSONObject;
import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.util.Base64;
import java.util.Locale;
import java.util.concurrent.TimeUnit;
import okhttp3.MediaType;
import okhttp3.MultipartBody;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.RequestBody;
import okhttp3.Response;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

@Component
public class AliyunAsrUtils {

  private static final Logger log = LoggerFactory.getLogger(AliyunAsrUtils.class);
  private static final int MAX_ATTEMPTS = 3;

  private final String apiKey;
  private final String transcriptionUrl;
  private final String model;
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

  public AliyunAsrUtils(
      @Value("${ai.asr.api-key}") String apiKey,
      @Value("${ai.asr.url}") String transcriptionUrl,
      @Value("${ai.asr.model}") String model) {
    this.apiKey = apiKey;
    this.transcriptionUrl = transcriptionUrl;
    this.model = model;
  }

  public String audioToText(String filePath) {
    File file = new File(filePath);
    // 这里的音频是本流水线上一步用 ffmpeg 切出来的，缺失属于「意外状态」而非「调用方参数错误」，
    // 重跑流水线可以重新生成，因此用 IllegalStateException 保持它可重试，
    // 不要和下面表示「请求本身不合法、重试无意义」的 IllegalArgumentException 混用。
    if (!file.isFile()) throw new IllegalStateException("ASR audio file does not exist");

    Exception lastError = null;
    long budgetMs =
        Math.min(
            TimeUnit.MINUTES.toMillis(4),
            com.example.server.service.AgentExecutionBudget.remainingMillis());
    long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(Math.max(1L, budgetMs));
    for (int attempt = 0; attempt < MAX_ATTEMPTS; attempt++) {
      try {
        if (Thread.currentThread().isInterrupted() || System.nanoTime() >= deadline)
          throw new IllegalStateException("ASR 已中断或超时");
        String text = execute(file, deadline);
        if (isChatCompletionsEndpoint()) {
          return text == null ? "" : text.trim();
        }
        if (text == null || text.isBlank()) throw new IllegalStateException("ASR 返回空文本");
        return text.trim();
      } catch (IOException e) {
        lastError = e;
        log.warn("asr_attempt_failed attempt={} file={}", attempt + 1, file.getName(), e);
        if (attempt < MAX_ATTEMPTS - 1) waitBeforeRetry(attempt, deadline);
      }
    }
    throw new IllegalStateException("ASR 调用失败，已达到最大重试次数", lastError);
  }

  private String execute(File file, long deadline) throws IOException {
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
    var result = new java.util.concurrent.CompletableFuture<String>();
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

  private String readResponse(Response response) throws IOException {

    String body = response.body() == null ? "" : response.body().string();
    if (response.isSuccessful()) {
      JSONObject json = JSON.parseObject(body);
      if (isChatCompletionsEndpoint()) {
        return extractChatContent(json);
      }
      return json.getString("text");
    }
    if (response.code() == 429 || response.code() >= 500) {
      throw new RetryableAsrException("ASR transient HTTP " + response.code());
    }
    // 非 429/5xx 的失败源于请求本身（参数、鉴权、音频格式不支持），重投多少次都不会变好。
    // 用 IllegalArgumentException 让上层能识别为「不可重试」，避免整条流水线空转重试。
    throw new IllegalArgumentException("ASR request rejected with HTTP " + response.code());
  }

  private String extractChatContent(JSONObject json) {
    if (json == null) return "";
    JSONArray choices = json.getJSONArray("choices");
    if (choices == null || choices.isEmpty()) {
      JSONObject output = json.getJSONObject("output");
      choices = output == null ? null : output.getJSONArray("choices");
    }
    if (choices == null || choices.isEmpty()) return "";
    JSONObject message = choices.getJSONObject(0).getJSONObject("message");
    if (message == null) return "";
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
    return "";
  }

  private void waitBeforeRetry(int attempt, long deadline) {
    if (deadline - System.nanoTime() <= TimeUnit.MILLISECONDS.toNanos(1000L << attempt))
      throw new IllegalStateException("ASR 重试超时");
    try {
      Thread.sleep(1_000L << attempt);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException("ASR retry interrupted", e);
    }
  }

  private static class RetryableAsrException extends IOException {
    private RetryableAsrException(String message) {
      super(message);
    }
  }
}
