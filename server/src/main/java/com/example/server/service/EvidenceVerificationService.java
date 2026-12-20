package com.example.server.service;

import com.example.server.dto.AnalysisResult;
import com.example.server.dto.VideoContext;
import java.util.Locale;
import org.springframework.stereotype.Service;

@Service
public class EvidenceVerificationService {

  public boolean timestampCovered(VideoContext context, AnalysisResult.Evidence evidence) {
    return context != null
        && evidence != null
        && context.segments().stream()
            .anyMatch(segment -> containsTimestamp(segment, evidence.timestampMs()));
  }

  public boolean supported(VideoContext context, AnalysisResult.Evidence evidence) {
    if (context == null || evidence == null || evidence.content().isBlank()) return false;
    String source = evidence.source().toUpperCase(Locale.ROOT);
    // Enforce the model-output contract, not a substring of an invented source.
    if (!source.equals("ASR") && !source.equals("OCR") && !source.equals("ASR+OCR")) return false;

    var segments = context.segments();
    for (int i = 0; i < segments.size(); i++) {
      var s = segments.get(i);
      if (!containsTimestamp(s, evidence.timestampMs())) continue;
      String text = evidence.content();
      boolean speech = matchesSpeech(text, segments, i);
      boolean visual = s.ocrTexts().stream().anyMatch(frame -> textMatches(text, frame));
      if (source.equals("ASR") && speech) return true;
      if (source.equals("OCR") && visual) return true;
      if (source.equals("ASR+OCR")) {
        if (speech && visual) return true;
        String[] quotes = text.split(" / ", 2);
        if (quotes.length == 2
            && matchesSpeech(quotes[0], segments, i)
            && s.ocrTexts().stream().anyMatch(frame -> textMatches(quotes[1], frame))) {
          return true;
        }
      }
    }
    return false;
  }

  private boolean matchesSpeech(
      String quote, java.util.List<VideoContext.VideoSegment> segments, int index) {
    var current = segments.get(index);
    if (textMatches(quote, current.transcript())) return true;
    // Allow quotes spanning a 60s hard-cut boundary with an immediately contiguous neighbor,
    // while still requiring the quote to actually touch the current segment.
    for (int neighborIdx = 0; neighborIdx < segments.size(); neighborIdx++) {
      if (neighborIdx == index) continue;
      var neighbor = segments.get(neighborIdx);
      if (neighbor.endMs() == current.startMs()
          && !neighbor.transcript().isBlank()
          && !current.transcript().isBlank()
          && textMatches(quote, neighbor.transcript() + "\n" + current.transcript())
          && !textMatches(quote, neighbor.transcript())) {
        return true;
      }
      if (current.endMs() == neighbor.startMs()
          && !current.transcript().isBlank()
          && !neighbor.transcript().isBlank()
          && textMatches(quote, current.transcript() + "\n" + neighbor.transcript())
          && !textMatches(quote, neighbor.transcript())) {
        return true;
      }
    }
    return false;
  }

  public boolean supportsClaim(
      VideoContext context, String claim, AnalysisResult.Evidence evidence) {
    var verdict = check(context, claim, evidence);
    return verdict == Verdict.DIRECT || verdict == Verdict.UNVERIFIED;
  }

  enum Verdict {
    MISSING,
    CONTRADICTED,
    UNVERIFIED,
    MODEL_REVIEWED,
    DIRECT
  }

  Verdict check(VideoContext context, String claim, AnalysisResult.Evidence evidence) {
    String c = normalize(claim);
    if (evidence == null
        || c.isEmpty()
        || !c.equals(normalize(evidence.claim()))
        || !supported(context, evidence)) return Verdict.MISSING;
    var quote = normalize(evidence.content());
    if (c.equals(quote))
      return clipped(context, evidence, c) ? Verdict.CONTRADICTED : Verdict.DIRECT;
    if (contradicts(c, quote)) return Verdict.CONTRADICTED;
    // A linked quotation is not proof of a paraphrase.
    return Verdict.UNVERIFIED;
  }

