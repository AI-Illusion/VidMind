package com.example.server.controller;

import com.example.server.service.AgentExecutionBudget;
import com.example.server.service.AgentLoopService;
import com.example.server.service.FollowUpAgent;
import java.io.IOException;
import java.util.Map;
import java.util.concurrent.*;
import java.util.function.Consumer;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

/** One POST owns the answer and its cancellation. Reconnecting must not run the model again. */
final class FollowUpStream {
  interface Work {
    String answer(Consumer<String> phase, Consumer<String> delta);
  }

  private final SseEmitter emitter = new SseEmitter(FollowUpAgent.TIMEOUT_MS + 5000);
  private final FutureTask<String> task;

  private final long deadline =
      System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(FollowUpAgent.TIMEOUT_MS);

  private FollowUpStream(Work work) {
    task =
        new FutureTask<>(
            () -> {
              try (var budget = AgentExecutionBudget.inherit(deadline)) {
                AgentExecutionBudget.check("追问排队");
                return work.answer(
                    label -> send(Map.of("state", "PROCESSING", "message", label)),
                    text -> send(Map.of("state", "PROCESSING", "delta", text)));
              }
            });
    emitter.onCompletion(() -> task.cancel(true));
    emitter.onError(e -> task.cancel(true));
    emitter.onTimeout(() -> task.cancel(true));
  }

  static SseEmitter start(Executor executor, Work work) {
    var stream = new FollowUpStream(work);
    executor.execute(stream.task);
    Thread.startVirtualThread(stream::deliver);
    return stream.emitter;
  }

  private void send(Map<String, String> event) {
    if (task.isCancelled()) throw new CancellationException();
    try {
      emitter.send(SseEmitter.event().data(event));
    } catch (IOException | IllegalStateException disconnected) {
      task.cancel(true);
      throw new CancellationException();
    }
  }

  private void deliver() {
    try {
      while (true) {
        long remaining = deadline - System.nanoTime();
        if (remaining <= 0) {
          if (task.cancel(true))
            emitter.send(
                SseEmitter.event()
                    .data(Map.of("state", "FAILED", "message", "追问已达到 60 秒上限，请缩小问题范围。")));
          else if (!task.isCancelled()) send(Map.of("state", "COMPLETED", "result", task.get()));
          return;
        }
        try {
          String result =
              task.get(Math.min(TimeUnit.SECONDS.toNanos(5), remaining), TimeUnit.NANOSECONDS);
          send(Map.of("state", "COMPLETED", "result", result));
          return;
        } catch (TimeoutException waiting) {
          // Detect a lost browser even while the provider has not emitted its first token.
          if (System.nanoTime() < deadline) emitter.send(SseEmitter.event().comment("keep-alive"));
        }
      }
    } catch (ExecutionException failed) {
      Throwable cause = failed.getCause();
      String message =
          cause instanceof AgentLoopService.BudgetExceededException
                  || cause instanceof AgentExecutionBudget.DeadlineExceededException
              ? "追问已达到执行预算，请缩小问题范围。"
              : "追问未能完成，请稍后重试。";
      if (!task.isCancelled()) send(Map.of("state", "FAILED", "message", message));
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
    } catch (IOException | IllegalStateException disconnected) {
      // The servlet reports disconnects through both the write and its callbacks.
    } finally {
      task.cancel(true);
      emitter.complete();
    }
  }
}
