package dev.payorch.worker.resolver;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.function.Consumer;

/** Runs one slow gateway question per item, all at the same time, and returns when all are done. */
final class AtOnce {
  private AtOnce() {}

  /** The task handles its own exceptions; an Error (a broken program) is passed on. */
  static <T> int each(List<T> items, Consumer<T> task) {
    if (items.size() == 1) {
      task.accept(items.get(0));
      return 1;
    }
    List<Future<?>> running = new ArrayList<>();
    try (ExecutorService threads = Executors.newVirtualThreadPerTaskExecutor()) {
      for (T item : items) running.add(threads.submit(() -> task.accept(item)));
    }
    for (Future<?> f : running) {
      if (f.state() == Future.State.FAILED && f.exceptionNow() instanceof Error e) throw e;
    }
    return items.size();
  }
}