  // A literal substring can still omit the negation immediately before it.
  private boolean clipped(VideoContext context, AnalysisResult.Evidence e, String claim) {
    var segments = context.segments();
    String source = e.source().toUpperCase(Locale.ROOT);
    for (int i = 0; i < segments.size(); i++) {
      var s = segments.get(i);
      if (!containsTimestamp(s, e.timestampMs())) continue;
      var candidates = new java.util.ArrayList<String>();
      if (!source.equals("OCR")) {
        candidates.add(s.transcript());
        for (int j = 0; j < segments.size(); j++) {
          if (j == i) continue;
          var neighbor = segments.get(j);
          if (neighbor.endMs() == s.startMs()) {
            candidates.add(neighbor.transcript() + "\n" + s.transcript());
          } else if (s.endMs() == neighbor.startMs()) {
            candidates.add(s.transcript() + "\n" + neighbor.transcript());
          }
        }
      }
      if (!source.equals("ASR")) {
        candidates.addAll(s.ocrTexts());
      }
      boolean negated =
          candidates.stream()
              .map(this::normalize)
              .anyMatch(
                  t ->
                      t.contains("不" + claim)
                          || t.contains("未" + claim)
                          || t.contains("没有" + claim)
                          || t.contains("禁止" + claim));
      if (negated) return true;
    }
    return false;
  }

  private boolean containsTimestamp(VideoContext.VideoSegment segment, long timestampMs) {
    return timestampMs >= segment.startMs() && timestampMs < segment.endMs();
  }

  // Conservative contradiction guard. Textual matches alone cannot prove entailment.
  private static final java.util.regex.Pattern NUMBER =
      java.util.regex.Pattern.compile(
          "[+-]?\\d+(?:[.,]\\d+)*(?:%|[万亿]元?|元|倍|毫秒|秒|分钟|小时|年|个月|帧|gb|mb|hz|fps)?");
  private static final java.util.regex.Pattern CHINESE_NUMERAL =
      java.util.regex.Pattern.compile(
          "(?:(?<![一二两三四五六七八九十百千])[一二三四五六七八九十百千]{2,}|(?<![一二两三四五六七八九十百千])零|[一二三四五六七八九十](?![下起直般定切致些边样概向贯律味旁瞬旦经再])|两(?=[个份次层种倍行列维张步段条项]))");

  /** 提取并归一化文本中的阿拉伯数字与中文口语数字（供三级漏斗 Critic 复用同一套防误报规则）。 */
  java.util.List<String> extractNumbers(String text) {
    return numbers(text);
  }

  private java.util.List<String> numbers(String text) {
    String normalized = normalizeChineseNumerals(text);
    return NUMBER.matcher(normalized).results().map(java.util.regex.MatchResult::group).toList();
  }

  private String normalizeChineseNumerals(String text) {
    if (text == null || text.isEmpty()) return "";
    var matcher = CHINESE_NUMERAL.matcher(text);
    var sb = new StringBuilder();
    while (matcher.find()) {
      String token = matcher.group();
      long parsed = parseChineseNumber(token);
      matcher.appendReplacement(sb, parsed >= 0 ? Long.toString(parsed) : token);
    }
    matcher.appendTail(sb);
    return sb.toString();
  }

  private long parseChineseNumber(String token) {
    if (token == null || token.isEmpty()) return -1;
    if (token.equals("零")) return 0;
    if (token.equals("两")) return 2;
    long total = 0;
    long current = 0;
    for (int i = 0; i < token.length(); i++) {
      char ch = token.charAt(i);
      int digit = chineseDigit(ch);
      if (digit >= 0) {
        current = digit;
      } else {
        long unit =
            switch (ch) {
              case '十' -> 10;
              case '百' -> 100;
              case '千' -> 1000;
              default -> -1;
            };
        if (unit < 0) return -1;
        total += (current == 0 ? 1 : current) * unit;
        current = 0;
      }
    }
    return total + current;
  }

  private int chineseDigit(char ch) {
    return switch (ch) {
      case '零' -> 0;
      case '一' -> 1;
      case '二', '两' -> 2;
      case '三' -> 3;
      case '四' -> 4;
      case '五' -> 5;
      case '六' -> 6;
      case '七' -> 7;
      case '八' -> 8;
      case '九' -> 9;
      default -> -1;
    };
  }

  private boolean preservesOrder(java.util.List<String> expected, java.util.List<String> source) {
    int cursor = 0;
    for (String item : expected) {
      boolean matched = false;
      while (cursor < source.size()) {
        if (source.get(cursor++).equals(item)) {
          matched = true;
          break;
        }
      }
      if (!matched) return false;
    }
    return true;
  }

  private boolean contradicts(String claim, String quote) {
    var values = numbers(claim);
    var quoteValues = numbers(quote);
    if (!values.isEmpty() && !quoteValues.containsAll(values)) return true;
    var distinctValues = values.stream().distinct().toList();
    if (distinctValues.size() > 1 && !preservesOrder(distinctValues, quoteValues)) return true;
    if (claim.length() == quote.length()
        && java.util.Arrays.equals(
            claim.codePoints().sorted().toArray(), quote.codePoints().sorted().toArray()))
      return true;
    String polarity = "尚未|已经|并未|没有|未|已|不|没|无|禁止|允许|可能|一定|必须|可以|无需|需要";
    if (claim.replaceAll(polarity, "").equals(quote.replaceAll(polarity, ""))) return true;
    for (var pair : OPPOSITES) {
      int left = direction(pair, claim), right = direction(pair, quote);
      if (left * right < 0) return true;
    }
    return false;
  }

