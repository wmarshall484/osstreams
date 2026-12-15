/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.ibm.streams.controller.instance.rest;

import java.util.HashMap;
import java.util.HexFormat;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

/**
 * The tokens of the jobs, as the controller's REST API knows them: the SHA-256 digest of each job's
 * token, never the token. JobTokens registers a job's token when it issues it or reads it back from
 * the job's secret, and forgets it when the job is deleted.
 *
 * <p>A presented token is looked up by its digest: what the lookup takes depends on the digest of
 * the presented token, which its sender cannot choose, not on how much of a job's token it shares.
 */
public class JobTokenRegistry {

  /** What the registry knows of a job's token. */
  public static final class Entry {

    private final String jobName;
    private final String jobUid;
    private final String digest;
    private final String stamp;

    Entry(String jobName, String jobUid, String digest, String stamp) {
      this.jobName = jobName;
      this.jobUid = jobUid;
      this.digest = digest;
      this.stamp = stamp;
    }

    public String getJobName() {
      return jobName;
    }

    public String getJobUid() {
      return jobUid;
    }

    /**
     * What the pods and deployments that get this token are stamped with (JobTokens): it changes
     * when the job gets another token.
     */
    public String getStamp() {
      return stamp;
    }

    /** Never the token, nor its digest. */
    @Override
    public String toString() {
      return "JobToken[" + jobName + "]";
    }
  }

  /* Guarded by this. */
  private final Map<String, Entry> byJob = new HashMap<>();
  private final Map<String, Entry> byDigest = new HashMap<>();

  private static String digest(String token) {
    return HexFormat.of().formatHex(ApiToken.sha256(token.strip()));
  }

  /**
   * Register the token of a job, in place of the one it had.
   *
   * @param jobName the job
   * @param jobUid its UID
   * @param token its token (a valid bearer token: ApiToken.of); only its digest is kept
   * @param stamp what its pods are stamped with
   */
  public synchronized void register(String jobName, String jobUid, String token, String stamp) {
    ApiToken.of(token);
    var entry =
        new Entry(
            Objects.requireNonNull(jobName),
            Objects.requireNonNull(jobUid),
            digest(token),
            Objects.requireNonNull(stamp));
    var previous = byJob.put(jobName, entry);
    if (previous != null) {
      byDigest.remove(previous.digest);
    }
    byDigest.put(entry.digest, entry);
  }

  /** Forget the token of the job, if it is the one of that UID (not a later job of that name). */
  public synchronized void forget(String jobName, String jobUid) {
    var entry = byJob.get(jobName);
    if (entry != null && entry.jobUid.equals(jobUid)) {
      byJob.remove(jobName);
      byDigest.remove(entry.digest);
    }
  }

  /** The job's token, if the registry has the one of that UID. */
  public synchronized Optional<Entry> get(String jobName, String jobUid) {
    return Optional.ofNullable(byJob.get(jobName)).filter(e -> e.jobUid.equals(jobUid));
  }

  /**
   * @param token a presented bearer token
   * @return the job whose token it is, if it is one's
   */
  public Optional<ApiPrincipal> authenticate(String token) {
    if (token == null || token.isBlank()) {
      return Optional.empty();
    }
    var digest = digest(token);
    synchronized (this) {
      return Optional.ofNullable(byDigest.get(digest))
          .map(e -> ApiPrincipal.job(e.jobName, e.jobUid));
    }
  }

  public synchronized int size() {
    return byJob.size();
  }

  public synchronized void clear() {
    byJob.clear();
    byDigest.clear();
  }
}
