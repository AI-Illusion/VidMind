package com.example.server.config;

import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;

/** A URL override must never silently forward another provider's default bearer token. */
@Component
public class ModelEndpointGuard {
  public ModelEndpointGuard(Environment env) {
    check(env, "LLM_BASE_URL", "LLM_API_KEY", env.getProperty("ai.deepseek.base-url"));
    check(env, "EMBEDDING_BASE_URL", "EMBEDDING_API_KEY", env.getProperty("ai.bailian.base-url"));
    check(
        env,
        "RERANK_URL",
        "RERANK_API_KEY",
        "https://dashscope.aliyuncs.com/api/v1/services/rerank/text-rerank/text-rerank");
    check(env, "VISION_URL", "VISION_API_KEY", null);
  }

  private static void check(Environment env, String url, String key, String defaultUrl) {
    String value = env.getProperty(url, "").trim();
    if (!value.isEmpty() && !value.equals(defaultUrl) && env.getProperty(key, "").isBlank())
      throw new IllegalArgumentException("自定义 " + url + " 需要同时配置 " + key);
  }
}
