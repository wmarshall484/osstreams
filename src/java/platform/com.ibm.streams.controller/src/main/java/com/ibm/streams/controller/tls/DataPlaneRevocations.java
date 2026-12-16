/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.ibm.streams.controller.tls;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import java.math.BigInteger;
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

/**
 * What the controller knows to revoke of the data plane's certificates (see {@link DataPlaneTls}):
 * the certificates of the current CA that the jobs hold, by job, and those revoked that have not
 * expired yet. The CA's CRL lists the latter. It is kept in the CA's secret ({@link
 * DataPlaneTls#LEDGER_KEY}), so that a controller that starts revokes the certificates of the jobs
 * deleted while no controller ran, and goes on with the CRL's numbers.
 *
 * <p>A certificate is revoked from a given time on: at once for a deleted job, after the switch
 * delay for a certificate the controller replaced (the kubelet gives the PEs the new one meanwhile,
 * and they present the old one until then). An entry leaves the CRL once its certificate has
 * expired (and the few minutes by which the clocks of the nodes may differ).
 */
final class DataPlaneRevocations {

  private static final ObjectMapper MAPPER = new ObjectMapper();

  /** RFC 5280 reason codes. */
  static final int SUPERSEDED = 4;

  static final int CESSATION_OF_OPERATION = 5;

  /* How long after its certificate expired an entry stays: the clocks of the nodes differ. */
  private static final Duration MARGIN = DataPlaneCertificates.BACKDATE;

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

  /** A certificate revoked, from `since` on, until it expires. */
  static final class Revoked {
    final BigInteger serial;
    final Instant notAfter;
    final Instant since;
    final int reason;

    Revoked(BigInteger serial, Instant notAfter, Instant since, int reason) {
      this.serial = serial;
      this.notAfter = notAfter;
      this.since = since;
      this.reason = reason;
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
   * Revoke a certificate from `since` on (no later than it was revoked already).
   *
   * @return whether that changed anything
   */
  synchronized boolean revoke(X509Certificate certificate, Instant since, int reason) {
    return revoke(
        certificate.getSerialNumber(), certificate.getNotAfter().toInstant(), since, reason);
  }

  synchronized boolean revoke(BigInteger serial, Instant notAfter, Instant since, int reason) {
    held.remove(serial);
    var before = revoked.get(serial);
    if (before != null && !before.since.isAfter(since)) {
      return false;
    }
    revoked.put(serial, new Revoked(serial, notAfter, since, reason));
    changed = true;
    return true;
  }

  /**
   * Revoke every certificate that the job of that UID holds, from `since` on.
   *
   * @return the serials revoked
   */
  synchronized List<BigInteger> revokeJob(String jobUid, Instant since, int reason) {
    var serials =
        held.values().stream().filter(h -> h.jobUid.equals(jobUid)).collect(Collectors.toList());
    var result = new ArrayList<BigInteger>();
    for (var h : serials) {
      if (revoke(h.serial, h.notAfter, since, reason)) {
        result.add(h.serial);
      }
    }
    return result;
  }

  /** The UIDs of the jobs that hold a certificate. */
  synchronized Set<String> jobUids() {
    return held.values().stream().map(h -> h.jobUid).collect(Collectors.toSet());
  }

  /** Whether the certificate is known: held, or revoked. */
  synchronized boolean isHeldOrRevoked(BigInteger serial) {
    return held.containsKey(serial) || revoked.containsKey(serial);
  }

  /** Whether the certificate is revoked, from whenever. */
  synchronized boolean isRevoked(BigInteger serial) {
    return revoked.containsKey(serial);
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

  /** As JSON, for the CA's secret. */
  synchronized String toJson() {
    var root = MAPPER.createObjectNode();
    root.put("crlNumber", crlNumber.toString());
    ArrayNode heldNode = root.putArray("held");
    for (var h : held.values()) {
      var n = heldNode.addObject();
      n.put("serial", h.serial.toString(16));
      n.put("notAfter", h.notAfter.getEpochSecond());
      n.put("job", h.jobName);
      n.put("uid", h.jobUid);
    }
    ArrayNode revokedNode = root.putArray("revoked");
    for (var r : revoked.values()) {
      var n = revokedNode.addObject();
      n.put("serial", r.serial.toString(16));
      n.put("notAfter", r.notAfter.getEpochSecond());
      n.put("since", r.since.getEpochSecond());
      n.put("reason", r.reason);
    }
    try {
      return MAPPER.writeValueAsString(root);
    } catch (JsonProcessingException e) {
      throw new IllegalStateException(e);
    }
  }

  /**
   * Take what the CA's secret has (replacing what this has).
   *
   * @throws IllegalArgumentException if it is not a ledger
   */
  synchronized void load(String json) {
    JsonNode root;
    try {
      root = MAPPER.readTree(json);
    } catch (JsonProcessingException e) {
      throw new IllegalArgumentException("not JSON", e);
    }
    if (root == null || !root.isObject()) {
      throw new IllegalArgumentException("not a ledger");
    }
    var newHeld = new LinkedHashMap<BigInteger, Held>();
    var newRevoked = new LinkedHashMap<BigInteger, Revoked>();
    BigInteger number;
    try {
      number = new BigInteger(root.path("crlNumber").asText("0"));
      for (var n : root.path("held")) {
        var serial = new BigInteger(n.path("serial").asText(), 16);
        newHeld.put(
            serial,
            new Held(
                serial,
                Instant.ofEpochSecond(n.path("notAfter").asLong()),
                n.path("job").asText(""),
                n.path("uid").asText("")));
      }
      for (var n : root.path("revoked")) {
        var serial = new BigInteger(n.path("serial").asText(), 16);
        newRevoked.put(
            serial,
            new Revoked(
                serial,
                Instant.ofEpochSecond(n.path("notAfter").asLong()),
                Instant.ofEpochSecond(n.path("since").asLong()),
                n.path("reason").asInt(0)));
      }
    } catch (NumberFormatException e) {
      throw new IllegalArgumentException("not a ledger: " + e.getMessage(), e);
    }
    held.clear();
    held.putAll(newHeld);
    revoked.clear();
    revoked.putAll(newRevoked);
    crlNumber = number.max(BigInteger.ZERO);
    changed = false;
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
