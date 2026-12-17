/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.ibm.streams.controller.tls;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.security.cert.X509CRL;
import java.security.cert.X509Certificate;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.zip.GZIPInputStream;
import java.util.zip.GZIPOutputStream;

/**
 * What the controller knows to revoke of the data plane's certificates (see {@link DataPlaneTls}):
 * the certificates of the current CA that the jobs hold, by job, and those revoked that have not
 * expired yet. The CA's CRL lists the latter. It is kept in the CA's secret ({@link
 * DataPlaneTls#LEDGER_KEY}, compact JSON, gzipped), so that a controller that starts revokes the
 * certificates of the jobs deleted while no controller ran, and goes on with the CRL's numbers.
 *
 * <p>A certificate is revoked from a given time on: at once for a deleted job, after the switch
 * delay for a certificate the controller replaced (the kubelet gives the PEs the new one meanwhile,
 * and they present the old one until then); a revocation still to come is brought forward if its
 * job is deleted meanwhile (it keeps its job's UID). An entry leaves the CRL once its certificate
 * has expired (and the few minutes by which the clocks of the nodes may differ).
 */
final class DataPlaneRevocations {

  private static final ObjectMapper MAPPER = new ObjectMapper();

  /** RFC 5280 reason codes. */
  static final int SUPERSEDED = 4;

  static final int CESSATION_OF_OPERATION = 5;

  /** The largest CRL number (RFC 5280: at most 20 octets, positive). */
  static final BigInteger MAX_CRL_NUMBER = BigInteger.ONE.shiftLeft(159).subtract(BigInteger.ONE);

  /* How long after its certificate expired an entry stays: the clocks of the nodes differ. */
  private static final Duration MARGIN = DataPlaneCertificates.BACKDATE;

  /* The version of the ledger's format. */
  private static final int VERSION = 2;

  /*
   * The most a ledger may inflate to: well above what a secret (1 MiB) holds legitimately (its
   * JSON compresses about 2 to 3 times), far below the controller's heap (a gzip bomb).
   */
  static final int MAX_INFLATED = 8 * 1024 * 1024;

  /** A certificate that a job holds. */
  static final class Held {
    final BigInteger serial;
    final Instant notAfter;
    final String jobName;
    final String jobUid;

    Held(BigInteger serial, Instant notAfter, String jobName, String jobUid) {
      this.serial = serial;
      this.notAfter = notAfter;
      this.jobName = jobName;
      this.jobUid = jobUid;
    }
  }

  /** A certificate revoked, from `since` on, until it expires; of the job of that UID, if known. */
  static final class Revoked {
    final BigInteger serial;
    final Instant notAfter;
    final Instant since;
    final int reason;
    final String jobUid;

    Revoked(BigInteger serial, Instant notAfter, Instant since, int reason, String jobUid) {
      this.serial = serial;
      this.notAfter = notAfter;
      this.since = since;
      this.reason = reason;
      this.jobUid = jobUid;
    }
  }

  private final Map<BigInteger, Held> held = new LinkedHashMap<>();
  private final Map<BigInteger, Revoked> revoked = new LinkedHashMap<>();
  private BigInteger crlNumber = BigInteger.ZERO;
  /* Whether it changed since it was last kept in the CA's secret. */
  private boolean changed;

  /** Record a certificate that the job holds now. */
  synchronized void hold(X509Certificate certificate, String jobName, String jobUid) {
    var serial = certificate.getSerialNumber();
    if (revoked.containsKey(serial) || held.containsKey(serial)) {
      return;
    }
    held.put(serial, new Held(serial, certificate.getNotAfter().toInstant(), jobName, jobUid));
    changed = true;
  }

  /**
   * Revoke a certificate of the job of that UID from `since` on (no later than it was revoked
   * already).
   *
   * @return whether that changed anything
   */
  synchronized boolean revoke(X509Certificate certificate, Instant since, int reason, String uid) {
    return revoke(
        certificate.getSerialNumber(), certificate.getNotAfter().toInstant(), since, reason, uid);
  }

  synchronized boolean revoke(
      BigInteger serial, Instant notAfter, Instant since, int reason, String uid) {
    var h = held.remove(serial);
    var before = revoked.get(serial);
    var jobUid = uid;
    if (jobUid.isEmpty() && h != null) {
      jobUid = h.jobUid;
    }
    if (jobUid.isEmpty() && before != null) {
      jobUid = before.jobUid;
    }
    if (before != null && !before.since.isAfter(since)) {
      if (h != null) {
        changed = true;
      }
      return false;
    }
    revoked.put(serial, new Revoked(serial, notAfter, since, reason, jobUid));
    changed = true;
    return true;
  }

  /**
   * Revoke every certificate of the job of that UID from `since` on: those it holds, and those
   * revoked later than that (a replaced certificate, within the switch delay).
   *
   * @return the serials revoked
   */
  synchronized List<BigInteger> revokeJob(String jobUid, Instant since, int reason) {
    var result = new ArrayList<BigInteger>();
    var heldByJob =
        held.values().stream().filter(h -> h.jobUid.equals(jobUid)).collect(Collectors.toList());
    for (var h : heldByJob) {
      if (revoke(h.serial, h.notAfter, since, reason, jobUid)) {
        result.add(h.serial);
      }
    }
    var later =
        revoked.values().stream()
            .filter(r -> r.jobUid.equals(jobUid) && r.since.isAfter(since))
            .collect(Collectors.toList());
    for (var r : later) {
      if (revoke(r.serial, r.notAfter, since, reason, jobUid)) {
        result.add(r.serial);
      }
    }
    return result;
  }

