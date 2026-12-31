package com.example.server.service;

import com.example.server.dto.AnalysisResult;
import java.util.*;

/** Structured state survives compaction. History references are scoped to this notebook. */
public record AgentNotebook(
    List<Block> blocks,
    Map<String, Task> tasks,
    List<String> findings,
    List<String> recent,
    int steps,
    String target,
    String session,
    String summary,
    boolean revised,
    String directions,
    String usageRun,
    long tokens,
    double cost,
    AgentReading reading) {
  public record Block(
      String id,
      String heading,
      String body,
      List<AnalysisResult.Evidence> evidence,
      List<String> parents) {
    public Block(String id, String heading, String body, List<AnalysisResult.Evidence> evidence) {
      this(id, heading, body, evidence, List.of());
    }

    public Block {
      evidence = List.copyOf(evidence);
      parents = parents == null ? List.of() : List.copyOf(parents);
    }

    Block under(List<String> path) {
      return new Block(id, heading, body, evidence, path);
    }
  }

  public enum Status {
    OPEN,
    DONE,
    UNRESOLVED,
    EXCLUDED
  }

  public record SourceRange(int first, int last) {
    public SourceRange {
      if (first < 1 || last < first) throw new IllegalArgumentException("章节证据范围无效");
    }

    boolean contains(AnalysisResult.Evidence evidence) {
      String anchor = evidence.refId().split("-", 2)[0];
      if (!anchor.matches("E[1-9]\\d{0,7}")) return false;
      int value = Integer.parseInt(anchor.substring(1));
      return value >= first && value <= last;
    }

    String label() {
      return first == last ? "E" + first : "E" + first + "–E" + last;
    }
  }

  public record Task(
      String id,
      String title,
      Status status,
      String reason,
      String focus,
      List<SourceRange> sources) {
    public Task(String id, String title, Status status, String reason) {
      this(id, title, status, reason, "", List.of());
    }

    public Task {
      focus = focus == null ? "" : focus;
      sources = sources == null ? List.of() : List.copyOf(sources);
    }

    Task complete(String name) {
      return new Task(id, name, Status.DONE, "", focus, sources);
    }
  }

  boolean planned() {
    return !tasks.isEmpty() && !tasks.values().iterator().next().sources().isEmpty();
  }

  AgentNotebook addChapter(String title, String focus, List<SourceRange> ranges) {
    if (tasks.size() >= NotePlanner.MAX_CHAPTERS || ranges.isEmpty())
      throw new IllegalArgumentException("大纲已满或缺少证据范围");
    if (tasks.values().stream().anyMatch(t -> NoteOutline.sameHeading(t.title(), title)))
      throw new IllegalArgumentException("大纲中已有此标题，请修订原章节");
    return update(new Task("ch" + (tasks.size() + 1), title, Status.OPEN, "", focus, ranges));
  }

  public AgentNotebook {
    blocks = List.copyOf(blocks);
    tasks = Collections.unmodifiableMap(new LinkedHashMap<>(tasks));
    findings = List.copyOf(findings);
    recent = List.copyOf(recent);
    if (reading == null) reading = AgentReading.empty();
  }

  static AgentNotebook empty() {
    return revision(List.of(), null);
  }

  static AgentNotebook revision(List<Block> blocks, String target) {
    return new AgentNotebook(
        blocks,
        Map.of(),
        List.of(),
        List.of(),
        0,
        target,
        UUID.randomUUID().toString(),
        "",
        false,
        "",
        "",
        0,
        0,
        AgentReading.empty());
  }

  Block section(String id) {
    return blocks.stream()
        .filter(b -> b.id.equals(id))
        .findFirst()
        .orElseThrow(() -> new IllegalArgumentException("章节不存在"));
  }

  AgentNotebook edit(Block block, boolean replace) {
    if (!block.id.matches("[a-zA-Z0-9_-]{1,48}")) throw new IllegalArgumentException("章节ID无效");
    if (target != null && (!replace || !target.equals(block.id)))
      throw new IllegalArgumentException("只允许修订指定章节");
    var next = new ArrayList<>(blocks);
    Map<String, Task> updated = tasks;
    if (planned()) {
      var task = tasks.get(block.id());
      if (task == null || (!replace && openTask().filter(task::equals).isEmpty()))
        throw new IllegalArgumentException("请使用当前大纲的章节 ID");
      String name = NotePlanner.heading(block.heading());
      if (tasks.values().stream()
          .anyMatch(t -> !t.id.equals(task.id) && NoteOutline.sameHeading(t.title, name)))
        throw new IllegalArgumentException("标题与其他章节重复");
      if (task.sources.stream().noneMatch(r -> block.evidence.stream().anyMatch(r::contains)))
        throw new IllegalArgumentException("正文必须引用本章范围内的真实证据，如论点[E1-S1]，请核对本章原文编号");
      for (var old : blocks)
        if (!old.id.equals(block.id) && old.body.strip().equals(block.body.strip()))
          throw new IllegalArgumentException("本节与已有正文重复，请围绕本章要点重写");
      updated = new LinkedHashMap<>(tasks);
      updated.put(task.id, task.complete(name));
    }
    if (replace) {
      Block original = section(block.id);
      next.set(next.indexOf(original), block.under(original.parents()));
    } else {
      if (blocks.stream().anyMatch(b -> b.id.equals(block.id)))
        throw new IllegalArgumentException("章节ID已存在，请局部修改或修订");
      for (var prior : blocks) {
        if (NoteOutline.sameHeading(prior.heading(), block.heading()))
          throw new IllegalArgumentException(
              "此标题已保存为 " + prior.id() + "。请继续未写主题，需改动请用原ID修订，不可换ID重写。");
      }
      next.add(block);
    }
    return new AgentNotebook(
        next,
        updated,
        findings,
        recent,
        steps,
        target,
        session,
        summary,
        revised || target != null,
        directions,
        usageRun,
        tokens,
        cost,
        reading);
  }

  Optional<Task> openTask() {
    var current = planned() ? null : tasks.get(reading.focus());
    if (current != null && current.status == Status.OPEN) return Optional.of(current);
    return tasks.values().stream().filter(t -> t.status == Status.OPEN).findFirst();
  }

  AgentNotebook update(Task task) {
    if (planned() && (task.sources().isEmpty() || tasks.containsKey(task.id())))
      throw new IllegalArgumentException("大纲进度由正文自动更新");
    var current = tasks.get(task.id);
    if (current == null) {
      for (var existing : tasks.values())
        if (existing.title.equals(task.title))
          throw new IllegalArgumentException("此主题已有任务 " + existing.id + "，请复用原ID");
    } else {
      // Status is monotonic within a notebook. Replaying a call must not change its focus or notes.
      if (current.status == task.status) return this;
      if (current.status != Status.OPEN) {
        if (task.status != Status.DONE) return this;
        if (task.reason.isBlank()) throw new IllegalArgumentException("请说明已解决原缺口的依据");
      }
      task = new Task(current.id, current.title, task.status, task.reason);
    }
    if ((task.status == Status.EXCLUDED || task.status == Status.UNRESOLVED)
        && task.reason.isBlank()) throw new IllegalArgumentException("需解释排除或尚无法核实的原因");
    var next = new LinkedHashMap<>(tasks);
    next.put(task.id, task);
    return new AgentNotebook(
        blocks,
        next,
        findings,
        recent,
        steps,
        target,
        session,
        summary,
        revised,
        directions,
        usageRun,
        tokens,
        cost,
        reading);
  }

  AgentNotebook remember(String note) {
    var next = new LinkedHashSet<>(findings);
    next.add(note);
    return new AgentNotebook(
        blocks,
        tasks,
        List.copyOf(next),
        recent,
        steps,
        target,
        session,
        summary,
        revised,
        directions,
        usageRun,
        tokens,
        cost,
        reading);
  }

  AgentNotebook arranged(List<Block> content) {
    return new AgentNotebook(
        content,
        tasks,
        findings,
        recent,
        steps,
        target,
        session,
        summary,
        revised,
        directions,
        usageRun,
        tokens,
        cost,
        reading);
  }

  AgentNotebook withDirections(String notes) {
    return new AgentNotebook(
        blocks, tasks, findings, recent, steps, target, session, summary, revised, notes, usageRun,
        tokens, cost, reading);
  }

  AgentNotebook observe(String message, String notes, String run, long spent, double price) {
    var next = new ArrayList<>(recent);
    // Refresh the position of an exact re-read instead of appending its full text again.
    int split = message.indexOf(' ');
    if (split > 0 && message.startsWith("#")) {
      String content = message.substring(split);
      next.removeIf(
          old ->
              old.startsWith("#")
                  && old.indexOf(' ') == old.length() - content.length()
                  && old.endsWith(content));
    }
    next.add(message);
    return new AgentNotebook(
        blocks, tasks, findings, next, steps + 1, target, session, summary, revised, notes, run,
        spent, price, reading);
  }

  AgentNotebook withReading(AgentReading value) {
    return new AgentNotebook(
        blocks,
        tasks,
        findings,
        recent,
        steps,
        target,
        session,
        summary,
        revised,
        directions,
        usageRun,
        tokens,
        cost,
        value);
  }

  AgentNotebook compact(String digest, List<String> tail) {
    return new AgentNotebook(
        blocks,
        tasks,
        findings,
        tail,
        steps,
        target,
        session,
        digest,
        revised,
        directions,
        usageRun,
        tokens,
        cost,
        reading);
  }

  public AnalysisResult render(String title) {
    return render(title, List.of());
  }

  AnalysisResult render(String title, List<String> supplements) {
    return render(title, supplements, false);
  }

  AnalysisResult render(String title, List<String> supplements, boolean illustrated) {
    return NoteRenderer.render(NoteOutline.local(blocks), title, supplements, illustrated);
  }
}
