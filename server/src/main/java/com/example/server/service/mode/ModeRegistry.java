package com.example.server.service.mode;

import com.example.server.dto.AnalysisMode;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import org.springframework.stereotype.Component;

/**
 * 模式注册表:集中持有各 {@link AnalysisMode} 的 {@link ModeProfile}。
 *
 * <p>这是整套多模式能力的扩展点——新增一个业务模式,只需在 {@link AnalysisMode} 加枚举值、 在本类构造器里 {@code register(...)} 一份
 * Profile 即可,核心编排(Planner/Executor/Critic、 时序上下文、证据绑定、检查点)完全复用,不需要任何改动。
 *
 * <p>GENERAL 注册的是"空指令"Profile,确保未指定模式时行为与引入模式体系之前一致。
 */
@Component
public class ModeRegistry {

  private final Map<AnalysisMode, ModeProfile> profiles = new EnumMap<>(AnalysisMode.class);

  public ModeRegistry() {
    // 极速概览(GENERAL):高信息密度要点与关键时间线,不强求固定 sections,兼容历史/未指定 mode 的调用方
    register(
        new ModeProfile(
            AnalysisMode.GENERAL,
            "极速概览",
            "以高信息密度提炼视频核心重点、关键脉络与可执行要点（如会议待办、操作步骤或争议核验点），避免冗长铺陈。",
            "请把 guide 写成一份精炼高效的【极速概览】：先用 2 到 3 句话点明核心主旨，再以清晰要点列表和关键时间线（轻度附 [MM:SS]）提炼核心结论、关键步骤/待办或核验要点，无需写成冗长长文；仅在出现关键数据表或结论画面时附 1 到 2 张 [[frame:MM:SS|画面说明]] 截图即可。若无必要可省略 sections（返回空数组 []）。",
            "",
            List.of()));

    // 图文精讲(LEARNING):按视频内容类型自适应组织结构(学习教程 vs 影视/纪录片/访谈/评测)
    register(
        new ModeProfile(
            AnalysisMode.LEARNING,
            "图文精讲",
            "先根据 VideoContext（语音转写与画面 OCR）自动判断视频类型，再按对应结构拆解任务："
                + "课程/教程/技术科普类按直觉动机、核心原理、关键步骤与易混对比由浅入深拆解；"
                + "影视解说/纪录片/人物访谈/产品评测类按开篇引入、剧情或观点脉络、关键名场面/论点拆解与收束点评拆解；"
                + "切勿生搬硬套不适合当前视频类型的维度。",
            "请根据视频实际类型，把 guide 写成一份结构清晰、沉浸易读的【图文精讲】：先用精炼导读切入主题，再分章节（###，仅在关键章节或转折处轻度附 [MM:SS] 时间戳）系统展开，并在讲解架构图/PPT/板书/代码或关键名场面时用 [[frame:MM:SS|画面说明]] 嵌入真实视频截图；"
                + "若为学习教程/技术科普类，尽量使用对比表格、分步例题、代码块或 LaTeX 公式（$...$/$$...$$）讲透原理；"
                + "若为影视解说/纪录片/访谈/评测类，则侧重脉络梳理、细节解读与看点提炼，禁止硬凑无关公式。"
                + "同时在 sections 中按需产出速查模块："
                + "必须包含 key=outline（内容脉络大纲）和 key=keypoints（核心看点/重难点）；"
                + "仅当视频属于学习教程、知识科普或明确包含方法论/实操避坑内容时，才额外补充 key=quiz（自测题，每题附答案与简短解析）与 key=pitfalls（高频易错/避坑点）；"
                + "非学习类视频（如影视解说、纪录片、访谈）切勿硬凑 quiz 或 pitfalls，直接省略对应段落即可。",
            "额外检查：内容结构是否贴合视频实际类型、讲解是否连贯无跳步、是否未强行拼凑与视频无关的自测题或公式；不因 guide 的叙述性或教学化表达苛责，核验聚焦原子结论 conclusions 与其单条时间戳引文。",
            List.of("outline", "keypoints")));

    // 审查模式:强化 Critic 质疑
    register(
        new ModeProfile(
            AnalysisMode.REVIEW,
            "内容审查",
            "把目标拆成对每个主要论点的可验证审查项。",
            "在结论之外,额外产出以下产物段落:"
                + "key=fallacies 逻辑漏洞、key=exaggerations 夸大表述、"
                + "key=omissions 遗漏点、key=doubtful 存疑结论(附理由)。",
            "以更严格的门槛质疑:论据是否充分、有无偷换概念、结论是否被证据支持;" + "证据不足时必须判定不通过。",
            List.of("fallacies", "exaggerations", "omissions", "doubtful")));

    // 创作模式:强化时间戳爆点定位
    register(
        new ModeProfile(
            AnalysisMode.CREATION,
            "内容创作",
            "围绕'可发布资产'拆解:定位爆点、可切片段落与传播钩子。",
            "在结论之外,额外产出以下产物段落:"
                + "key=highlights 爆点片段(每条含起止时间戳)、key=titles 备选标题、"
                + "key=intro 简介文案、key=script 口播脚本要点。",
            "检查每个爆点是否有真实时间戳支撑、文案是否贴合视频实际内容,不得虚构。",
            List.of("highlights", "titles", "intro", "script")));

    // 启动自检:每个 AnalysisMode 都必须注册 Profile。否则该模式在写端(AgentLoop 用
    // of(mode).mode())会回退成 GENERAL 键,而读端(status/asyncAnalyze)仍用该模式键,
    // 造成"前端永远查不到结果、消费者反复重算"的致命键不对称。宁可启动即失败也不让它上线。
    for (AnalysisMode value : AnalysisMode.values()) {
      if (!profiles.containsKey(value)) {
        throw new IllegalStateException("AnalysisMode 未注册 ModeProfile: " + value);
      }
    }
  }

  private void register(ModeProfile profile) {
    profiles.put(profile.mode(), profile);
  }

  /** 取指定模式的 Profile;未注册时回退到 GENERAL,保证永远有可用配置。 */
  public ModeProfile of(AnalysisMode mode) {
    return profiles.getOrDefault(mode, profiles.get(AnalysisMode.GENERAL));
  }
}
