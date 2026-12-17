/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.ibm.streams.controller.instance.rest;

import javax.ws.rs.client.ClientRequestFilter;
import javax.ws.rs.core.HttpHeaders;

/** The token of the REST API in the tests, and a client filter that sends it. */
public final class TestApiToken {

  /** Every character a bearer token may have. */
  public static final String VALUE = "Test-token_0123456789.abcXYZ~+/==";

  public static final ApiToken TOKEN = ApiToken.of(VALUE);

  /** Sends {@code Authorization: Bearer <VALUE>} with every request of a client. */
  public static final ClientRequestFilter BEARER =
      request -> request.getHeaders().putSingle(HttpHeaders.AUTHORIZATION, "Bearer " + VALUE);

  private TestApiToken() {}
}
