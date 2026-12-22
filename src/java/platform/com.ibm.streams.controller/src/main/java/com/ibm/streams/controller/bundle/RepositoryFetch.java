/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.ibm.streams.controller.bundle;

import com.ibm.streams.controller.tls.ClusterTls;
import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.PrintStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLSocketFactory;

/**
 * Fetches the bundle of a processing element from the bundle repository over TLS: the program of
 * the PE's bootstrap when TLS is on ({@code streams-k8s-bundle-fetch} in the runtime image). {@code
 * redis-cli} checks that the repository's certificate chains to the CA, but not that it names the
 * host; this client checks both, as the controller does ({@link ClusterTls}): it trusts the
 * certificates of {@link ClusterTls#CA_FILE_ENV} only, and the certificate must name the host
 * dialed. It authenticates with the password of {@code REDISCLI_AUTH} (never an argument), asks for
 * the bundle ({@code HGET apps <name>}), and streams it to a temporary file next to the output
 * file, which becomes the output file once the whole bundle is there.
 *
 * <pre>
 * streams-k8s-bundle-fetch --host streams-api.&lt;namespace&gt; --name &lt;bundle&gt; --output &lt;file&gt;
 *     [--port 6379]
 * </pre>
 *
 * <p>While the repository cannot be reached it tries again, every second for 30 seconds, as the
 * bootstrap did with {@code redis-cli}. A certificate that is not trusted, a server that does not
 * speak TLS, a refused password or a bundle that is not in the repository fail at once. Exit status
 * 0 when the bundle is there, 1 when it cannot be fetched (the reason on the standard error), 2 for
 * invalid arguments or settings. No message has the password.
 */
public final class RepositoryFetch {

  static final String PROGRAM = "streams-k8s-bundle-fetch";
  static final String PASSWORD_ENV = "REDISCLI_AUTH";

  private static final List<String> OPTIONS = List.of("--host", "--port", "--name", "--output");
  private static final int ATTEMPTS = 30;
  private static final Duration RETRY_DELAY = Duration.ofSeconds(1);
  /* To connect and shake hands; then to read the replies. */
  private static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(10);
  private static final Duration READ_TIMEOUT = Duration.ofSeconds(60);
  /* A Redis string is at most 512 MiB. */
  static final long MAX_SIZE = 512L << 20;
  private static final int MAX_LINE = 64 * 1024;

  private RepositoryFetch() {}

  public static void main(String[] args) {
    SSLContext tls;
    try {
      tls =
          ClusterTls.client(System.getenv())
              .orElseThrow(
                  () ->
                      new IllegalArgumentException(
                          ClusterTls.CA_FILE_ENV
                              + " is not set: the CA of the repository's certificate is needed"));
    } catch (IllegalArgumentException e) {
      System.err.println(PROGRAM + ": " + e.getMessage());
      System.exit(2);
      return;
    }
    System.exit(
        run(
            args,
            System.getenv(PASSWORD_ENV),
            ClusterTls.socketFactory(tls),
            ATTEMPTS,
            RETRY_DELAY,
            CONNECT_TIMEOUT,
            System.out,
            System.err));
  }

  /** Invalid arguments. */
  private static final class UsageException extends Exception {
    private static final long serialVersionUID = 1L;

    UsageException(String message) {
      super(message);
    }
  }

  /** A failure that trying again does not mend. */
  static final class FatalException extends IOException {
    private static final long serialVersionUID = 1L;

    FatalException(String message) {
      super(message);
    }
  }

  private static Map<String, String> parse(String[] args) throws UsageException {
    var options = new HashMap<String, String>();
    for (int i = 0; i < args.length; i += 2) {
      var name = args[i];
      if (!OPTIONS.contains(name)) {
        throw new UsageException("unknown argument " + name);
      }
      if (i + 1 == args.length) {
        throw new UsageException(name + " needs a value");
      }
      if (options.put(name, args[i + 1]) != null) {
        throw new UsageException(name + " is given twice");
      }
    }
    for (var required : List.of("--host", "--name", "--output")) {
      if (!options.containsKey(required)) {
        throw new UsageException(required + " is required");
      }
    }
    return options;
  }

