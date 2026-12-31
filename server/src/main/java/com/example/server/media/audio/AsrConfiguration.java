package com.example.server.media.audio;

import com.example.server.service.AgentExecutionBudget;
import com.example.server.service.AgentTelemetry;
import com.example.server.service.InferenceBlocked;
import com.example.server.utils.AsrClient;
import java.util.Locale;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration(proxyBeanMethods = false)
public class AsrConfiguration {
  // Keep existing local-only checkpoints readable. A change in cloud provider starts a separate
  // cache.
  @Bean
  String speechCacheScope(
      @Value("${ai.asr.cache-id}") String cacheId,
      @Value("${ai.asr.mode}") String mode,
      @Value("${ai.asr.cloud.url}") String url,
      @Value("${ai.asr.cloud.model}") String model,
      @Value("${ai.asr.cloud.api-key}") String key) {
    if ("local".equalsIgnoreCase(mode) || url.isBlank() || model.isBlank() || key.isBlank())
      return cacheId;
    return String.join("|", cacheId, mode, url, model);
  }

  @Bean
  SpeechModel speechModel(
      @Value("${ai.asr.mode}") String mode,
      @Value("${ai.asr.url}") String localUrl,
      @Value("${ai.asr.api-key}") String localKey,
      @Value("${ai.asr.model}") String localModel,
      @Value("${ai.asr.cloud.url}") String url,
      @Value("${ai.asr.cloud.api-key}") String key,
      @Value("${ai.asr.cloud.model}") String model,
      @Value("${ai.asr.concurrency}") int concurrency,
      AgentTelemetry telemetry) {
    var local = new AsrClient(localKey, localUrl, localModel, concurrency, telemetry);
    if ("local".equalsIgnoreCase(mode.trim())) return local;
    var cloud =
        url.isBlank() || key.isBlank() || model.isBlank()
            ? null
            : new AsrClient(key.trim(), url.trim(), model.trim(), concurrency, telemetry);
    return switch (mode.trim().toLowerCase(Locale.ROOT)) {
      case "auto" -> cloud == null ? local : fallback(cloud::transcribeOnce, local, telemetry);
      case "cloud" -> {
        if (cloud == null)
          throw new IllegalArgumentException(
              "cloud 模式需要 ASR_CLOUD_URL、ASR_CLOUD_API_KEY 和 ASR_CLOUD_MODEL");
        yield cloud;
      }
      default -> throw new IllegalArgumentException("ASR_MODE 应为 auto、local 或 cloud");
    };
  }

  static SpeechModel fallback(SpeechModel cloud, SpeechModel local, AgentTelemetry telemetry) {
    // One short cooldown shared by the concurrent segments. Never retry completed audio.
    var retryAt = new AtomicLong(Long.MIN_VALUE);
    return path -> {
      AgentExecutionBudget.check("ASR");
      if (System.nanoTime() >= retryAt.get()) {
        try {
          return cloud.transcribe(path);
        } catch (RuntimeException failure) {
          if (!(failure instanceof InferenceBlocked))
            AgentExecutionBudget.propagateCancellation(failure);
          retryAt.set(System.nanoTime() + TimeUnit.SECONDS.toNanos(60));
          LoggerFactory.getLogger(AsrConfiguration.class)
              .warn("cloud_asr_fallback reason={}", failure.getClass().getSimpleName());
        }
      }
      if (Thread.currentThread().isInterrupted())
        throw new java.util.concurrent.CancellationException();
      AgentExecutionBudget.check("本地 ASR");
      telemetry.incrementCurrent("asrLocalFallbacks", 1);
      return local.transcribe(path);
    };
  }
}
