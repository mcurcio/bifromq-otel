package io.github.mcurcio.bifromq.otel;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** The request deadline, under the JDK HTTP server the page runs on, with one thread to hold. */
class PageExecutorTest {

  private static final int BIG = 64 * 1024 * 1024;

  private final PageExecutor executor = new PageExecutor(1, Duration.ofMillis(300));
  private HttpServer server;

  @BeforeEach
  void start() throws IOException {
    server = HttpServer.create(new InetSocketAddress(Ports.HOST, 0), 0);
    server.setExecutor(executor);
    server.createContext("/metrics", exchange -> {
      exchange.sendResponseHeaders(200, 2);
      exchange.getResponseBody().write("ok".getBytes(StandardCharsets.UTF_8));
      exchange.close();
    });
    server.createContext("/big", exchange -> {
      exchange.sendResponseHeaders(200, BIG);
      exchange.getResponseBody().write(new byte[BIG]);
      exchange.close();
    });
    server.start();
  }

  @AfterEach
  void stop() throws InterruptedException {
    server.stop(0);
    executor.shutdown();
    assertTrue(executor.awaitTermination(5, TimeUnit.SECONDS), "its threads end after a shutdown");
  }

  private Socket send(String request) throws IOException {
    Socket socket = new Socket(Ports.HOST, server.getAddress().getPort());
    socket.getOutputStream().write(request.getBytes(StandardCharsets.UTF_8));
    return socket;
  }

  /** Whether the server ends the connection; false when it is still open after two seconds. */
  private static boolean closedByServer(Socket socket) throws IOException {
    socket.setSoTimeout(2000);
    try {
      return socket.getInputStream().read() == -1;
    } catch (SocketTimeoutException e) {
      return false;
    } catch (IOException reset) {
      return true;
    }
  }

  @Test
  void requestsThatNeverEndAreClosedTogetherAndThePageAnswers() throws Exception {
    List<Socket> stalled = new ArrayList<>();
    try {
      for (int i = 0; i < 10; i++) {
        stalled.add(send("GET /metrics HTTP/1.1\r\nHost: x\r\nX: "));
      }
      // One thread and ten stalled requests: one deadline each, one after another, would take 3 s.
      long start = System.nanoTime();
      for (Socket socket : stalled) {
        assertTrue(closedByServer(socket), "a stalled request's connection is closed");
      }
      assertTrue(Duration.ofNanos(System.nanoTime() - start).toMillis() < 2000, "waiting counts towards the deadline");
      assertEquals("ok", Ports.scrape(server.getAddress().getPort()));
    } finally {
      for (Socket socket : stalled) {
        socket.close();
      }
    }
  }

  @Test
  void aClientThatNeverReadsItsAnswerDoesNotHoldThePage() throws Exception {
    try (Socket deaf = send("GET /big HTTP/1.1\r\nHost: x\r\n\r\n")) {
      assertTrue(deaf.isConnected());
      // Within the scrape's own 5 s timeout, or it throws.
      assertEquals("ok", Ports.scrape(server.getAddress().getPort()));
    }
  }
}
