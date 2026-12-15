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
 * the job's secret, and forgets it when the job is deleted. Entries are kept by job name and UID: a
 * later job of the same name has its own, and registering one never evicts another's.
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
    private final String secretName;

    Entry(String jobName, String jobUid, String digest, String stamp, String secretName) {
      this.jobName = jobName;
      this.jobUid = jobUid;
      this.digest = digest;
      this.stamp = stamp;
      this.secretName = secretName;
    }

    public String getJobName() {
      return jobName;
    }

    public String getJobUid() {
      return jobUid;
    }

    /**
     * What the pods and deployments that get this token are stamped with (JobTokens): it changes
     * when the job gets another token, or its value changes.
     */
    public String getStamp() {
      return stamp;
    }

    /** The secret of the token, which the pods refer to. */
    public String getSecretName() {
      return secretName;
    }

    /** Never the token, nor its digest. */
    @Override
    public String toString() {
      return "JobToken[" + jobName + "]";
    }
  }

  /* Guarded by this. Keyed by key(job name, UID) and by digest. */
  private final Map<String, Entry> byJob = new HashMap<>();
  private final Map<String, Entry> byDigest = new HashMap<>();

  private static String key(String jobName, String jobUid) {
    return jobName + "\0" + jobUid;
  }

  private static String digest(String token) {
    return HexFormat.of().formatHex(ApiToken.sha256(token.strip()));
  }

  /** Register the token of a job (tests: no secret). */
  public void register(String jobName, String jobUid, String token, String stamp) {
    register(jobName, jobUid, token, stamp, null);
  }

  /**
   * Register the token of a job, in place of the one it had.
   *
   * @param jobName the job
   * @param jobUid its UID
   * @param token its token (a valid bearer token: ApiToken.of); only its digest is kept
   * @param stamp what its pods are stamped with
   * @param secretName the secret of the token
   */
  public synchronized void register(
      String jobName, String jobUid, String token, String stamp, String secretName) {
    ApiToken.of(token);
    var entry =
        new Entry(
            Objects.requireNonNull(jobName),
            Objects.requireNonNull(jobUid),
            digest(token),
            Objects.requireNonNull(stamp),
            secretName);
    var previous = byJob.put(key(jobName, jobUid), entry);
    if (previous != null) {
      byDigest.remove(previous.digest);
    }
    var other = byDigest.put(entry.digest, entry);
    if (other != null && other != previous) {
      /* The same token for two jobs (never issued so): the other loses it. */
      byJob.remove(key(other.jobName, other.jobUid));
    }
  }

  /** Forget the token of the job of that name and UID (not a later job of that name). */
  public synchronized void forget(String jobName, String jobUid) {
    var entry = byJob.remove(key(jobName, jobUid));
    if (entry != null) {
      byDigest.remove(entry.digest);
    }
  }

  /** The job's token, if the registry has the one of that UID. */
  public synchronized Optional<Entry> get(String jobName, String jobUid) {
    return Optional.ofNullable(byJob.get(key(jobName, jobUid)));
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