  /**
   * Revoke, from `since` on, every certificate that the job of that UID holds but the one of serial
   * `keep` (none: all): it has a new one.
   *
   * @return the serials revoked
   */
  synchronized List<BigInteger> supersede(String jobUid, BigInteger keep, Instant since) {
    var others =
        held.values().stream()
            .filter(h -> h.jobUid.equals(jobUid) && !h.serial.equals(keep))
            .collect(Collectors.toList());
    var result = new ArrayList<BigInteger>();
    for (var h : others) {
      if (revoke(h.serial, h.notAfter, since, SUPERSEDED, jobUid)) {
        result.add(h.serial);
      }
    }
    return result;
  }

  /**
   * The UIDs of the jobs that hold a certificate, or have one whose revocation is still to come
   * (after `now`).
   */
  synchronized Set<String> jobUids(Instant now) {
    var result = held.values().stream().map(h -> h.jobUid).collect(Collectors.toSet());
    revoked.values().stream()
        .filter(r -> !r.jobUid.isEmpty() && r.since.isAfter(now))
        .forEach(r -> result.add(r.jobUid));
    return result;
  }

  /** Whether the certificate is known: held, or revoked. */
  synchronized boolean isHeldOrRevoked(BigInteger serial) {
    return held.containsKey(serial) || revoked.containsKey(serial);
  }

  /** Whether the certificate is revoked, from whenever. */
  synchronized boolean isRevoked(BigInteger serial) {
    return revoked.containsKey(serial);
  }

  /** When the certificate is revoked from, if it is. */
  synchronized Instant revokedSince(BigInteger serial) {
    var r = revoked.get(serial);
    return r == null ? null : r.since;
  }

  /** The certificates revoked now, not expired: what the CRL lists, by serial. */
  synchronized List<DataPlaneCertificates.Revocation> effective(Instant now) {
    return revoked.values().stream()
        .filter(r -> !r.since.isAfter(now) && r.notAfter.plus(MARGIN).isAfter(now))
        .sorted(Comparator.comparing(r -> r.serial))
        .map(r -> new DataPlaneCertificates.Revocation(r.serial, r.since, r.reason))
        .collect(Collectors.toList());
  }

  /**
   * Forget the certificates that expired: those held, and those revoked (once the margin passed).
   *
   * @return whether that changed anything
   */
  synchronized boolean expire(Instant now) {
    var before = held.size() + revoked.size();
    held.values().removeIf(h -> !h.notAfter.isAfter(now));
    revoked.values().removeIf(r -> !r.notAfter.plus(MARGIN).isAfter(now));
    if (held.size() + revoked.size() != before) {
      changed = true;
      return true;
    }
    return false;
  }

  /** The number of the next CRL: greater than every one before, and than `atLeast`. */
  synchronized BigInteger nextCrlNumber(BigInteger atLeast) {
    crlNumber = crlNumber.max(atLeast).add(BigInteger.ONE);
    changed = true;
    return crlNumber;
  }

  /** The number of the last CRL. */
  synchronized BigInteger crlNumber() {
    return crlNumber;
  }

  /**
   * A CRL number of the CA seen (a CRL it signed, published by an earlier controller): the next
   * CRL's is greater (the PEs that read it refuse a lower one). Out of range: ignored.
   */
  synchronized void raiseCrlNumber(BigInteger number) {
    if (number.compareTo(crlNumber) > 0 && number.compareTo(MAX_CRL_NUMBER) <= 0) {
      crlNumber = number;
      changed = true;
    }
  }

  /**
   * Take what a CRL of the CA lists, published by an earlier controller, that this has not (its
   * ledger could not be written since): revoked from the CRL's revocation date. The CRL has not the
   * certificates' expiry: an entry stays `lifetime` after its revocation date (an upper bound of a
   * certificate's validity left when it was revoked), no later than `cap` (the CA's expiry); one
   * past that already is not taken.
   *
   * @return how many certificates it adds
   */
  synchronized int absorb(X509CRL crl, Duration lifetime, Instant cap, Instant now) {
    var entries = crl.getRevokedCertificates();
    if (entries == null) {
      return 0;
    }
    int added = 0;
    for (var entry : entries) {
      var serial = entry.getSerialNumber();
      var since = entry.getRevocationDate().toInstant();
      var before = revoked.get(serial);
      if (before != null && !before.since.isAfter(since)) {
        continue;
      }
      var notAfter = since.plus(lifetime);
      if (notAfter.isAfter(cap)) {
        notAfter = cap;
      }
      if (before != null) {
        notAfter = before.notAfter;
      }
      if (!notAfter.plus(MARGIN).isAfter(now)) {
        continue;
      }
      var reason = entry.getRevocationReason();
      if (revoke(serial, notAfter, since, reason == null ? 0 : reason.ordinal(), "")) {
        added++;
      }
    }
    return added;
  }

