package com.example.server.service;

import static com.example.server.service.ToolArguments.field;

import com.example.server.dto.AnalysisResult;
import com.fasterxml.jackson.databind.*;
import java.util.*;

/** Validate references against the original material before changing the draft. */
record SectionEditor(EvidenceIndex index) {
  private static final ObjectMapper JSON = new ObjectMapper();

  List<AnalysisResult.Evidence> citations(JsonNode args) {
    return citations(args, null);
  }

  private List<AnalysisResult.Evidence> citations(JsonNode args, String body) {
    JsonNode raw = args.path("citations");
    if (raw.isMissingNode() || raw.isNull() || raw.isTextual() && raw.asText().isBlank())
      return List.of();
    try {
      if (raw.isTextual()) {
        String text = raw.asText().strip();
        // Some providers repeat inline anchors as a CSV. They still have to be in the body
        // and resolve to actual units below. Never infer claims from the redundant list.
        if (body != null && text.matches("E\\d+-[SF]\\d+(?:\\h*[,，]\\h*E\\d+-[SF]\\d+)*"))
          raw = JSON.valueToTree(text.split("\\h*[,，]\\h*"));
        else raw = JSON.readTree(text);
      }
    } catch (java.io.IOException e) {
      throw new IllegalArgumentException("citations需要JSON数组");
    }
    if (!raw.isArray()) throw new IllegalArgumentException("citations需要JSON数组");
    var evidence = new LinkedHashSet<AnalysisResult.Evidence>();
    for (var item : raw) {
      // Some models also list the inline IDs. Only bindInline can recover their actual claims.
      if (item.isTextual()) {
        String id = item.textValue().strip();
        if (body == null || !body.contains("[" + id + "]"))
          throw new IllegalArgumentException("citations 需提供 id 和 claim，或在正文论点后标注精确编号并省略 citations");
        index.require(id);
        continue;
      }
      var id = field(item, "id", 32);
      var seg = index.segment(id.split("-", 2)[0]);
      String claim = field(item, "claim", 1000);
      if (id.contains("-")) {
        var unit = index.require(id);
        String source = item.path("source").asText("").strip();
        String quote = item.path("quote").asText("").strip();
        if (!source.isBlank() && !source.equals(unit.source())
            || !quote.isBlank() && !unit.text().contains(quote))
          throw new IllegalArgumentException(id + " 与所填来源或引文不一致，只需提交编号与claim");
        evidence.add(
            new AnalysisResult.Evidence(
                unit.at(), unit.source(), quote.isBlank() ? unit.text() : quote, claim, id));
        continue;
      }
      var source = field(item, "source", 3);
      var quote = field(item, "quote", 2000);
      boolean matched =
          ("ASR".equals(source) && EvidenceIndex.containsQuote(seg.transcript(), quote))
              || ("OCR".equals(source)
                  && seg.ocrTexts().stream().anyMatch(v -> EvidenceIndex.containsQuote(v, quote)));
      if (!matched) throw new IllegalArgumentException(id + "引文未在对应来源中找到，请 readEvidence 后逐字引用");
      evidence.add(
          new AnalysisResult.Evidence(
              index.locate(id, source, quote, seg.startMs()), source, quote, claim, id));
    }
    return List.copyOf(evidence);
  }

  AgentTools.Edit write(AgentNotebook book, JsonNode args) {
    return save(book, section(args), false);
  }

  AgentTools.Edit revise(AgentNotebook book, JsonNode args) {
    return save(book, section(args), true);
  }

  // A concrete inline anchor is sufficient. Always resolve it against the source, never
  // manufacture a quote or a timestamp from model text. Any supplied claims are validated first.
  private List<AnalysisResult.Evidence> bindInline(
      String body, List<AnalysisResult.Evidence> explicit) {
    var bound = new LinkedHashSet<>(explicit);
    var supplied = new HashSet<String>();
    explicit.forEach(e -> supplied.add(e.refId()));
    var links = EvidenceIndex.LINK.matcher(body);
    int end = 0;
    String claim = "";
    while (links.find()) {
      String id = links.group(1);
      String between = body.substring(end, links.start());
      end = links.end();
      if (!between.isBlank() || between.contains("\n"))
        claim = between.substring(between.lastIndexOf('\n') + 1).strip();
      if (!id.contains("-") || supplied.contains(id)) continue;
      var unit = index.require(id);
      if (claim.codePoints().noneMatch(Character::isLetterOrDigit) || claim.length() > 1000)
        throw new IllegalArgumentException("请在[" + id + "]前写明简短论点，或在citations提供claim");
      bound.add(new AnalysisResult.Evidence(unit.at(), unit.source(), unit.text(), claim, id));
    }
    return List.copyOf(bound);
  }

  private AgentNotebook.Block section(JsonNode args) {
    String body = field(args, "body", 64000);
    return new AgentNotebook.Block(
        field(args, "id", 48),
        field(args, "heading", 180),
        body,
        bindInline(body, citations(args, body)));
  }

  AgentTools.Edit patch(AgentNotebook book, JsonNode args) {
    var old = book.section(field(args, "id", 48));
    var before = field(args, "before", 32000);
    int start = old.body().indexOf(before);
    if (start < 0 || start != old.body().lastIndexOf(before))
      throw new IllegalArgumentException("原文未唯一匹配");
    if (!old.evidence().isEmpty() && !args.has("citations"))
      throw new IllegalArgumentException("请同时复核并提交本节citations");
    String body = old.body().replace(before, field(args, "after", 32000));
    return save(
        book, new AgentNotebook.Block(old.id(), old.heading(), body, citations(args)), true);
  }

  // Different sentences can share the same ASR window. Keep every claim, display one link.
  static String linkTimes(AgentNotebook.Block section) {
    var links = EvidenceIndex.LINK.matcher(section.body());
    var result = new StringBuilder();
    int end = -1;
    long previous = -1;
    while (links.find()) {
      long sec = EvidenceIndex.linkedTime(section, links.group(1)) / 1000;
      String time =
          sec >= 3600
              ? "[%02d:%02d:%02d]".formatted(sec / 3600, sec % 3600 / 60, sec % 60)
              : "[%02d:%02d]".formatted(sec / 60, sec % 60);
      links.appendReplacement(result, end == links.start() && previous == sec ? "" : time);
      previous = sec;
      end = links.end();
    }
    return links.appendTail(result).toString();
  }

  private AgentTools.Edit save(AgentNotebook book, AgentNotebook.Block section, boolean replace) {
    var linked =
        new AgentNotebook.Block(
            section.id(), section.heading(), linkTimes(section), section.evidence());
    return new AgentTools.Edit(
        book.edit(linked, replace), "已保存 " + linked.id() + " " + linked.heading(), true);
  }
}
