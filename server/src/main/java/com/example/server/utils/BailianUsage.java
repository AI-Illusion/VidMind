package com.example.server.utils;

import com.alibaba.fastjson2.JSONObject;
import com.example.server.service.AgentTelemetry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Beijing pay-as-you-go list price. Keep media and retrieval outside the agent generation budget.
 */
final class BailianUsage {
  private static final Logger log = LoggerFactory.getLogger(BailianUsage.class);

  private BailianUsage() {}

  static void record(AgentTelemetry telemetry, String task, String model, JSONObject usage) {
    boolean inputOnly = "rerank".equals(task) || "embedding".equals(task);
    if (usage == null) usage = new JSONObject();
    String key = inputOnly && usage.containsKey("total_tokens") ? "total_tokens" : "prompt_tokens";
    if (!(usage.get(key) instanceof Number input)
        || (!inputOnly && !(usage.get("completion_tokens") instanceof Number))
        || input.longValue() < 0
        || usage.getLongValue("completion_tokens") < 0) {
      if (telemetry != null) telemetry.incrementCurrent("missingUsageCalls", 1);
      return;
    }
    long in = input.longValue();
    long out = inputOnly ? 0 : usage.getLongValue("completion_tokens");
    long nanoYuan = estimateNanoYuan(model, in, out);
    log.info(
        "auxiliary_usage task={} model={} inputTokens={} outputTokens={} estimatedCny={}",
        task,
        model,
        in,
        out,
        nanoYuan < 0 ? null : nanoYuan / 1_000_000_000D);
    if (telemetry == null) return;
    telemetry.incrementCurrent(task + "InputTokens", in);
    telemetry.incrementCurrent(task + "OutputTokens", out);
    telemetry.incrementCurrent("auxiliaryTokens", in + out);
    if (nanoYuan >= 0) {
      telemetry.incrementCurrent(task + "EstimatedNanoCny", nanoYuan);
      telemetry.incrementCurrent("auxiliaryNanoCny", nanoYuan);
    } else telemetry.incrementCurrent("unpricedCalls", 1);
  }

  static long estimateNanoYuan(String model, long input, long output) {
    if ("qwen3.7-text-rerank".equals(model)) return input * 500;
    if (!"qwen3.7-flash".equals(model)) return -1;
    long rate = input <= 32768 ? 200 : input <= 262144 ? 600 : 1200;
    return (input + 4 * output) * rate;
  }
}
