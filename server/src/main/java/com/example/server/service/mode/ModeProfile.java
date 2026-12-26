package com.example.server.service.mode;

import com.example.server.dto.AnalysisMode;
import java.util.List;

/** 目标、写作偏好与审阅重点按模式配置，三者供同一个 Agent 选择行动。 */
public record ModeProfile(
    AnalysisMode mode,
    String displayName,
    String focus,
    String writing,
    String review,
    List<String> requiredSectionKeys) {
  public ModeProfile {
    focus = focus == null ? "" : focus;
    writing = writing == null ? "" : writing;
    review = review == null ? "" : review;
    requiredSectionKeys =
        requiredSectionKeys == null ? List.of() : requiredSectionKeys.stream().distinct().toList();
  }
}
