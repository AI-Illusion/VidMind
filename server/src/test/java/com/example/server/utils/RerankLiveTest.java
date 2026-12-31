package com.example.server.utils;

import static org.junit.jupiter.api.Assertions.*;

import java.util.List;
import org.junit.jupiter.api.Test;

@org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable(
    named = "VIDMIND_LIVE_RERANK",
    matches = "true")
class RerankLiveTest {
  @Test
  void sortsSyntheticExamples() {
    var client =
        new RerankerUtils(
            "https://dashscope.aliyuncs.com/api/v1/services/rerank/text-rerank/text-rerank",
            System.getenv("DASHSCOPE_API_KEY"),
            "qwen3.7-text-rerank");
    var scores =
        client.rerank("如何让视频上传断点续传？", List.of("用黄油烘烤面包。", "记录已上传分片编号，重连后只传缺少的分片。", "操作系统调度线程。"));
    System.out.println("Synthetic ranking: " + scores);
    assertEquals(3, scores.size());
    assertTrue(scores.get(1) > scores.get(0) && scores.get(1) > scores.get(2));
  }
}
