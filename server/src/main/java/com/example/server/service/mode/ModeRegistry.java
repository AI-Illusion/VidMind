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

    // 图文精讲(LEARNING):文档优先架构——自适应视频题材(课程/影视/访谈/实操),
    // 主体为完整图文笔记,不强求重复大纲/看点模块;教学/实操类在文档底部按需附加 pitfalls 与 quiz。
    register(
        new ModeProfile(
            AnalysisMode.LEARNING,
            "图文精讲",
            "按全片内容自动判断视频题材(TUTORIAL/NARRATIVE/CONVERSATION/PRACTICAL)，按真实话题切换自然切分章节："
                + "课程/教程/技术科普类围绕直觉动机、核心原理、关键步骤与易混对比展开；"
                + "影视解说/纪录片/访谈/评测类围绕背景设定、剧情或观点脉络、名场面细节与核心看点展开。",
            "请以真实专栏图文笔记的水准撰写连贯易读的正文：善用自然段落、要点列表，并在出现架构图/PPT/板书/代码或关键名场面时独占一行插入 [[frame:MM:SS|画面说明]] 嵌入真实关键帧截图，仅在关键转折处轻度附 [MM:SS] 时间戳；"
                + "课程/技术类可按需使用对比表格、代码块与 LaTeX 公式（$...$/$$...$$）；"
                + "影视/纪录片/访谈类严禁硬凑公式或考题；"
                + "无需在文末重复罗列大纲、核心看点或泛泛建议，教学/实操类仅在文末按需附高频易错点与自测题。",
            "优先核验正文高风险数字/术语/时间戳与底层证据锚点一致性，不因教学或叙事性语言润色苛责。",
            List.of()));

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
