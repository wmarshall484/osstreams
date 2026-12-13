/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.ibm.streams.controller.bundle.oci;

import com.ibm.streams.controller.bundle.BundleLoadException;
import java.io.IOException;
import java.io.PrintStream;
import java.net.http.HttpClient;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * Pulls the bundle of a processing element from its OCI registry: the program of the init container
 * of the PE pods of a job pinned to a bundle of a registry ({@code streams-k8s-bundle-pull} in the
 * runtime image). It pulls the blob of the pin by its digest (no manifest: neither a tag that moved
 * nor the registry's manifest rate limits matter), with the controller's registry client, so with
 * its rules: HTTPS unless the registry is one of {@code STREAMS_INSECURE_REGISTRIES}; the
 * credentials sent to the registry and to the token service its challenge names (which may be
 * another host), never over plain HTTP but to an insecure registry, and not along redirects that
 * leave the origin; the size limit of bundles; timeouts. The registries' CA certificates and proxy
 * are those of the controller ({@link RegistryHttp}). The bundle goes to a temporary file next to
 * the output file, and becomes the output file once its size and digest are the pin's.
 *
 * <pre>
 * streams-k8s-bundle-pull --reference oci://&lt;registry&gt;/&lt;repository&gt;@&lt;manifest digest&gt;
 *     --blob &lt;digest&gt; --size &lt;bytes&gt; --output &lt;file&gt; [--docker-config &lt;file&gt;]
 * </pre>
 *
 * <p>{@code --docker-config} is the job's registry secret ({@code .dockerconfigjson}), a file of a
 * secret volume: the credentials are never in an argument or a variable. Exit status 0 when the
 * bundle is there, 1 when it cannot be pulled (the reason on the standard error), 2 for invalid
 * arguments.
 */
public final class BundlePull {

  static final String PROGRAM = "streams-k8s-bundle-pull";

  private static final Duration TIMEOUT = Duration.ofSeconds(60);
  private static final Duration BLOB_TIMEOUT = Duration.ofMinutes(10);
  private static final List<String> OPTIONS =
      List.of("--reference", "--blob", "--size", "--output", "--docker-config");

  private BundlePull() {}

  public static void main(String[] args) {
    HttpClient http;
    try {
      http = RegistryHttp.client(System.getenv());
    } catch (IllegalArgumentException e) {
      System.err.println(PROGRAM + ": " + e.getMessage());
      System.exit(1);
      return;
    }
    var status =
        run(
            args,
            OciBundleLoader.parseRegistries(System.getenv(OciBundleLoader.INSECURE_REGISTRIES_ENV)),
            http,
            TIMEOUT,
            BLOB_TIMEOUT,
            System.out,
            System.err);
    System.exit(status);
  }

  /** Thrown for invalid arguments. */
  private static final class UsageException extends Exception {
    private static final long serialVersionUID = 1L;

    UsageException(String message) {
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
    for (var required : List.of("--reference", "--blob", "--size", "--output")) {
      if (!options.containsKey(required)) {
        throw new UsageException(required + " is required");
      }
    }
    return options;
  }

  /** Runs the program: returns its exit status. */
  static int run(
      String[] args,
      Set<String> insecureRegistries,
      HttpClient http,
      Duration timeout,
      Duration blobTimeout,
      PrintStream out,
      PrintStream err) {
    OciReference ref;
    OciManifest.Descriptor blob;
    Path output;
    Optional<Path> dockerConfig;
    try {
      var options = parse(args);
      ref = OciReference.parse(options.get("--reference"));
      long size;
      try {
        size = Long.parseLong(options.get("--size"));
      } catch (NumberFormatException e) {
        throw new UsageException("invalid --size " + options.get("--size"));
      }
      if (size < 0) {
        throw new UsageException("invalid --size " + size);
      }
      blob =
          new OciManifest.Descriptor(
              OciManifest.SAB_MEDIA_TYPE, Digest.parse(options.get("--blob")), size, null);
      output = Path.of(options.get("--output"));
      dockerConfig = Optional.ofNullable(options.get("--docker-config")).map(Path::of);
    } catch (UsageException | IllegalArgumentException e) {
      err.println(PROGRAM + ": " + e.getMessage());
      err.println(
          "usage: "
              + PROGRAM
              + " --reference oci://<registry>/<repository>@<manifest digest> --blob <digest>"
              + " --size <bytes> --output <file> [--docker-config <file>]");
      return 2;
    }
    var where = ref.registry() + "/" + ref.repository() + "@" + blob.digest();
    try {
      var credentials = credentials(dockerConfig, ref, out);
      var insecure = insecureRegistries.contains(ref.registry());
      out.println(
          PROGRAM
              + ": pulling "
              + where
              + " ("
              + blob.size()
              + " bytes, manifest "
              + (ref.digest() != null ? ref.digest() : ref.manifestReference())
              + ") "
              + (credentials.isPresent() ? "with the job's credentials" : "anonymously")
              + (insecure ? " over plain HTTP (insecure registry)" : ""));
      var client =
          new OciRegistryClient(http, ref, credentials, insecureRegistries, timeout, blobTimeout);
      var partial = output.resolveSibling(output.getFileName() + ".partial");
      var start = System.nanoTime();
      client.getBlob(blob, partial);
      var millis = Math.max(1, (System.nanoTime() - start) / 1_000_000);
      try {
        Files.move(partial, output, StandardCopyOption.REPLACE_EXISTING);
      } catch (IOException e) {
        Files.deleteIfExists(partial);
        throw new BundleLoadException("cannot write " + output + ": " + e.getMessage(), e);
      }
      out.println(
          String.format(
              Locale.ROOT,
              "%s: pulled %s: %d bytes in %d ms (%.1f MB/s), digest verified, in %s",
              PROGRAM,
              where,
              blob.size(),
              millis,
              blob.size() / 1e3 / millis,
              output));
      return 0;
    } catch (BundleLoadException | IOException e) {
      err.println(PROGRAM + ": cannot pull the bundle " + where + ": " + e.getMessage());
      return 1;
    }
  }

  /*
   * The credentials for the reference's registry in the Docker configuration file, if there is one
   * and it has an entry for the registry.
   */
  private static Optional<RegistryCredentials> credentials(
      Optional<Path> dockerConfig, OciReference ref, PrintStream out) {
    if (dockerConfig.isEmpty()) {
      return Optional.empty();
    }
    var file = dockerConfig.get();
    byte[] json;
    try {
      json = Files.readAllBytes(file);
    } catch (IOException e) {
      throw new BundleLoadException(
          "cannot read the registry credentials "
              + file
              + ": the job's spec.bundle.secret must be a secret of type"
              + " kubernetes.io/dockerconfigjson, in the job's namespace");
    }
    Optional<RegistryCredentials> result;
    try {
      result = RegistryCredentials.fromDockerConfig(json, ref);
    } catch (IllegalArgumentException e) {
      throw new BundleLoadException("the registry credentials " + file + ": " + e.getMessage());
    }
    if (result.isEmpty()) {
      out.println(
          PROGRAM
              + ": the job's registry secret has no credentials for "
              + ref.registry()
              + "; pulling anonymously");
    }
    return result;
  }
}