  private static int direction(java.util.regex.Pattern[] pair, String text) {
    return (pair[0].matcher(text).find() ? 1 : 0) - (pair[1].matcher(text).find() ? 1 : 0);
  }

  private static final java.util.List<java.util.regex.Pattern[]> OPPOSITES =
      java.util.stream.Stream.of(
              "增长|上涨|增加|提升|上升|提高|高于|放大|领先:减少|下降|降低|下跌|下滑|低于|缩小|落后",
              "延期|推迟:按期|提前",
              "关闭|暂停|取消:开启|开放|恢复|照常",
              "支持|赞成:反对",
              "盈利:亏损",
              "删除|移除:保留",
              "左侧:右侧",
              "免费:收费",
              "通过:拒绝",
              "成功:失败",
              "允许:禁止",
              "升序:降序")
          .map(
              s ->
                  java.util.Arrays.stream(s.split(":"))
                      .map(java.util.regex.Pattern::compile)
                      .toArray(java.util.regex.Pattern[]::new))
          .toList();

  private static final java.util.regex.Pattern ELLIPSIS =
      java.util.regex.Pattern.compile("(?:\\.{3,}|…+)");

  private boolean textMatches(String evidence, String candidate) {
    String normalizedEvidence = normalize(evidence);
    String normalizedCandidate = normalize(candidate);
    if (normalizedEvidence.isEmpty() || normalizedCandidate.isEmpty()) return false;
    if (!numbers(normalizedCandidate).containsAll(numbers(normalizedEvidence))) return false;
    if (normalizedCandidate.contains(normalizedEvidence)) return true;
    if (!ELLIPSIS.matcher(evidence).find()) return false;
    return matchesEllipsisParts(evidence, normalizedCandidate);
  }

  private boolean matchesEllipsisParts(String evidence, String normalizedCandidate) {
    var parts =
        java.util.Arrays.stream(ELLIPSIS.split(evidence))
            .map(this::normalize)
            .filter(part -> !part.isEmpty())
            .toList();
    if (parts.size() < 2) return false;
    int totalLen = 0;
    for (String part : parts) {
      if (part.length() < 2) return false;
      totalLen += part.length();
    }
    if (totalLen < 6) return false;
    int cursor = 0;
    for (String part : parts) {
      int idx = normalizedCandidate.indexOf(part, cursor);
      if (idx < 0) return false;
      cursor = idx + part.length();
    }
    return true;
  }

  private String normalize(String value) {
    return value == null
        ? ""
        : java.text.Normalizer.normalize(value, java.text.Normalizer.Form.NFKC)
            .toLowerCase(Locale.ROOT)
            .replace('−', '-')
            .replaceAll("[\\s，。！？、；：,!?;:]+", " ")
            .replace(" ", "");
  }

  Verdict assess(
      VideoContext context,
      String claim,
      AnalysisResult result,
      com.example.server.dto.AgentState.CriticResult critique) {
    String normalizedClaim = normalize(claim);
    var checks =
        critique == null
            ? java.util.List.<com.example.server.dto.AgentState.ClaimCheck>of()
            : critique.claimChecks().stream()
                .filter(v -> normalizedClaim.equals(normalize(v.claim())))
                .toList();
    Verdict best = Verdict.MISSING;
    for (var citation : result.evidence()) {
      Verdict local = check(context, claim, citation);
      if (local == Verdict.MISSING) continue;
      if (local == Verdict.CONTRADICTED) return local;
      if (local == Verdict.DIRECT) best = local;
      else if (best == Verdict.MISSING) best = Verdict.UNVERIFIED;
    }
    if (best == Verdict.MISSING || checks.isEmpty()) return best;
    if (checks.size() != 1) return Verdict.UNVERIFIED;
    var review = checks.getFirst();
    if (review.timestampMs() == null
        || review.rationale() == null
        || review.rationale().isBlank()
        || result.evidence().stream()
            .noneMatch(
                e -> e.timestampMs() == review.timestampMs() && supportsClaim(context, claim, e)))
      return Verdict.UNVERIFIED;
    if ("CONTRADICTED".equals(review.verdict())) return Verdict.CONTRADICTED;
    if (!"ENTAILED".equals(review.verdict())) return Verdict.UNVERIFIED;
    return best == Verdict.DIRECT ? best : Verdict.MODEL_REVIEWED;
  }
}