  /** Runs the program: returns its exit status. */
  static int run(
      String[] args,
      String password,
      SSLSocketFactory tls,
      int attempts,
      Duration retryDelay,
      Duration connectTimeout,
      PrintStream out,
      PrintStream err) {
    Map<String, String> options;
    int port;
    try {
      options = parse(args);
      try {
        port = Integer.parseInt(options.getOrDefault("--port", "6379"));
      } catch (NumberFormatException e) {
        throw new UsageException("--port must be a number");
      }
    } catch (UsageException e) {
      err.println(PROGRAM + ": " + e.getMessage());
      return 2;
    }
    var host = options.get("--host");
    var name = options.get("--name");
    var output = Path.of(options.get("--output"));
    var where = host + ":" + port;
    var start = System.nanoTime();
    String last = null;
    for (int attempt = 1; attempt <= attempts; attempt += 1) {
      try {
        var size = fetch(host, port, password, name, output, tls, connectTimeout);
        var ms = Duration.ofNanos(System.nanoTime() - start).toMillis();
        out.println(
            PROGRAM
                + ": fetched "
                + name
                + " from the bundle repository "
                + where
                + " over TLS (certificate verified): "
                + size
                + " bytes in "
                + ms
                + " ms, in "
                + output);
        return 0;
      } catch (FatalException e) {
        err.println(PROGRAM + ": cannot fetch " + name + " from " + where + ": " + e.getMessage());
        return 1;
      } catch (IOException e) {
        if (ClusterTls.isVerificationFailure(e)) {
          err.println(
              PROGRAM
                  + ": the bundle repository "
                  + where
                  + " fails TLS ("
                  + ClusterTls.verificationFailure(e)
                  + "): its certificate must chain to the CA of "
                  + ClusterTls.CA_FILE_ENV
                  + " and name "
                  + host);
          return 1;
        }
        last = e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName();
        err.println(PROGRAM + ": the bundle repository " + where + " does not answer yet: " + last);
      }
      if (attempt < attempts) {
        try {
          Thread.sleep(retryDelay.toMillis());
        } catch (InterruptedException e) {
          Thread.currentThread().interrupt();
          break;
        }
      }
    }
    err.println(
        PROGRAM
            + ": cannot reach the bundle repository "
            + where
            + " ("
            + attempts
            + " attempts; the last: "
            + last
            + ")");
    return 1;
  }

  /* Fetches the bundle into the output file; returns its size. */
  private static long fetch(
      String host,
      int port,
      String password,
      String name,
      Path output,
      SSLSocketFactory tls,
      Duration connectTimeout)
      throws IOException {
    try (var raw = new Socket()) {
      raw.connect(new InetSocketAddress(host, port), (int) connectTimeout.toMillis());
      raw.setSoTimeout((int) connectTimeout.toMillis());
      try (var socket = tls.createSocket(raw, host, port, true)) {
        socket.setSoTimeout((int) READ_TIMEOUT.toMillis());
        var in = new BufferedInputStream(socket.getInputStream(), 64 * 1024);
        var out = new BufferedOutputStream(socket.getOutputStream());
        if (password != null && !password.isEmpty()) {
          command(out, "AUTH", password);
          var reply = line(in);
          if (!reply.equals("+OK")) {
            throw new FatalException(
                "the repository refuses the password of "
                    + PASSWORD_ENV
                    + " ("
                    + error(reply)
                    + ")");
          }
        }
        command(out, "HGET", "apps", name);
        var reply = line(in);
        if (reply.startsWith("-")) {
          throw new FatalException("the repository answers " + error(reply));
        }
        if (!reply.startsWith("$")) {
          throw new FatalException("unexpected reply from the repository");
        }
        long size;
        try {
          size = Long.parseLong(reply.substring(1));
        } catch (NumberFormatException e) {
          throw new FatalException("unexpected reply from the repository");
        }
        if (size < 0) {
          throw new FatalException("the bundle " + name + " is not in the repository");
        }
        if (size > MAX_SIZE) {
          throw new FatalException("the bundle is larger than 512 MiB");
        }
        var parent = output.toAbsolutePath().getParent();
        var part = Files.createTempFile(parent, ".fetch-", ".part");
        try {
          try (OutputStream file = Files.newOutputStream(part)) {
            copy(in, file, size);
          }
          if (in.read() != '\r' || in.read() != '\n') {
            throw new FatalException("unexpected reply from the repository");
          }
          Files.move(
              part, output, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } finally {
          Files.deleteIfExists(part);
        }
        return size;
      }
    }
  }

  /* The first word and the rest of an error reply, without the leading "-". */
  private static String error(String reply) {
    return reply.startsWith("-") ? reply.substring(1) : "an unexpected reply";
  }

  /* A command, as a RESP array of bulk strings. */
  private static void command(OutputStream out, String... words) throws IOException {
    var buffer = new ByteArrayOutputStream();
    buffer.write(("*" + words.length + "\r\n").getBytes(StandardCharsets.US_ASCII));
    for (var word : words) {
      var bytes = word.getBytes(StandardCharsets.UTF_8);
      buffer.write(("$" + bytes.length + "\r\n").getBytes(StandardCharsets.US_ASCII));
      buffer.write(bytes);
      buffer.write("\r\n".getBytes(StandardCharsets.US_ASCII));
    }
    buffer.writeTo(out);
    out.flush();
  }

  /* A line of a reply, without its CRLF. */
  private static String line(InputStream in) throws IOException {
    var line = new ByteArrayOutputStream();
    while (true) {
      int c = in.read();
      if (c < 0) {
        throw new EOFException("the repository closed the connection");
      }
      if (c == '\r') {
        if (in.read() != '\n') {
          throw new FatalException("unexpected reply from the repository");
        }
        return line.toString(StandardCharsets.UTF_8);
      }
      if (line.size() == MAX_LINE) {
        throw new FatalException("unexpected reply from the repository");
      }
      line.write(c);
    }
  }

  private static void copy(InputStream in, OutputStream out, long size) throws IOException {
    var buffer = new byte[64 * 1024];
    var left = size;
    while (left > 0) {
      int n = in.read(buffer, 0, (int) Math.min(buffer.length, left));
      if (n < 0) {
        throw new EOFException("the repository closed the connection in the middle of the bundle");
      }
      out.write(buffer, 0, n);
      left -= n;
    }
  }
}
