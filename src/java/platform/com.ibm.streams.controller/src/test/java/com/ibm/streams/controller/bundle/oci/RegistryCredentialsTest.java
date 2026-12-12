/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.ibm.streams.controller.bundle.oci;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import java.nio.charset.StandardCharsets;
import java.util.Base64;
import org.junit.Test;

public class RegistryCredentialsTest {

  private static String auth(String pair) {
    return Base64.getEncoder().encodeToString(pair.getBytes(StandardCharsets.UTF_8));
  }

  private static RegistryCredentials lookup(String config, String url) {
    return RegistryCredentials.fromDockerConfig(
            config.getBytes(StandardCharsets.UTF_8), OciReference.parse(url))
        .orElse(null);
  }

  @Test
  public void authField() {
    var config =
        "{\"auths\":{\"registry.example.com\":{\"auth\":\"" + auth("robot:pa:ss") + "\"}}}";
    var c = lookup(config, "oci://registry.example.com/team/app:1");
    assertEquals("robot", c.username());
    assertEquals("Basic " + auth("robot:pa:ss"), c.basicAuthorization());
  }

  @Test
  public void usernameAndPasswordFields() {
    var config =
        "{\"auths\":{\"https://registry.example.com:5000/v2/\":"
            + "{\"username\":\"u\",\"password\":\"p\",\"auth\":\""
            + auth("x:y")
            + "\"}}}";
    var c = lookup(config, "oci://registry.example.com:5000/app:1");
    assertEquals("Basic " + auth("u:p"), c.basicAuthorization());
  }

  @Test
  public void dockerHubNames() {
    var config = "{\"auths\":{\"https://index.docker.io/v1/\":{\"auth\":\"" + auth("a:b") + "\"}}}";
    assertEquals("a", lookup(config, "oci://docker.io/user/app:1").username());
    assertEquals("a", lookup(config, "oci://registry-1.docker.io/user/app:1").username());
  }

  @Test
  public void hostAndPortMustMatch() {
    var config = "{\"auths\":{\"registry.example.com:5000\":{\"auth\":\"" + auth("a:b") + "\"}}}";
    assertEquals(null, lookup(config, "oci://registry.example.com/app:1"));
    assertEquals(null, lookup(config, "oci://registry.example.com:5001/app:1"));
    assertEquals(null, lookup(config, "oci://other.example.com:5000/app:1"));
    assertEquals("a", lookup(config, "oci://REGISTRY.example.com:5000/app:1").username());
  }

  @Test
  public void longestRepositoryPrefixWins() {
    var config =
        "{\"auths\":{"
            + "\"registry.example.com\":{\"auth\":\""
            + auth("all:1")
            + "\"},"
            + "\"registry.example.com/team\":{\"auth\":\""
            + auth("team:2")
            + "\"},"
            + "\"registry.example.com/team/app\":{\"auth\":\""
            + auth("app:3")
            + "\"}}}";
    assertEquals("app", lookup(config, "oci://registry.example.com/team/app:1").username());
    assertEquals("team", lookup(config, "oci://registry.example.com/team/other:1").username());
    assertEquals("all", lookup(config, "oci://registry.example.com/teams/app:1").username());
    assertEquals("all", lookup(config, "oci://registry.example.com/app:1").username());
  }

  @Test
  public void noEntry() {
    assertEquals(null, lookup("{\"auths\":{}}", "oci://registry.example.com/app:1"));
  }

  @Test
  public void invalidConfigurations() {
    var ref = "oci://registry.example.com/app:1";
    for (var config :
        new String[] {
          "not json",
          "{\"credsStore\":\"desktop\"}",
          "{\"auths\":{\"registry.example.com\":{\"auth\":\"%%%\"}}}",
          "{\"auths\":{\"registry.example.com\":{\"auth\":\"" + auth("nocolon") + "\"}}}",
          "{\"auths\":{\"registry.example.com\":{\"identitytoken\":\"t\"}}}"
        }) {
      var e = assertThrows(IllegalArgumentException.class, () -> lookup(config, ref));
      assertFalse(e.getMessage().isEmpty());
      if (config.contains("identitytoken")) {
        assertTrue(e.getMessage().contains("identity tokens are not supported"));
      }
    }
  }
}
