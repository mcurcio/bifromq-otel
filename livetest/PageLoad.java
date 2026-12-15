import java.io.DataOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * The page under load, for run.sh (java PageLoad.java &lt;broker host&gt; &lt;page port&gt; &lt;command&gt;). Every
 * login's password is pw-&lt;name&gt;, as in run.sh. Needs nothing but the JDK.
 *
 * <ul>
 *   <li>{@code publish <names file>}: logs in as each name in the file and publishes one message;
 *   <li>{@code hang-up <times>}: asks for the page, reads its first bytes and resets the connection;
 *   <li>{@code read <readers> <seconds> <name>}: that many clients read the page in a loop, while one
 *       logs in as {@code name} over and over.
 * </ul>
 *
 * Prints one line of counts.
 */
final class PageLoad {

  private static String host;
  private static int pagePort;

  public static void main(String[] args) throws Exception {
    host = args[0];
    pagePort = Integer.parseInt(args[1]);
    switch (args[2]) {
      case "publish" -> publish(java.nio.file.Files.readAllLines(java.nio.file.Path.of(args[3])));
      case "hang-up" -> hangUp(Integer.parseInt(args[3]));
      case "read" -> read(Integer.parseInt(args[3]), Integer.parseInt(args[4]), args[5]);
      default -> throw new IllegalArgumentException(args[2]);
    }
  }

  private static void publish(List<String> names) throws Exception {
    int published = 0;
    for (String name : names) {
      if (login(name, true)) {
        published++;
      }
    }
    System.out.println("published=" + published + " of " + names.size());
  }

  private static void hangUp(int times) {
    int done = 0;
    for (int i = 0; i < times; i++) {
      try (Socket socket = new Socket()) {
        // A small window: most of the page is still unsent when the connection is reset.
        socket.setReceiveBufferSize(4096);
        socket.setSoTimeout(5000);
        socket.connect(new InetSocketAddress(host, pagePort), 5000);
        request(socket);
        if (socket.getInputStream().readNBytes(100).length == 100) {
          done++;
        }
        socket.setSoLinger(true, 0);
      } catch (IOException e) {
        // Not counted.
      }
    }
    System.out.println("hung-up=" + done + " of " + times);
  }

  private static void read(int readers, int seconds, String name) throws Exception {
    AtomicBoolean stop = new AtomicBoolean();
    AtomicInteger pages = new AtomicInteger();
    List<Thread> threads = new ArrayList<>();
    for (int i = 0; i < readers; i++) {
      Thread reader = new Thread(() -> {
        byte[] buffer = new byte[65536];
        while (!stop.get()) {
          try (Socket socket = new Socket()) {
            socket.setSoTimeout(15000);
            socket.connect(new InetSocketAddress(host, pagePort), 5000);
            request(socket);
            InputStream in = socket.getInputStream();
            while (in.read(buffer) != -1) {
              // Read to the end.
            }
            pages.incrementAndGet();
          } catch (IOException e) {
            // Not counted.
          }
        }
      });
      reader.start();
      threads.add(reader);
    }
    int accepted = 0;
    int refused = 0;
    long end = System.nanoTime() + seconds * 1_000_000_000L;
    while (System.nanoTime() < end) {
      if (login(name, false)) {
        accepted++;
      } else {
        refused++;
      }
      Thread.sleep(20);
    }
    stop.set(true);
    for (Thread thread : threads) {
      thread.join();
    }
    System.out.println("pages=" + pages + " accepted=" + accepted + " refused=" + refused);
  }

  private static void request(Socket socket) throws IOException {
    socket.getOutputStream().write(
        "GET /metrics HTTP/1.1\r\nHost: x\r\nConnection: close\r\n\r\n".getBytes(StandardCharsets.US_ASCII));
  }

  /** One MQTT 3.1.1 login (and one QoS 1 publish to load/x); whether the broker accepted it. */
  private static boolean login(String name, boolean publish) {
    try (Socket socket = new Socket()) {
      socket.setSoTimeout(10000);
      socket.connect(new InetSocketAddress(host, 1883), 5000);
      DataOutputStream out = new DataOutputStream(socket.getOutputStream());
      InputStream in = socket.getInputStream();
      String password = "pw-" + name;
      out.write(0x10);
      // Below: 10 fixed bytes, then three strings with a 2-byte length each.
      writeLength(out, 10 + 6 + 2 * name.length() + password.length());
      out.writeUTF("MQTT");
      out.write(new byte[] {4, (byte) 0xC2, 0, 60}); // level 4; user name, password, clean session; 60 s
      out.writeUTF(name);
      out.writeUTF(name);
      out.writeUTF(password);
      out.flush();
      byte[] connack = in.readNBytes(4);
      if (connack.length < 4 || connack[3] != 0) {
        return false;
      }
      if (publish) {
        // QoS 1: topic load/x (2 + 6 bytes), packet id 1, message "x".
        out.write(new byte[] {0x32, 11, 0, 6, 'l', 'o', 'a', 'd', '/', 'x', 0, 1, 'x'});
        out.flush();
        if (in.readNBytes(4).length < 4) {
          return false;
        }
      }
      out.write(new byte[] {(byte) 0xE0, 0});
      return true;
    } catch (IOException e) {
      return false;
    }
  }

  /** MQTT's "remaining length": seven bits a byte, least significant first. */
  private static void writeLength(DataOutputStream out, int length) throws IOException {
    int rest = length;
    do {
      out.write(rest > 127 ? rest % 128 | 0x80 : rest);
      rest /= 128;
    } while (rest > 0);
  }
}
