/*
 * Copyright 2021 IBM Corporation
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package com.ibm.streams.instance.sam.model;

import java.util.List;
import java.util.Map;
import java.util.Set;
import org.apache.commons.text.StringEscapeUtils;
import org.apache.commons.text.translate.CharSequenceTranslator;
import org.apache.commons.text.translate.NumericEntityEscaper;

public class ModelDumper {

  /**
   * XML 1.0 escaping that keeps the dump ASCII, as commons-lang 2 {@code escapeXml} did: the five
   * predefined entities, and numeric character references from U+007F up (commons-lang 2 started at
   * U+0080). Unlike commons-lang 2, characters that XML 1.0 does not allow are dropped, and a
   * supplementary character becomes one reference instead of one per surrogate.
   */
  private static final CharSequenceTranslator ESCAPE_XML =
      StringEscapeUtils.ESCAPE_XML10.with(NumericEntityEscaper.between(0x7f, Integer.MAX_VALUE));

  StringBuilder sb = new StringBuilder();
  private static int _indent = 0;

  /** Escape a string for an XML attribute value of the dump; {@code null} stays {@code null}. */
  public static String escapeXml(String s) {
    return ESCAPE_XML.translate(s);
  }

  public ModelDumper indent() {
    _indent += 2;
    return this;
  }

  public ModelDumper outdent() {
    _indent -= 2;
    return this;
  }

  public ModelDumper line(String s) {
    startLine(s);
    end();
    return this;
  }

  public ModelDumper startLine(String s) {
    for (int i = 0; i < _indent; ++i) {
      sb.append(" ");
    }
    sb.append(s);
    return this;
  }

  public ModelDumper append(String s) {
    sb.append(s);
    return this;
  }

  public <T> ModelDumper append(List<T> list) {
    for (T t : list) {
      sb.append(t.toString());
    }
    return this;
  }

  public <T> ModelDumper append(Set<T> s) {
    for (T t : s) {
      sb.append(t.toString());
    }
    return this;
  }

  public <K, V> ModelDumper append(Map<K, V> m) {
    Set<K> keys = m.keySet();
    for (K k : keys) {
      sb.append(m.get(k).toString());
    }
    return this;
  }

  public ModelDumper end() {
    sb.append("\n");
    return this;
  }

  @Override
  public String toString() {
    return sb.toString();
  }
}
