package io.github.mcurcio.bifromq.otel;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.zip.GZIPInputStream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** What the page serves and what its clients can cost, through the real SDK and over real connections. */
class MetricsPageTest {

  private static final int MB = 1024 * 1024;

  private int port;
  private OtelSdk sdk;
  private MeterInstruments instruments;

  @BeforeEach
  void open() throws IOException {
    port = Ports.free();
    sdk = OtelSdk.open(getClass().getClassLoader(), "1.2.3", Ports.page(port));
    instruments = MeterInstruments.create(sdk.meter());
  }

  @AfterEach
  void close() {
    sdk.close();
  }

  private HttpResponse<byte[]> get(String... headers) throws Exception {
    HttpRequest.Builder request = HttpRequest.newBuilder(URI.create("http://" + Ports.HOST + ":" + port + "/metrics"));
    if (headers.length > 0) {
      request.headers(headers);
    }
    return HttpClient.newHttpClient().send(request.build(), HttpResponse.BodyHandlers.ofByteArray());
  }

  private static long heapAfterGc() {
    System.gc();
    return Runtime.getRuntime().totalMemory() - Runtime.getRuntime().freeMemory();
  }

  /** Fills the series limit with long names; returns the size of the page. */
  private int fill() throws Exception {
    for (int i = 0; i < 1999; i++) {
      instruments.published("tenant-a", "x".repeat(240) + i, 1);
    }
    int size = get().body().length;
    assertTrue(size > MB / 2, "a page no socket buffer swallows: " + size);
    return size;
  }

  private Socket request() throws IOException {
    Socket socket = new Socket();
    socket.setReceiveBufferSize(4096);
    socket.setSoTimeout(5000);
    socket.connect(new InetSocketAddress(Ports.HOST, port));
    socket.getOutputStream().write("GET /metrics HTTP/1.1\r\nHost: x\r\n\r\n".getBytes(StandardCharsets.UTF_8));
    return socket;
  }

  @Test
  void clientsThatHangUpMidAnswerLeaveNothingOnTheHeap() throws Exception {
    fill();
    long before = heapAfterGc();
    for (int i = 0; i < 1000; i++) {
      try (Socket socket = request()) {
        assertEquals(100, socket.getInputStream().readNBytes(100).length);
        socket.setSoLinger(true, 0); // close() sends a reset
      }
    }
    assertEquals(200, get().statusCode(), "served after them");
    long kept = (heapAfterGc() - before) / MB;
    assertTrue(kept < 10, "1000 clients that hung up left " + kept + " MB");
  }

  @Test
  void connectionsKeptOpenAfterAnAnswerHoldNoCopyOfIt() throws Exception {
    int size = fill();
    long before = heapAfterGc();
    List<Socket> open = new ArrayList<>();
    try {
      for (int i = 0; i < 50; i++) {
        Socket socket = request();
        open.add(socket);
        assertEquals(size, socket.getInputStream().readNBytes(size).length);
      }
      long kept = (heapAfterGc() - before) / MB;
      assertTrue(kept < 10, "50 connections held open keep " + kept + " MB");
    } finally {
      for (Socket socket : open) {
        socket.close();
      }
    }
  }

  @Test
  void scrapesInALoopShareOneAnswerASecondPerFormat() throws Exception {
    AtomicInteger collections = new AtomicInteger();
    sdk.meter().counterBuilder("probe").buildWithCallback(m -> collections.incrementAndGet());
    long start = System.nanoTime();
    for (int i = 0; i < 100; i++) {
      // What a client can vary must not buy it an answer of its own.
      assertEquals(200, get("Accept", "text/plain;q=0." + i, "Accept-Encoding", "gzip, x" + i).statusCode());
      assertEquals(200, get("Accept", "application/openmetrics-text", "X-Try", "" + i).statusCode());
    }
    long seconds = (System.nanoTime() - start) / 1_000_000_000;
    assertTrue(collections.get() <= 2 * (seconds + 1), collections + " collections in " + seconds + " s");
  }

  @Test
  void anAnswerIsNeverMoreThanASecondOld() throws Exception {
    instruments.published("tenant-a", "alice", 3);
    assertTrue(Ports.scrape(port).contains("user=\"alice\"} 3.0"));
    instruments.published("tenant-a", "alice", 1);
    Thread.sleep(1100);
    assertTrue(Ports.scrape(port).contains("user=\"alice\"} 4.0"));
  }

  @Test
  void everyFormatPrometheusAsksForIsServed() throws Exception {
    instruments.published("tenant-a", "alice", 3);
    for (Map.Entry<String, String> format : Map.of(
        "text/plain", "text/plain",
        "application/openmetrics-text;version=1.0.0", "application/openmetrics-text",
        "application/vnd.google.protobuf;proto=io.prometheus.client.MetricFamily;encoding=delimited",
        "application/vnd.google.protobuf").entrySet()) {
      HttpResponse<byte[]> plain = get("Accept", format.getKey());
      assertEquals(200, plain.statusCode());
      assertTrue(plain.headers().firstValue("Content-Type").orElse("").startsWith(format.getValue()), plain.headers().toString());
      assertTrue(new String(plain.body(), StandardCharsets.UTF_8).contains("alice"), format.getKey());
      HttpResponse<byte[]> zipped = get("Accept", format.getKey(), "Accept-Encoding", "deflate, gzip");
      assertEquals(List.of("gzip"), zipped.headers().allValues("Content-Encoding"));
      byte[] unzipped = new GZIPInputStream(new ByteArrayInputStream(zipped.body())).readAllBytes();
      assertTrue(new String(unzipped, StandardCharsets.UTF_8).contains("alice"), format.getKey());
    }
  }

  @Test
  void aHeadRequestGetsTheHeadersOnly() throws Exception {
    HttpRequest head = HttpRequest.newBuilder(URI.create("http://" + Ports.HOST + ":" + port + "/metrics"))
        .method("HEAD", HttpRequest.BodyPublishers.noBody())
        .build();
    HttpResponse<byte[]> answer = HttpClient.newHttpClient().send(head, HttpResponse.BodyHandlers.ofByteArray());
    assertEquals(200, answer.statusCode());
    assertEquals(0, answer.body().length);
    assertEquals(get().body().length, answer.headers().firstValueAsLong("Content-Length").orElse(-1));
  }
}
