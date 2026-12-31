package com.example.server.service;

import com.example.server.dto.TaskStage;

/** The gateway has stopped accepting work. Retrying the batch would multiply the load. */
public final class InferenceBlocked extends RuntimeException {
  private final TaskStage stage;

  public InferenceBlocked(TaskStage stage) {
    super(message(stage));
    this.stage = stage;
  }

  public TaskStage stage() {
    return stage;
  }

  public static String message(TaskStage stage) {
    if (stage == null) return null;
    return switch (stage) {
      case MODEL_MEMORY -> "系统可用内存或提交额度不足，已停止推理。释放内存后再试。";
      case MODEL_GPU -> "显存不足或 CUDA 异常，已停止推理。请检查显卡和本地模型网关后再试。";
      case MODEL_QUOTA -> "模型余额或额度不足，或账号暂时受限，已停止自动重试。请检查服务商账号状态。";
      case MODEL_AUTH -> "模型认证失败或无访问权限。请检查网关登录状态、API 密钥和模型权限后重试。";
      case MODEL_UNAVAILABLE -> "模型服务不可用，已停止自动重试。请检查模型网关、模型名称、额度和网络。";
      default -> null;
    };
  }

  // A request-rate 429 can recover after backoff. An account-level block cannot.
  public static TaskStage providerBlock(int status, String body) {
    if (status == 401 || status == 403) return TaskStage.MODEL_AUTH;
    if (status == 402) return TaskStage.MODEL_QUOTA;
    if (status != 429 || body == null) return null;
    try {
      var json = com.alibaba.fastjson2.JSON.parseObject(body);
      var error = json == null ? null : json.getJSONObject("error");
      if (error != null
          && ("insufficient_quota".equals(error.getString("code"))
              || "insufficient_quota".equals(error.getString("type"))))
        return TaskStage.MODEL_QUOTA;
    } catch (RuntimeException malformed) {
      // A plain-text throttle message is still retryable.
    }
    return null;
  }

  public static void check(okhttp3.Response response) {
    String reason = response.header("X-VidMind-Circuit");
    if (response.code() != 503 || reason == null) return;
    throw new InferenceBlocked(
        switch (reason) {
          case "cuda", "vram" -> TaskStage.MODEL_GPU;
          case "memory" -> TaskStage.MODEL_MEMORY;
          default -> TaskStage.MODEL_UNAVAILABLE;
        });
  }

  public static InferenceBlocked find(Throwable error) {
    for (int i = 0; i < 16 && error != null; i++, error = error.getCause()) {
      if (error instanceof InferenceBlocked blocked) return blocked;
    }
    return null;
  }
}
