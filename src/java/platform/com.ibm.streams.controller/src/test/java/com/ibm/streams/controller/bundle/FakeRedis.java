/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.ibm.streams.controller.bundle;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import javax.net.ssl.SSLContext;

/**
 * A Redis server for tests, on 127.0.0.1: the commands the bundle repository sends (AUTH, PING,
 * HGET, HSET, and CONFIG GET and SET of tls-cert-file) on hashes in memory, a password as Redis's
 * requirepass checks it, TLS only if given a TLS context (as Redis with port 0 and a tls-port), and
 * the ways a starting Redis fails: connections closed at once (the service has no endpoint yet),
 * LOADING replies (the append-only file is being loaded).
 */
public class FakeRedis implements AutoCloseable {

  private final ServerSocket server;
  private final String password;
  private final Map<String, Map<String, byte[]>> hashes = new ConcurrentHashMap<>();

  /* Close this many connections at once, without a reply. */
  public final AtomicInteger dropConnections = new AtomicInteger();
  /* Answer this many commands (but AUTH) with LOADING. */
  public final AtomicInteger loadingReplies = new AtomicInteger();

  public final AtomicInteger connections = new AtomicInteger();
  /* The names of the commands received, but those refused for want of authentication. */
  public final List<String> commands = new CopyOnWriteArrayList<>();
  public final AtomicInteger refused = new AtomicInteger();

  /* tls-cert-file, as CONFIG GET answers it, and the values that CONFIG SET set. */
  public volatile String tlsCertFile = "";
  public final List<String> configSets = new CopyOnWriteArrayList<>();

  /** @param password the password the server requires; null: none */
  public FakeRedis(String password) throws IOException {
    this(password, null);
  }

  /**
   * @param password the password the server requires; null: none
   * @param tls the server's TLS context: TLS only; null: plain
   */
  public FakeRedis(String password, SSLContext tls) throws IOException {
    this.password = password;
    this.server =
        tls == null
            ? new ServerSocket(0, 50, InetAddress.getLoopbackAddress())
            : tls.getServerSocketFactory()
                .createServerSocket(0, 50, InetAddress.getLoopbackAddress());
    var t = new Thread(this::accept, "fake-redis");
    t.setDaemon(true);
    t.start();
  }

  public int port() {
    return server.getLocalPort();
  }

  public void hset(String key, String field, byte[] value) {
    hashes.computeIfAbsent(key, k -> new ConcurrentHashMap<>()).put(field, value);
  }

  public byte[] hget(String key, String field) {
    return hashes.getOrDefault(key, Map.of()).get(field);
  }

  private void accept() {
    while (!server.isClosed()) {
      try {
        var socket = server.accept();
        connections.incrementAndGet();
        if (dropConnections.getAndUpdate(n -> Math.max(0, n - 1)) > 0) {
          socket.close();
          continue;
        }
        var t = new Thread(() -> serve(socket), "fake-redis-connection");
        t.setDaemon(true);
        t.start();
      } catch (IOException e) {
        return;
      }
    }
  }

  private static String line(InputStream in) throws IOException {
    var b = new ByteArrayOutputStream();
    int c;
    while ((c = in.read()) != '\r') {
      if (c < 0) {
        throw new EOFException();
      }
      b.write(c);
    }
    if (in.read() != '\n') {
      throw new IOException("protocol error");
    }
    return b.toString(StandardCharsets.UTF_8);
  }

  /* A command: an array of bulk strings. */
  private static List<byte[]> command(InputStream in) throws IOException {
    var header = line(in);
    if (!header.startsWith("*")) {
      throw new IOException("protocol error: " + header);
    }
    var n = Integer.parseInt(header.substring(1));
    var args = new ArrayList<byte[]>();
    for (int i = 0; i < n; i += 1) {
      var len = Integer.parseInt(line(in).substring(1));
      args.add(in.readNBytes(len));
      line(in);
    }
    return args;
  }

  private static void bulk(OutputStream out, byte[] value) throws IOException {
    if (value == null) {
      out.write("$-1\r\n".getBytes(StandardCharsets.UTF_8));
      return;
    }
    out.write(("$" + value.length + "\r\n").getBytes(StandardCharsets.UTF_8));
    out.write(value);
    out.write("\r\n".getBytes(StandardCharsets.UTF_8));
  }

  private static void reply(OutputStream out, String s) throws IOException {
    out.write((s + "\r\n").getBytes(StandardCharsets.UTF_8));
  }

  private void serve(Socket socket) {
    try (socket) {
      var in = new BufferedInputStream(socket.getInputStream());
      var out = socket.getOutputStream();
      var authenticated = password == null;
      while (true) {
        var args = command(in);
        var name = new String(args.get(0), StandardCharsets.UTF_8).toUpperCase();
        if (name.equals("QUIT")) {
          reply(out, "+OK");
          return;
        }
        if (name.equals("AUTH")) {
          var given = new String(args.get(args.size() - 1), StandardCharsets.UTF_8);
          if (password == null) {
            reply(
                out,
                "-ERR AUTH <password> called without any password configured for the default"
                    + " user. Are you sure your configuration is correct?");
          } else if (password.equals(given)) {
            authenticated = true;
            commands.add(name);
            reply(out, "+OK");
          } else {
            reply(out, "-WRONGPASS invalid username-password pair or user is disabled.");
          }
          continue;
        }
        if (!authenticated) {
          refused.incrementAndGet();
          reply(out, "-NOAUTH Authentication required.");
          continue;
        }
        if (loadingReplies.getAndUpdate(n -> Math.max(0, n - 1)) > 0) {
          reply(out, "-LOADING Redis is loading the dataset in memory");
          continue;
        }
        commands.add(name);
        switch (name) {
          case "PING":
            reply(out, "+PONG");
            break;
          case "HGET":
            bulk(
                out,
                hget(
                    new String(args.get(1), StandardCharsets.UTF_8),
                    new String(args.get(2), StandardCharsets.UTF_8)));
            break;
          case "HSET":
            var hash =
                hashes.computeIfAbsent(
                    new String(args.get(1), StandardCharsets.UTF_8),
                    k -> new ConcurrentHashMap<>());
            var old = hash.put(new String(args.get(2), StandardCharsets.UTF_8), args.get(3));
            reply(out, old == null ? ":1" : ":0");
            break;
          case "CONFIG":
            var sub = new String(args.get(1), StandardCharsets.UTF_8).toUpperCase();
            var parameter = new String(args.get(2), StandardCharsets.UTF_8);
            if (!parameter.equals("tls-cert-file")) {
              reply(out, "*0");
            } else if (sub.equals("GET")) {
              reply(out, "*2");
              bulk(out, parameter.getBytes(StandardCharsets.UTF_8));
              bulk(out, tlsCertFile.getBytes(StandardCharsets.UTF_8));
            } else {
              configSets.add(new String(args.get(3), StandardCharsets.UTF_8));
              reply(out, "+OK");
            }
            break;
          default:
            reply(out, "-ERR unknown command '" + name + "'");
        }
        out.flush();
      }
    } catch (IOException e) {
      /* The client closed the connection. */
    }
  }

  @Override
  public void close() throws IOException {
    server.close();
  }
}
