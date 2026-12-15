package io.github.mcurcio.bifromq.otel;

import java.time.Duration;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/**
 * The metrics page's threads, with a deadline on every request. The JDK's HTTP server reads a
 * request, and writes its answer, on a thread of its executor and waits there for as long as the
 * client takes, so a client that stops halfway would hold that thread for good.
 *
 * <p>Each task is interrupted once {@code deadline} has passed since it was handed over, time in the
 * queue included. The server reads and writes through an interruptible channel, so the interrupt
 * closes that client's connection and frees the thread. A task whose time ran out in the queue still
 * runs, already interrupted: running it is what closes its connection.
 *
 * <p>Daemon threads only; they end after {@link #shutdown()}.
 */
final class PageExecutor extends ThreadPoolExecutor {

  private final ScheduledThreadPoolExecutor clock;
  private final Duration deadline;

  PageExecutor(int threads, Duration deadline) {
    super(threads, threads, 0, TimeUnit.SECONDS, new LinkedBlockingQueue<>(), daemons("bifromq-otel-page"));
    this.deadline = deadline;
    this.clock = new ScheduledThreadPoolExecutor(1, daemons("bifromq-otel-page-deadline"));
    this.clock.setRemoveOnCancelPolicy(true);
  }

  private static ThreadFactory daemons(String name) {
    return task -> {
      Thread thread = new Thread(task, name);
      thread.setDaemon(true);
      return thread;
    };
  }

  @Override
  public void execute(Runnable task) {
    Request request = new Request(task);
    ScheduledFuture<?> expiry = clock.schedule(request::expire, deadline.toMillis(), TimeUnit.MILLISECONDS);
    super.execute(() -> {
      try {
        request.run();
      } finally {
        expiry.cancel(false);
      }
    });
  }

  /** Called by the pool when its last task has ended after a shutdown. */
  @Override
  protected void terminated() {
    clock.shutdownNow();
    super.terminated();
  }

  /** One task and the thread running it, if any: the only thread {@link #expire()} may interrupt. */
  private static final class Request {
    private final Runnable task;
    private Thread runner;
    private boolean expired;

    Request(Runnable task) {
      this.task = task;
    }

    void run() {
      start();
      try {
        task.run();
      } finally {
        finish();
      }
    }

    private synchronized void start() {
      runner = Thread.currentThread();
      if (expired) {
        runner.interrupt();
      }
    }

    private synchronized void finish() {
      runner = null;
      // The thread's next task starts with a clean flag.
      Thread.interrupted();
    }

    synchronized void expire() {
      expired = true;
      if (runner != null) {
        runner.interrupt();
      }
    }
  }
}
