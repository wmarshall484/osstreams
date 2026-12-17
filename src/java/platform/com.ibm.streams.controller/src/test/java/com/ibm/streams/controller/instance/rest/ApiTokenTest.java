/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.ibm.streams.controller.instance.rest;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public class ApiTokenTest {

  private static final String VALUE = TestApiToken.VALUE;

  /* Only bearer tokens (RFC 6750): nothing that could break or extend a header. */
  @Test
  public void syntax() {
    for (var bad :
        new String[] {
          null,
          "",
          "   ",
          "\n",
          "abc def",
          "abc\r\nX-Injected: 1",
          "abc\ndef",
          "abc,def",
          "a=b",
          "\"abc\"",
          "abcé"
        }) {
      var e =
          assertThrows(String.valueOf(bad), IllegalArgumentException.class, () -> ApiToken.of(bad));
      if (bad != null && !bad.isBlank()) {
        assertFalse(e.getMessage(), e.getMessage().contains(bad.strip()));
      }
    }
    ApiToken.of(VALUE);
    ApiToken.of("abc==");
    ApiToken.of("A");
  }

  /* White space around the token is ignored: a secret made from a file often ends with \n. */
  @Test
  public void whiteSpace() {
    assertTrue(ApiToken.of(VALUE + "\n").authorizes("Bearer " + VALUE));
    assertTrue(ApiToken.of("  " + VALUE + " \t\r\n").authorizes("Bearer " + VALUE));
  }

  @Test
  public void authorizes() {
    var token = ApiToken.of(VALUE);
    assertTrue(token.authorizes("Bearer " + VALUE));
    assertTrue(token.authorizes("bearer " + VALUE));
    assertTrue(token.authorizes("Bearer   " + VALUE + " "));
    assertFalse(token.authorizes(null));
    assertFalse(token.authorizes(""));
    assertFalse(token.authorizes(VALUE));
    assertFalse(token.authorizes("Bearer"));
    assertFalse(token.authorizes("Bearer "));
    assertFalse(token.authorizes("Basic " + VALUE));
    assertFalse(token.authorizes("Bearer " + VALUE + "x"));
    assertFalse(token.authorizes("Bearer " + VALUE.substring(0, VALUE.length() - 1)));
    assertFalse(token.authorizes("Bearer " + VALUE.toLowerCase()));
    assertFalse(token.authorizes("Bearer " + VALUE + ", Bearer " + VALUE));
  }

  @Test
  public void hidden() {
    assertFalse(ApiToken.of(VALUE).toString().contains(VALUE));
  }
}
