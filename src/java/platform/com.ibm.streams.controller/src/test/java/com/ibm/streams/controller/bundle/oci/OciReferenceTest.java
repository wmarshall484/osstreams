/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.ibm.streams.controller.bundle.oci;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import java.nio.charset.StandardCharsets;
import org.junit.Test;

public class OciReferenceTest {

  private static final String DIGEST =
      "sha256:0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef";

  private static void invalid(String url, String reason) {
    var e = assertThrows(IllegalArgumentException.class, () -> OciReference.parse(url));
    assertTrue(e.getMessage(), e.getMessage().contains(reason));
  }

  @Test
  public void tag() {
    var ref = OciReference.parse("oci://registry.example.com/team/myapp:1.2.0");
    assertEquals("registry.example.com", ref.registry());
    assertEquals("registry.example.com", ref.apiHost());
    assertEquals("team/myapp", ref.repository());
    assertEquals("1.2.0", ref.tag());
    assertNull(ref.digest());
    assertEquals("1.2.0", ref.manifestReference());
    assertEquals("registry.example.com/team/myapp:1.2.0", ref.toString());
  }

  @Test
  public void digestAndPort() {
    var ref = OciReference.parse("OCI://Kind-Registry:5000/e2e/app@" + DIGEST);
    assertEquals("kind-registry:5000", ref.registry());
    assertEquals("e2e/app", ref.repository());
    assertNull(ref.tag());
    assertEquals(DIGEST, ref.digest().toString());
    assertEquals(DIGEST, ref.manifestReference());
    assertEquals("kind-registry:5000/e2e/app@" + DIGEST, ref.toString());
  }

  @Test
  public void tagAndDigest() {
    var ref = OciReference.parse("oci://localhost:5001/app:v1@" + DIGEST);
    assertEquals("app", ref.repository());
    assertEquals("v1", ref.tag());
    assertEquals(DIGEST, ref.manifestReference());
    assertEquals("localhost:5001/app:v1@" + DIGEST, ref.toString());
  }

  @Test
  public void addresses() {
    assertEquals("10.0.0.1:5000", OciReference.parse("oci://10.0.0.1:5000/a/b:c").registry());
    assertEquals("[::1]:5000", OciReference.parse("oci://[::1]:5000/a:c").registry());
  }

  @Test
  public void dockerHub() {
    assertEquals(
        "registry-1.docker.io", OciReference.parse("oci://docker.io/library/app:1").apiHost());
    assertEquals(
        "registry-1.docker.io", OciReference.parse("oci://index.docker.io/user/app:1").apiHost());
  }

  @Test
  public void isOci() {
    assertTrue(OciReference.isOci("oci://r/a:b"));
    assertTrue(OciReference.isOci("OCI://r/a:b"));
    assertFalse(OciReference.isOci("https://api.github.com/repos/a/b/contents/c.sab"));
    assertFalse(OciReference.isOci(null));
  }

  @Test
  public void invalidReferences() {
    invalid("https://registry.example.com/team/app:1", "not an oci:// URL");
    invalid("oci://registry.example.com", "expected oci://<registry>/<repository>:<tag>");
    invalid("oci:///team/app:1", "expected oci://");
    invalid("oci://registry.example.com/team/app", "no tag or digest");
    invalid("oci://registry.example.com/Team/App:1", "invalid repository");
    invalid("oci://registry.example.com/team//app:1", "invalid repository");
    invalid("oci://registry.example.com/team/app:", "invalid tag");
    invalid("oci://registry.example.com/team/app:-x", "invalid tag");
    invalid("oci://registry.example.com/team/app@sha256:abc", "invalid digest");
    invalid("oci://registry.example.com/team/app@md5:" + "0".repeat(32), "unsupported digest");
    invalid("oci://bad_host/team/app:1", "invalid registry");
    invalid("oci://registry.example.com/team/app:1?x=y", "invalid tag");
  }

  @Test
  public void defaultBundleNames() {
    var tag = OciReference.parse("oci://registry.example.com/team/myapp:1.2.0");
    var where =
        Digest.sha256("registry.example.com/team/myapp".getBytes(StandardCharsets.UTF_8)).hex();
    assertEquals("myapp-1.2.0-" + where.substring(0, 8) + ".sab", tag.defaultBundleName());
    /* The same last component and tag in another repository: another name. */
    var other = OciReference.parse("oci://registry.example.com/other/myapp:1.2.0");
    assertNotEquals(tag.defaultBundleName(), other.defaultBundleName());
    var digest = OciReference.parse("oci://registry.example.com/team/myapp:1.2.0@" + DIGEST);
    assertEquals("myapp-sha256-0123456789abcdef.sab", digest.defaultBundleName());
    assertTrue(tag.defaultBundleName().matches("[A-Za-z0-9._-]+"));
  }
}