  /** Whether it changed since this was last called (it is to be kept again). */
  synchronized boolean takeChanged() {
    var result = changed;
    changed = false;
    return result;
  }

  synchronized void markChanged() {
    changed = true;
  }

  /** Forget everything: a new CA. */
  synchronized void clear() {
    held.clear();
    revoked.clear();
    crlNumber = BigInteger.ZERO;
    changed = true;
  }

  /**
   * As gzipped JSON, for the CA's secret: {"v":2,"crlNumber":"<decimal>","held":[[serial (hex),
   * notAfter (epoch seconds), job name, job UID]...],"revoked":[[serial, notAfter, since, reason,
   * job UID]...]}. Deterministic: the same ledger, the same bytes.
   */
  synchronized byte[] toBytes() {
    var root = MAPPER.createObjectNode();
    root.put("v", VERSION);
    root.put("crlNumber", crlNumber.toString());
    ArrayNode heldNode = root.putArray("held");
    for (var h : held.values()) {
      heldNode
          .addArray()
          .add(h.serial.toString(16))
          .add(h.notAfter.getEpochSecond())
          .add(h.jobName)
          .add(h.jobUid);
    }
    ArrayNode revokedNode = root.putArray("revoked");
    for (var r : revoked.values()) {
      revokedNode
          .addArray()
          .add(r.serial.toString(16))
          .add(r.notAfter.getEpochSecond())
          .add(r.since.getEpochSecond())
          .add(r.reason)
          .add(r.jobUid);
    }
    try {
      var out = new ByteArrayOutputStream();
      try (var gzip = new GZIPOutputStream(out)) {
        gzip.write(MAPPER.writeValueAsBytes(root));
      }
      return out.toByteArray();
    } catch (IOException e) {
      throw new IllegalStateException(e);
    }
  }

  /**
   * Take what the CA's secret has (replacing what this has). A CRL number out of range (RFC 5280:
   * positive, at most 20 octets) counts as none. Read at most MAX_INFLATED bytes once inflated.
   *
   * @return whether its CRL number was out of range
   * @throws IllegalArgumentException if it is not a ledger
   */
  synchronized boolean load(byte[] bytes) {
    JsonNode root;
    try (var gzip = new GZIPInputStream(new ByteArrayInputStream(bytes))) {
      var json = gzip.readNBytes(MAX_INFLATED + 1);
      if (json.length > MAX_INFLATED) {
        throw new IllegalArgumentException(
            "larger than " + MAX_INFLATED / (1024 * 1024) + " MiB once inflated");
      }
      root = MAPPER.readTree(new String(json, StandardCharsets.UTF_8));
    } catch (JsonProcessingException e) {
      throw new IllegalArgumentException("not JSON", e);
    } catch (IOException e) {
      throw new IllegalArgumentException("not gzipped: " + e.getMessage(), e);
    }
    if (root == null || !root.isObject() || root.path("v").asInt(0) != VERSION) {
      throw new IllegalArgumentException("not a ledger of version " + VERSION);
    }
    var newHeld = new LinkedHashMap<BigInteger, Held>();
    var newRevoked = new LinkedHashMap<BigInteger, Revoked>();
    BigInteger number;
    try {
      number = new BigInteger(root.path("crlNumber").asText("0"));
      for (var n : root.path("held")) {
        var serial = new BigInteger(n.path(0).asText(), 16);
        newHeld.put(
            serial,
            new Held(
                serial,
                Instant.ofEpochSecond(n.path(1).asLong()),
                n.path(2).asText(""),
                n.path(3).asText("")));
      }
      for (var n : root.path("revoked")) {
        var serial = new BigInteger(n.path(0).asText(), 16);
        newRevoked.put(
            serial,
            new Revoked(
                serial,
                Instant.ofEpochSecond(n.path(1).asLong()),
                Instant.ofEpochSecond(n.path(2).asLong()),
                n.path(3).asInt(0),
                n.path(4).asText("")));
      }
    } catch (NumberFormatException e) {
      throw new IllegalArgumentException("not a ledger: " + e.getMessage(), e);
    }
    var outOfRange = number.signum() < 0 || number.compareTo(MAX_CRL_NUMBER) > 0;
    held.clear();
    held.putAll(newHeld);
    revoked.clear();
    revoked.putAll(newRevoked);
    crlNumber = outOfRange ? BigInteger.ZERO : number;
    changed = outOfRange;
    return outOfRange;
  }

  /** The serials of the certificates that the job holds (tests, logs). */
  synchronized Set<BigInteger> heldBy(String jobUid) {
    var result = new HashSet<BigInteger>();
    held.values().stream().filter(h -> h.jobUid.equals(jobUid)).forEach(h -> result.add(h.serial));
    return result;
  }

  /** The certificates held, by serial (tests). */
  synchronized int heldCount() {
    return held.size();
  }

  /** The certificates revoked, effective or not (tests). */
  synchronized int revokedCount() {
    return revoked.size();
  }
}
