package io.github.mcurcio.bifromq.otel;

import java.io.IOException;
import java.net.ConnectException;
import java.net.InetAddress;
import java.net.Inet4Address;
import java.net.InetSocketAddress;
import java.net.NetworkInterface;
import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.HashMap;
import java.util.Map;

/** Local ports and the metrics page, for the tests that run the real exporter. */
final class Ports {

  static final String HOST = "127.0.0.1";

  private Ports() {}

  /** A port nothing listens on right now. */
  static int free() throws IOException {
    try (ServerSocket socket = new ServerSocket(0, 1, InetAddress.getByName(HOST))) {
      return socket.getLocalPort();
    }
  }

  /** Whether a new listener can bind {@code port} on {@link #HOST}. */
  static boolean isFree(int port) {
    try (ServerSocket socket = new ServerSocket()) {
      socket.bind(new InetSocketAddress(HOST, port));
      return true;
    } catch (IOException e) {
      return false;
    }
  }

  /** Overrides that put the Prometheus page on {@link #HOST}:{@code port}, plus {@code more}. */
  static Map<String, String> page(int port, String... more) {
    Map<String, String> settings = new HashMap<>();
    settings.put("otel.exporter.prometheus.host", HOST);
    settings.put("otel.exporter.prometheus.port", Integer.toString(port));
    for (int i = 0; i < more.length; i += 2) {
      settings.put(more[i], more[i + 1]);
    }
    return settings;
  }

  /**
   * This machine's own address on a network interface other than loopback: what another machine or
   * container would connect to. A page bound to loopback does not answer on it.
   */
  static String outsideAddress() throws IOException {
    return NetworkInterface.networkInterfaces()
        .flatMap(NetworkInterface::inetAddresses)
        .filter(a -> a instanceof Inet4Address && !a.isLoopbackAddress() && !a.isLinkLocalAddress())
        .map(InetAddress::getHostAddress)
        .findFirst()
        .orElseThrow(() -> new IOException("these tests need a network interface besides loopback"));
  }

  /** The page's text on {@link #HOST}, or null when nothing accepts the connection. */
  static String scrape(int port) throws IOException, InterruptedException {
    return scrape(HOST, port);
  }

  /** The page's text on {@code host}, or null when nothing accepts the connection. */
  static String scrape(String host, int port) throws IOException, InterruptedException {
    HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
    HttpRequest request = HttpRequest.newBuilder(URI.create("http://" + host + ":" + port + "/metrics"))
        .timeout(Duration.ofSeconds(5))
        .build();
    try {
      return client.send(request, HttpResponse.BodyHandlers.ofString()).body();
    } catch (ConnectException e) {
      return null;
    }
  }
}
