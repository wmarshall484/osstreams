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

package com.ibm.streams.instance.sam;

import com.ibm.streams.platform.services.ObjectFactory;
import com.sun.xml.bind.marshaller.NamespacePrefixMapper;
import java.io.ByteArrayOutputStream;
import java.io.StringReader;
import java.io.UnsupportedEncodingException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Map;
import java.util.regex.Pattern;
import javax.xml.bind.JAXBContext;
import javax.xml.bind.JAXBElement;
import javax.xml.bind.JAXBException;
import javax.xml.bind.Marshaller;
import javax.xml.bind.Unmarshaller;
import javax.xml.transform.stream.StreamSource;

public class SAMXmlHelper<T> {

  private static JAXBContext jc = null;
  private static Unmarshaller unmarshaller = null;
  private static Marshaller marshaller = null;

  static synchronized JAXBContext initJc() throws JAXBException {
    if (jc == null) {
      jc = JAXBContext.newInstance(com.ibm.streams.platform.services.ObjectFactory.class);
      unmarshaller = jc.createUnmarshaller();
      marshaller = jc.createMarshaller();
      marshaller.setProperty(Marshaller.JAXB_FORMATTED_OUTPUT, Boolean.TRUE);
      marshaller.setProperty(NAMESPACE_PREFIX_MAPPER, new FixedPrefixes());
    }
    return jc;
  }

  private static final String NAMESPACE_PREFIX_MAPPER = "com.sun.xml.bind.namespacePrefixMapper";

  /*
   * The prefixes of the namespaces in the documents written here. Without them the JAXB runtime
   * numbers the prefixes in an order that can change from one JVM to the next: the same AADL,
   * whose SHA-256 is the content ID of its PE, came out with other bytes after a restart of the
   * controller, which then launched the PE again. These are the prefixes it gave most often.
   */
  private static final class FixedPrefixes extends NamespacePrefixMapper {
    private static final String STREAMS = "http://www.ibm.com/xmlns/prod/streams/";
    private static final Map<String, String> PREFIXES =
        Map.of(
            STREAMS + "application", "",
            STREAMS + "spl/tupleType", "ns2",
            STREAMS + "application/physical", "ns3",
            STREAMS + "application/augmented", "ns4",
            STREAMS + "runtime/utils", "ns5",
            STREAMS + "runtime/sam", "ns6",
            STREAMS + "runtime/utils/mr", "ns7");

    @Override
    public String getPreferredPrefix(
        String namespaceUri, String suggestion, boolean requirePrefix) {
      var prefix = PREFIXES.get(namespaceUri);
      if (prefix == null || (prefix.isEmpty() && requirePrefix)) {
        return suggestion;
      }
      return prefix;
    }
  }

  public static com.ibm.streams.platform.services.ObjectFactory newObjf() {
    return new ObjectFactory();
  }

  public String marshal(JAXBElement<T> obj) throws JAXBException, UnsupportedEncodingException {
    return sortRootNamespaceDeclarations(marshalAsBaos(obj).toString("UTF-8"));
  }

  private static final Pattern ATTRIBUTE =
      Pattern.compile("\\s+([^\\s=/>]+)\\s*=\\s*(\"[^\"]*\"|'[^']*')");

  /*
   * The JAXB runtime declares the namespaces of its context on the root element in an order that
   * can change from one JVM to the next, as it numbers their prefixes (see FixedPrefixes). Write
   * the root element's declarations in a fixed order: the default namespace first, then by prefix
   * (ns2, ns3, ..., ns10). The rest of the document is unchanged; a document already in that order
   * is returned as it is.
   */
  public static String sortRootNamespaceDeclarations(String xml) {
    var start = xml.indexOf('<');
    while (start >= 0
        && start + 1 < xml.length()
        && (xml.charAt(start + 1) == '?' || xml.charAt(start + 1) == '!')) {
      start = xml.indexOf('<', start + 1);
    }
    if (start < 0) {
      return xml;
    }
    var end = start + 1;
    var quote = (char) 0;
    for (; end < xml.length(); end++) {
      var c = xml.charAt(end);
      if (quote != 0) {
        if (c == quote) {
          quote = 0;
        }
      } else if (c == '"' || c == '\'') {
        quote = c;
      } else if (c == '>') {
        break;
      }
    }
    if (end >= xml.length()) {
      return xml;
    }
    var tag = xml.substring(start, end);
    var selfClosing = tag.endsWith("/");
    if (selfClosing) {
      tag = tag.substring(0, tag.length() - 1);
    }
    var matcher = ATTRIBUTE.matcher(tag);
    var nameEnd = tag.length();
    var declarations = new ArrayList<String[]>();
    var attributes = new ArrayList<String[]>();
    var position = -1;
    while (matcher.find()) {
      if (position < 0) {
        nameEnd = matcher.start();
      } else if (matcher.start() != position) {
        return xml;
      }
      position = matcher.end();
      var name = matcher.group(1);
      var attribute = new String[] {name, matcher.group(2)};
      if (name.equals("xmlns") || name.startsWith("xmlns:")) {
        declarations.add(attribute);
      } else {
        attributes.add(attribute);
      }
    }
    if (position >= 0 && !tag.substring(position).isBlank()) {
      return xml;
    }
    declarations.sort(
        Comparator.comparingInt((String[] a) -> a[0].length()).thenComparing(a -> a[0]));
    var sorted = new StringBuilder(tag.substring(0, nameEnd));
    for (var list : java.util.List.of(declarations, attributes)) {
      for (var attribute : list) {
        sorted.append(' ').append(attribute[0]).append('=').append(attribute[1]);
      }
    }
    if (selfClosing) {
      sorted.append('/');
    }
    return xml.substring(0, start) + sorted + xml.substring(end);
  }

  public ByteArrayOutputStream marshalAsBaos(JAXBElement<T> obj) throws JAXBException {
    synchronized (initJc()) {
      ByteArrayOutputStream baos = new ByteArrayOutputStream();
      marshaller.marshal(obj, baos);
      return baos;
    }
  }

  @SuppressWarnings("unchecked")
  public T unmarshal(String xmlstr) throws JAXBException {
    synchronized (initJc()) {
      JAXBElement<T> elem =
          (JAXBElement<T>) unmarshaller.unmarshal(new StreamSource(new StringReader(xmlstr)));
      return elem.getValue();
    }
  }
}
