/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.ibm.streams.controller.bundle.oci;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;

import java.util.List;
import java.util.Map;
import org.junit.Test;

public class AuthChallengeTest {

  @Test
  public void dockerHub() {
    var challenges =
        AuthChallenge.parse(
            "Bearer realm=\"https://auth.docker.io/token\",service=\"registry.docker.io\","
                + "scope=\"repository:library/ubuntu:pull\"");
    assertEquals(1, challenges.size());
    var c = challenges.get(0);
    assertEquals("bearer", c.scheme());
    assertEquals(
        Map.of(
            "realm", "https://auth.docker.io/token",
            "service", "registry.docker.io",
            "scope", "repository:library/ubuntu:pull"),
        c.params());
  }

  @Test
  public void severalChallengesAndHeaders() {
    var challenges =
        AuthChallenge.parse(
            List.of(
                "Basic realm=\"Registry Realm\", charset=UTF-8",
                "NEGOTIATE, bearer Realm=https://ghcr.io/token , Service = ghcr.io"));
    assertEquals(3, challenges.size());
    assertEquals("basic", challenges.get(0).scheme());
    assertEquals("Registry Realm", challenges.get(0).param("realm").get());
    assertEquals("UTF-8", challenges.get(0).param("charset").get());
    assertEquals("negotiate", challenges.get(1).scheme());
    assertEquals(Map.of(), challenges.get(1).params());
    assertEquals("bearer", challenges.get(2).scheme());
    assertEquals("https://ghcr.io/token", challenges.get(2).param("REALM").get());
    assertEquals("ghcr.io", challenges.get(2).param("service").get());
  }

  @Test
  public void quotedStrings() {
    var c =
        AuthChallenge.parse("Bearer realm=\"a \\\"quoted\\\" realm, with comma\",scope=\"\"")
            .get(0);
    assertEquals("a \"quoted\" realm, with comma", c.param("realm").get());
    assertEquals("", c.param("scope").get());
    assertFalse(c.param("service").isPresent());
  }

  @Test
  public void malformed() {
    assertEquals(List.of(), AuthChallenge.parse(""));
    assertEquals(List.of(), AuthChallenge.parse("  ,  "));
    assertEquals(List.of(), AuthChallenge.parse("realm=\"x\""));
    var c = AuthChallenge.parse("Bearer realm=\"unterminated");
    assertEquals("unterminated", c.get(0).param("realm").get());
  }
}
