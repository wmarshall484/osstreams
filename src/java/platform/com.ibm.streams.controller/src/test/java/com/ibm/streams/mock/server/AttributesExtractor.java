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

package com.ibm.streams.mock.server;

import static io.fabric8.mockwebserver.crud.AttributeType.EXISTS;
import static io.fabric8.mockwebserver.crud.AttributeType.NOT_EXISTS;
import static io.fabric8.mockwebserver.crud.AttributeType.WITHOUT;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.fabric8.kubernetes.api.model.GenericKubernetesResource;
import io.fabric8.kubernetes.api.model.HasMetadata;
import io.fabric8.mockwebserver.crud.Attribute;
import io.fabric8.mockwebserver.crud.AttributeSet;
import io.fabric8.mockwebserver.crud.AttributeType;
import java.net.URI;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/*
 * Extracts the attributes the mock server indexes resources and queries by: kind (singular), name,
 * namespace and labels. This is the attribute model of the kubernetes-server-mock 4.x extractor
 * this server was written against (the 6.x+ extractor keys resources by plural, API group and
 * version instead), with the Streams custom resource kinds mapped to their CRD singular names.
 */
public class AttributesExtractor {

  private static final Logger LOGGER = LoggerFactory.getLogger(AttributesExtractor.class);

  public static final String KIND = "kind";
  public static final String NAME = "name";
  public static final String NAMESPACE = "namespace";

  private static final String LABEL_KEY_PREFIX = "labels:";
  private static final String FIELD_KEY_PREFIX = "fields:";

  private static final Pattern PATTERN =
      Pattern.compile(
          "/o?api(s/[a-zA-Z0-9-_.]+)?"
              + "(/(?<version>[a-zA-Z0-9-_]+))?"
              + "(/namespaces/(?<namespace>[^/]+))?"
              + "/(?<kind>[^/?]+)"
              + "(/(?<name>[^/?]+))?"
              + "(/(status|scale))?"
              + "[^ /]*");

  private static final String KEY_GROUP = "(?<key>[a-zA-Z0-9-_./]+)";
  private static final String VALUE_GROUP = "(?<value>[a-zA-Z0-9-_.]+)";
  private static final Pattern LABEL_EQUALITY =
      Pattern.compile(KEY_GROUP + "(==|(?<!!)=)" + VALUE_GROUP);
  private static final Pattern LABEL_NOT_EQUALITY =
      Pattern.compile(KEY_GROUP + "(!=)" + VALUE_GROUP);
  private static final Pattern LABEL_EXISTS = Pattern.compile(KEY_GROUP);
  private static final Pattern LABEL_NOT_EXISTS = Pattern.compile("!" + KEY_GROUP);

  private final ObjectMapper mapper = new ObjectMapper();

  /*
   * Attributes of a request path: kind, namespace, name, and the label selector of the query.
   */
  public AttributeSet fromPath(String s) {
    if (s == null || s.isEmpty()) {
      return new AttributeSet();
    }
    var uri = URI.create(s.startsWith("/") ? s : "/" + s);
    var m = PATTERN.matcher(uri.getRawPath());
    if (!m.matches()) {
      return new AttributeSet();
    }
    var set =
        AttributeSet.merge(
            extract(m),
            extractLabelSelector(uri.getRawQuery()),
            extractFieldSelector(uri.getRawQuery()));
    LOGGER.debug("fromPath {} : {}", s, set);
    return set;
  }

  /*
   * Attributes of a resource body.
   */
  public AttributeSet fromResource(String s) {
    if (s == null || s.isEmpty()) {
      return new AttributeSet();
    }
    try {
      var resource = mapper.readValue(s, GenericKubernetesResource.class);
      var attrs = extract(resource);
      /* The type of a secret, for a field selector on it. */
      var type = resource.getAdditionalProperties().get("type");
      if (type instanceof String) {
        attrs = attrs.add(new Attribute(FIELD_KEY_PREFIX + "type", (String) type));
      }
      return attrs;
    } catch (Exception e) {
      return new AttributeSet();
    }
  }

  /*
   * Attributes of a query: a request path.
   */
  public AttributeSet extract(String path) {
    return fromPath(path);
  }

  public AttributeSet extract(HasMetadata o) {
    var attrs = new AttributeSet();
    LOGGER.debug(o.toString());
    /*
     * Extract the kind attribute.
     */
    if (!isNullOrEmpty(o.getKind())) {
      String value = o.getKind().toLowerCase(Locale.ROOT);
      if (o.getApiVersion().startsWith("streams.ibm.com")) {
        switch (value) {
          case "export":
            value = "streamsexport";
            break;
          case "import":
            value = "streamsimport";
            break;
          case "hostpool":
            value = "streamshostpool";
            break;
          case "job":
            value = "streamsjob";
            break;
          case "processingelement":
            value = "streamspe";
            break;
          case "consistentregionoperator":
            value = "streamscro";
            break;
          case "testsuite":
            value = "streamsts";
            break;
          case "consistentregion":
            value = "streamscr";
            break;
          case "parallelregion":
            value = "streamspr";
            break;
        }
      }
      attrs = attrs.add(new Attribute(KIND, value));
    }
    /*
     * Extract the name attribute.
     */
    if (!isNullOrEmpty(o.getMetadata().getName())) {
      attrs = attrs.add(new Attribute(NAME, o.getMetadata().getName()));
    }
    /*
     * Extract the namespace attribute.
     */
    if (!isNullOrEmpty(o.getMetadata().getNamespace())) {
      attrs = attrs.add(new Attribute(NAMESPACE, o.getMetadata().getNamespace()));
    }
    /*
     * Extract the labels attribute.
     */
    if (o.getMetadata().getLabels() != null) {
      for (Map.Entry<String, String> label : o.getMetadata().getLabels().entrySet()) {
        AttributeType type = AttributeType.WITH;
        if (label.getKey().equals("streams.ibm.com/generation")) {
          type = EXISTS;
        }
        attrs = attrs.add(new Attribute(LABEL_KEY_PREFIX + label.getKey(), label.getValue(), type));
      }
    }
    /*
     * Return the attributes.
     */
    LOGGER.debug(attrs.toString());
    return attrs;
  }

