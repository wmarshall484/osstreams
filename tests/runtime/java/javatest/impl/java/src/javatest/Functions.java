// SPDX-License-Identifier: Apache-2.0
package javatest;

import com.ibm.streams.function.model.Function;

/** Java functions that the application calls from C++ through JNI. */
public final class Functions {
  private Functions() {}

  /** s, n times, joined with dashes. */
  @Function(namespace = "javatest.functions", description = "s, n times, joined with dashes.")
  public static String joinRepeated(String s, int n) {
    StringBuilder b = new StringBuilder();
    for (int i = 0; i < n; i++) {
      if (i > 0) b.append('-');
      b.append(s);
    }
    return b.toString();
  }

  /** The sum of the values. */
  @Function(namespace = "javatest.functions", description = "The sum of the values.")
  public static long sumValues(int[] values) {
    long s = 0;
    for (int v : values) s += v;
    return s;
  }
}