  private static boolean isNullOrEmpty(String s) {
    return s == null || s.isEmpty();
  }

  private static AttributeSet extract(Matcher m) {
    var attributes = new AttributeSet();
    var kind = m.group(KIND);
    if (!isNullOrEmpty(kind)) {
      /*
       * Poor man's singular, as in the 4.x extractor.
       */
      if (kind.endsWith("ses")) {
        kind = kind.substring(0, kind.length() - 2);
      } else if (kind.equalsIgnoreCase("PodSecurityPolicies")
          || kind.equalsIgnoreCase("NetworkPolicies")) {
        kind = kind.substring(0, kind.length() - 3) + "y";
      } else if (kind.equalsIgnoreCase("securityContextConstraints")
          || kind.equalsIgnoreCase("endpoints")) {
        // Not a plural.
      } else if (kind.endsWith("s")) {
        kind = kind.substring(0, kind.length() - 1);
      }
      attributes = attributes.add(new Attribute(KIND, kind));
    }
    var namespace = m.group(NAMESPACE);
    if (!isNullOrEmpty(namespace)) {
      attributes = attributes.add(new Attribute(NAMESPACE, namespace));
    }
    var name = m.group(NAME);
    if (!isNullOrEmpty(name)) {
      attributes = attributes.add(new Attribute(NAME, name));
    }
    return attributes;
  }

  private static AttributeSet extractLabelSelector(String query) {
    var attributes = new AttributeSet();
    if (query == null) {
      return attributes;
    }
    for (var param : query.split("&")) {
      var kv = param.split("=", 2);
      if (kv.length != 2 || !kv[0].equals("labelSelector")) {
        continue;
      }
      var selector = URLDecoder.decode(kv[1], StandardCharsets.UTF_8);
      for (var requirement : selector.split(",")) {
        var label = parseLabel(requirement);
        if (label != null) {
          attributes = attributes.add(label);
        } else {
          LOGGER.warn("Ignoring unsupported label requirement: {}", requirement);
        }
      }
    }
    return attributes;
  }

  /*
   * The field selector of a query, as the API server has it for secrets: metadata.name and type,
   * with = or ==.
   */
  private static AttributeSet extractFieldSelector(String query) {
    var attributes = new AttributeSet();
    if (query == null) {
      return attributes;
    }
    for (var param : query.split("&")) {
      var kv = param.split("=", 2);
      if (kv.length != 2 || !kv[0].equals("fieldSelector")) {
        continue;
      }
      var selector = URLDecoder.decode(kv[1], StandardCharsets.UTF_8);
      for (var requirement : selector.split(",")) {
        var parts = requirement.split("==?", 2);
        if (parts.length != 2 || parts[0].endsWith("!")) {
          LOGGER.warn("Ignoring unsupported field requirement: {}", requirement);
          continue;
        }
        var key = parts[0].trim();
        var value = parts[1].trim();
        if (key.equals("metadata.name")) {
          attributes = attributes.add(new Attribute(NAME, value));
        } else if (key.equals("metadata.namespace")) {
          attributes = attributes.add(new Attribute(NAMESPACE, value));
        } else if (key.equals("type")) {
          attributes = attributes.add(new Attribute(FIELD_KEY_PREFIX + "type", value));
        } else {
          LOGGER.warn("Ignoring unsupported field requirement: {}", requirement);
        }
      }
    }
    return attributes;
  }

  private static Attribute parseLabel(String label) {
    var m = LABEL_EQUALITY.matcher(label);
    if (m.matches()) {
      return new Attribute(LABEL_KEY_PREFIX + m.group("key"), m.group("value"));
    }
    m = LABEL_NOT_EQUALITY.matcher(label);
    if (m.matches()) {
      return new Attribute(LABEL_KEY_PREFIX + m.group("key"), m.group("value"), WITHOUT);
    }
    m = LABEL_EXISTS.matcher(label);
    if (m.matches()) {
      return new Attribute(LABEL_KEY_PREFIX + m.group("key"), "", EXISTS);
    }
    m = LABEL_NOT_EXISTS.matcher(label);
    if (m.matches()) {
      return new Attribute(LABEL_KEY_PREFIX + m.group("key"), "", NOT_EXISTS);
    }
    return null;
  }
}
