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

package com.ibm.streams.controller.instance.jobs;

import java.io.StringReader;
import java.io.StringWriter;
import java.math.BigInteger;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.SortedMap;
import java.util.TreeMap;
import java.util.TreeSet;
import javax.xml.parsers.DocumentBuilderFactory;
import javax.xml.transform.OutputKeys;
import javax.xml.transform.TransformerFactory;
import javax.xml.transform.dom.DOMSource;
import javax.xml.transform.stream.StreamResult;
import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.Node;
import org.xml.sax.InputSource;

/*
 * Decides whether a width change of a parallel region can keep the running PEs (a live scale-up,
 * LiveWidthChanges), from the AADLs the PEs run and the AADLs of the new generation. Pure: the
 * readiness of the PEs (their runtime, pods and stamps) is checked by the caller.
 *
 * A live change is all or nothing. It is possible only when every PE of the job is one of:
 *
 *   - NEW: in the new generation only, running channels of the region only;
 *   - UNCHANGED: the same AADL;
 *   - KEPT: only the max-channel values of the region differ (a channel that keeps running);
 *   - SPLIT: the new AADL has new output ports, appended, each a new channel of a round-robin
 *     splitter of the region, connected to NEW PEs only, and that splitter has these channels;
 *   - MERGE: its input ports have new static connections from NEW PEs only, and its operators new
 *     inter-PE connections from operators of NEW PEs only.
 *
 * and the region is a round-robin region whose operators are C++ operators fed only by its split
 * (directly or through operators of the same channel), in no other parallel region. Anything else
 * is a restart, with the reason.
 */
public final class WidthChangePlanner {

  private static final String RR = "RoundRobin";
  private static final String CPP = "SPL_CPlusPlus";

  public enum Role {
    NEW,
    UNCHANGED,
    KEPT,
    SPLIT,
    MERGE
  }

  /*
   * The result: the role of every PE, or why the change must be a restart.
   */
  public static final class Plan {
    private final SortedMap<BigInteger, Role> roles;
    private final String restartReason;

    private Plan(SortedMap<BigInteger, Role> roles, String restartReason) {
      this.roles = roles;
      this.restartReason = restartReason;
    }

    static Plan restart(String reason) {
      return new Plan(new TreeMap<>(), reason);
    }

    public boolean isLive() {
      return restartReason == null;
    }

    public String getRestartReason() {
      return restartReason;
    }

    public SortedMap<BigInteger, Role> getRoles() {
      return roles;
    }

    public SortedMap<BigInteger, Role> withRole(Role role) {
      var result = new TreeMap<BigInteger, Role>();
      roles.forEach(
          (k, v) -> {
            if (v == role) {
              result.put(k, v);
            }
          });
      return result;
    }
  }

  private WidthChangePlanner() {}

  /*
   * The operators of all the AADLs: operator index -> PE ID and element.
   */
  private static final class Op {
    final BigInteger pe;
    final Element element;
    final Document doc;

    Op(BigInteger pe, Element element, Document doc) {
      this.pe = pe;
      this.element = element;
      this.doc = doc;
    }
  }

  private static final class NotLive extends Exception {
    private static final long serialVersionUID = 1L;

    NotLive(String reason) {
      super(reason, null, false, false);
    }
  }

  /*
   * Plan the change of region regionIndex from fromWidth to toWidth channels. running: PE ID ->
   * AADL of the PEs as they run; target: PE ID -> AADL of the new generation.
   */
  public static Plan plan(
      BigInteger regionIndex,
      BigInteger fromWidth,
      BigInteger toWidth,
      Map<BigInteger, String> running,
      Map<BigInteger, String> target) {
    try {
      return doPlan(regionIndex.toString(), fromWidth, toWidth, running, target);
    } catch (NotLive e) {
      return Plan.restart(e.getMessage());
    } catch (Exception e) {
      return Plan.restart("the models of the PEs cannot be compared: " + e);
    }
  }

  private static Plan doPlan(
      String region,
      BigInteger fromWidth,
      BigInteger toWidth,
      Map<BigInteger, String> running,
      Map<BigInteger, String> target)
      throws Exception {
    if (toWidth.compareTo(fromWidth) <= 0) {
      throw new NotLive("the region narrows: narrowing is a restart");
    }
    var oldDocs = parseAll(running);
    var newDocs = parseAll(target);
    for (var pe : oldDocs.keySet()) {
      if (!newDocs.containsKey(pe)) {
        throw new NotLive("PE " + pe + " is not in the new generation");
      }
    }
    var oldOps = operators(oldDocs);
    var newOps = operators(newDocs);
    /*
     * The region: its operators, in no other parallel region, C++ only.
     */
    checkRegionOperators(region, oldOps, "running");
    checkRegionOperators(region, newOps, "new");
    /*
     * Its split: round-robin only.
     */
    int splitters = 0;
    for (var op : oldOps.values()) {
      for (var port : children(child(op.element, "outputPorts"), "outputPort")) {
        for (var splitter : children(port, "splitter")) {
          if (!region.equals(splitter.getAttribute("regionIndex"))) {
            continue;
          }
          splitters++;
          if (!RR.equals(splitter.getAttribute("kind"))) {
            throw new NotLive(
                "the region's split is "
                    + ("Hash".equals(splitter.getAttribute("kind"))
                        ? "partitioned (partitionBy)"
                        : splitter.getAttribute("kind"))
                    + ", not round-robin");
          }
          if (inRegion(op.element, region)) {
            throw new NotLive("an operator of the region splits into it");
          }
        }
      }
    }
    if (splitters == 0) {
      throw new NotLive("the region has no split (a parallel source)");
    }
    /*
     * Every input of an operator of the region comes from the region's split, or from an operator of
     * the same channel.
     */
    checkRegionInputs(region, oldOps);
    checkRegionInputs(region, newOps);
    /*
     * NEW PEs: the new channels only.
     */
    var newPes = new TreeSet<BigInteger>();
    var newPeOps = new HashSet<String>();
    for (var e : newDocs.entrySet()) {
      if (oldDocs.containsKey(e.getKey())) {
        continue;
      }
      newPes.add(e.getKey());
      for (var op : children(child(e.getValue().getDocumentElement(), "operInstances"), "operInstance")) {
        var pr = regionOf(op, region);
        if (pr == null) {
          throw new NotLive(
              "new PE " + e.getKey() + " runs operator " + op.getAttribute("name") + ", not of the region");
        }
        if (new BigInteger(pr.getAttribute("localChannelIndex")).compareTo(fromWidth) < 0) {
          throw new NotLive("new PE " + e.getKey() + " runs a channel that exists");
        }
        newPeOps.add(op.getAttribute("index"));
      }
    }
    if (newPes.isEmpty()) {
      throw new NotLive("the new channels do not have PEs of their own");
    }
    /*
     * Every other PE: one role.
     */
    var roles = new TreeMap<BigInteger, Role>();
    newPes.forEach(pe -> roles.put(pe, Role.NEW));
    for (var e : oldDocs.entrySet()) {
      var pe = e.getKey();
      var role =
          classify(
              pe, region, fromWidth, toWidth, e.getValue(), newDocs.get(pe), newPes, newPeOps);
      roles.put(pe, role);
    }
    if (roles.values().stream().noneMatch(r -> r == Role.SPLIT)) {
      throw new NotLive("no PE holds the region's split");
    }
    return new Plan(roles, null);
  }

  /*
   * The role of a PE that runs before and after the change.
   */
  private static Role classify(
      BigInteger pe,
      String region,
      BigInteger fromWidth,
      BigInteger toWidth,
      Document oldDoc,
      Document newDoc,
      Set<BigInteger> newPes,
      Set<String> newPeOps)
      throws Exception {
    var oldCopy = (Document) oldDoc.cloneNode(true);
    var newCopy = (Document) newDoc.cloneNode(true);
    var roles = new ArrayList<Role>();
    if (neutraliseMaxChannels(pe, region, fromWidth, oldCopy, toWidth, newCopy)) {
      roles.add(Role.KEPT);
    }
    if (neutraliseSplit(pe, region, fromWidth, oldCopy, newCopy, newPes, newPeOps)) {
      roles.add(Role.SPLIT);
    }
    if (neutraliseMerge(pe, newCopy, newPes, newPeOps)) {
      roles.add(Role.MERGE);
      checkNoEventTime(pe, newCopy, newDoc, newPeOps);
    }
    var oldText = canonical(oldCopy);
    var newText = canonical(newCopy);
    if (!oldText.equals(newText)) {
      throw new NotLive("the model of PE " + pe + " changes in ways a live change does not handle");
    }
    if (roles.size() > 1) {
      throw new NotLive("PE " + pe + " is " + String.join(" and ", roles.stream().map(Enum::name).toList()));
    }
    return roles.isEmpty() ? Role.UNCHANGED : roles.get(0);
  }

  /*
   * KEPT: the max-channel values of the region's operators, from fromWidth to toWidth. Returns
   * whether the PE has such operators.
   */
  private static boolean neutraliseMaxChannels(
      BigInteger pe,
      String region,
      BigInteger fromWidth,
      Document oldDoc,
      BigInteger toWidth,
      Document newDoc)
      throws NotLive {
    boolean found = false;
    for (var doc : List.of(oldDoc, newDoc)) {
      var width = doc == oldDoc ? fromWidth : toWidth;
      for (var op : children(child(doc.getDocumentElement(), "operInstances"), "operInstance")) {
        var pr = regionOf(op, region);
        if (pr == null) {
          continue;
        }
        found = true;
        for (var attr : List.of("localMaxChannels", "globalMaxChannels")) {
          if (!width.toString().equals(pr.getAttribute(attr))) {
            throw new NotLive("PE " + pe + " has " + attr + " " + pr.getAttribute(attr) + ", not " + width);
          }
          pr.setAttribute(attr, "0");
        }
      }
    }
    return found;
  }

  /*
   * SPLIT: drop the new output ports and the new channels of the region's splitters from the new
   * AADL. Returns whether there were any.
   */
  private static boolean neutraliseSplit(
      BigInteger pe,
      String region,
      BigInteger fromWidth,
      Document oldDoc,
      Document newDoc,
      Set<BigInteger> newPes,
      Set<String> newPeOps)
      throws NotLive {
    var oldPorts = children(child(oldDoc.getDocumentElement(), "outputPorts"), "outputPort");
    var oldIds = new HashSet<String>();
    oldPorts.forEach(p -> oldIds.add(p.getAttribute("id")));
    boolean found = false;
    var newPortsElement = child(newDoc.getDocumentElement(), "outputPorts");
    /*
     * The new output ports: appended, each a channel of a splitter, to NEW PEs only.
     */
    var added = new ArrayList<Element>();
    for (var port : children(newPortsElement, "outputPort")) {
      if (oldIds.contains(port.getAttribute("id"))) {
        continue;
      }
      if (Integer.parseInt(port.getAttribute("index")) < oldPorts.size()) {
        throw new NotLive("the output ports of PE " + pe + " are numbered again");
      }
      var conn = child(port, "operInstanceConnection");
      if (conn == null
          || conn.getAttribute("splitterIndex").isEmpty()
          || conn.getAttribute("channelIndex").isEmpty()) {
        throw new NotLive("PE " + pe + " has a new output port that is not a channel");
      }
      var statics = children(child(port, "staticConnections"), "staticConnection");
      if (statics.isEmpty()) {
        throw new NotLive("PE " + pe + " has a new output port without a connection");
      }
      for (var sc : statics) {
        if (!newPes.contains(new BigInteger(sc.getAttribute("peId")))) {
          throw new NotLive("PE " + pe + " has a new connection to a PE that is not new");
        }
      }
      added.add(port);
    }
    for (var port : added) {
      newPortsElement.removeChild(port);
      found = true;
    }
    /*
     * The new channels of the region's splitters.
     */
    for (var op : children(child(newDoc.getDocumentElement(), "operInstances"), "operInstance")) {
      for (var port : children(child(op, "outputPorts"), "outputPort")) {
        for (var splitter : children(port, "splitter")) {
          if (!region.equals(splitter.getAttribute("regionIndex"))) {
            continue;
          }
          for (var channel : children(splitter, "parallelChannel")) {
            if (new BigInteger(channel.getAttribute("index")).compareTo(fromWidth) < 0) {
              continue;
            }
            var conns = children(channel, "interPeConnection");
            if (conns.isEmpty() || !children(channel, "intraPeConnection").isEmpty()) {
              throw new NotLive("a new channel of the split in PE " + pe + " is not in a PE of its own");
            }
            for (var c : conns) {
              if (!newPeOps.contains(c.getAttribute("operInstanceIndex"))) {
                throw new NotLive("a new channel of the split in PE " + pe + " goes to a PE that is not new");
              }
            }
            splitter.removeChild(channel);
            found = true;
          }
        }
      }
    }
    if (found && added.isEmpty()) {
      throw new NotLive("the split in PE " + pe + " has new channels but no new output port");
    }
    return found;
  }

  /*
   * MERGE: drop the new static connections of the input ports and the new inter-PE connections of
   * the operators from the new AADL. Returns whether there were any.
   */
  private static boolean neutraliseMerge(
      BigInteger pe, Document newDoc, Set<BigInteger> newPes, Set<String> newPeOps) {
    boolean found = false;
    for (var port : children(child(newDoc.getDocumentElement(), "inputPorts"), "inputPort")) {
      var statics = child(port, "staticConnections");
      for (var sc : children(statics, "staticConnection")) {
        if (newPes.contains(new BigInteger(sc.getAttribute("peId")))) {
          statics.removeChild(sc);
          found = true;
        }
      }
    }
    for (var op : children(child(newDoc.getDocumentElement(), "operInstances"), "operInstance")) {
      for (var port : children(child(op, "inputPorts"), "inputPort")) {
        for (var c : children(port, "interPeConnection")) {
          if (newPeOps.contains(c.getAttribute("operInstanceIndex"))) {
            port.removeChild(c);
            found = true;
          }
        }
      }
    }
    return found;
  }

  /*
   * A merge whose receiving operator keeps watermarks per connection (event time) cannot take a new
   * connection while it runs.
   */
  private static void checkNoEventTime(
      BigInteger pe, Document neutralised, Document newDoc, Set<String> newPeOps) throws NotLive {
    for (var op : children(child(newDoc.getDocumentElement(), "operInstances"), "operInstance")) {
      boolean receives = false;
      for (var port : children(child(op, "inputPorts"), "inputPort")) {
        for (var c : children(port, "interPeConnection")) {
          receives |= newPeOps.contains(c.getAttribute("operInstanceIndex"));
        }
      }
      if (!receives) {
        continue;
      }
      for (var annotation : children(op, "annotation")) {
        if ("eventTime".equals(annotation.getAttribute("tag"))) {
          throw new NotLive("operator " + op.getAttribute("name") + " of PE " + pe + " uses event time");
        }
      }
    }
  }

  private static void checkRegionOperators(String region, Map<String, Op> ops, String which)
      throws NotLive {
    for (var op : ops.values()) {
      var prs = children(child(op.element, "parallelRegions"), "parallelRegion");
      boolean in = prs.stream().anyMatch(pr -> region.equals(pr.getAttribute("regionIndex")));
      if (!in) {
        continue;
      }
      if (prs.size() > 1) {
        throw new NotLive("operator " + op.element.getAttribute("name") + " is in nested parallel regions");
      }
      var definition = op.element.getAttribute("definitionIndex");
      String runtimeType = null;
      for (var def :
          children(child(op.doc.getDocumentElement(), "operDefinitions"), "operDefinition")) {
        if (definition.equals(def.getAttribute("index"))) {
          runtimeType = def.getAttribute("runtimeType");
        }
      }
      if (!CPP.equals(runtimeType)) {
        throw new NotLive(
            "operator "
                + op.element.getAttribute("name")
                + " of the region is not a C++ operator ("
                + runtimeType
                + ")");
      }
    }
  }

  private static void checkRegionInputs(String region, Map<String, Op> ops) throws NotLive {
    for (var op : ops.values()) {
      var pr = regionOf(op.element, region);
      if (pr == null) {
        continue;
      }
      var name = op.element.getAttribute("name");
      var ports = children(child(op.element, "inputPorts"), "inputPort");
      if (ports.isEmpty()) {
        throw new NotLive("operator " + name + " of the region is a source (a parallel source)");
      }
      for (var port : ports) {
        var conns = new ArrayList<Element>(children(port, "interPeConnection"));
        conns.addAll(children(port, "intraPeConnection"));
        if (conns.isEmpty()) {
          throw new NotLive("an input of operator " + name + " is not fed by the region's split");
        }
        for (var c : conns) {
          var source = ops.get(c.getAttribute("operInstanceIndex"));
          if (source == null) {
            throw new NotLive("an input of operator " + name + " comes from an unknown operator");
          }
          var sourceRegion = regionOf(source.element, region);
          if (sourceRegion != null) {
            if (!sourceRegion.getAttribute("localChannelIndex").equals(pr.getAttribute("localChannelIndex"))) {
              throw new NotLive("operator " + name + " has an input from another channel");
            }
            continue;
          }
          var splitterIndex = c.getAttribute("splitterIndex");
          if (splitterIndex.isEmpty() || !splits(source.element, c.getAttribute("oportIndex"), splitterIndex, region)) {
            throw new NotLive("operator " + name + " has an input that does not come from the region's split");
          }
        }
      }
    }
    /*
     * The PE input ports of the region's operators import nothing.
     */
    for (var op : ops.values()) {
      if (regionOf(op.element, region) == null) {
        continue;
      }
      for (var port : children(child(op.doc.getDocumentElement(), "inputPorts"), "inputPort")) {
        var imported = child(port, "importedStreams");
        if (imported != null && imported.hasChildNodes() && !children(imported, null).isEmpty()) {
          throw new NotLive("a PE of the region imports streams");
        }
      }
    }
  }

  private static boolean splits(Element op, String oport, String splitterIndex, String region) {
    for (var port : children(child(op, "outputPorts"), "outputPort")) {
      if (!port.getAttribute("index").equals(oport)) {
        continue;
      }
      for (var splitter : children(port, "splitter")) {
        if (splitter.getAttribute("index").equals(splitterIndex)
            && region.equals(splitter.getAttribute("regionIndex"))) {
          return true;
        }
      }
    }
    return false;
  }

  private static boolean inRegion(Element op, String region) {
    return regionOf(op, region) != null;
  }

  private static Element regionOf(Element op, String region) {
    for (var pr : children(child(op, "parallelRegions"), "parallelRegion")) {
      if (region.equals(pr.getAttribute("regionIndex"))) {
        return pr;
      }
    }
    return null;
  }

  private static Map<String, Op> operators(Map<BigInteger, Document> docs) {
    var result = new HashMap<String, Op>();
    docs.forEach(
        (pe, doc) -> {
          for (var op : children(child(doc.getDocumentElement(), "operInstances"), "operInstance")) {
            result.put(op.getAttribute("index"), new Op(pe, op, doc));
          }
        });
    return result;
  }

  private static SortedMap<BigInteger, Document> parseAll(Map<BigInteger, String> aadls)
      throws Exception {
    var factory = DocumentBuilderFactory.newInstance();
    factory.setNamespaceAware(true);
    factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
    factory.setExpandEntityReferences(false);
    var builder = factory.newDocumentBuilder();
    var result = new TreeMap<BigInteger, Document>();
    for (var e : aadls.entrySet()) {
      result.put(e.getKey(), builder.parse(new InputSource(new StringReader(e.getValue()))));
    }
    return result;
  }

  /*
   * The text of a document with the order of connections that does not matter made canonical: the
   * static connections of the PE ports, and the connections of the operator ports.
   */
  private static String canonical(Document doc) throws Exception {
    sortChildren(doc.getDocumentElement());
    doc.getDocumentElement().removeAttribute("genId");
    var transformer = TransformerFactory.newInstance().newTransformer();
    transformer.setOutputProperty(OutputKeys.OMIT_XML_DECLARATION, "yes");
    var writer = new StringWriter();
    transformer.transform(new DOMSource(doc), new StreamResult(writer));
    return writer.toString();
  }

  private static final Set<String> SORTED =
      Set.of("staticConnection", "interPeConnection", "intraPeConnection");

  private static void sortChildren(Element element) throws Exception {
    var sortable = new ArrayList<Element>();
    for (var c : children(element, null)) {
      if (SORTED.contains(c.getLocalName())) {
        sortable.add(c);
      } else {
        sortChildren(c);
      }
    }
    if (sortable.size() < 2) {
      return;
    }
    var texts = new HashMap<Element, String>();
    for (var c : sortable) {
      texts.put(c, text(c));
      element.removeChild(c);
    }
    sortable.sort(Comparator.comparing(texts::get));
    sortable.forEach(element::appendChild);
  }

  private static String text(Element e) throws Exception {
    var transformer = TransformerFactory.newInstance().newTransformer();
    transformer.setOutputProperty(OutputKeys.OMIT_XML_DECLARATION, "yes");
    var writer = new StringWriter();
    transformer.transform(new DOMSource(e), new StreamResult(writer));
    return writer.toString();
  }

  static Element child(Element parent, String localName) {
    if (parent == null) {
      return null;
    }
    for (Node n = parent.getFirstChild(); n != null; n = n.getNextSibling()) {
      if (n instanceof Element && localName.equals(n.getLocalName())) {
        return (Element) n;
      }
    }
    return null;
  }

  static List<Element> children(Element parent, String localName) {
    var result = new ArrayList<Element>();
    if (parent == null) {
      return result;
    }
    for (Node n = parent.getFirstChild(); n != null; n = n.getNextSibling()) {
      if (n instanceof Element && (localName == null || localName.equals(n.getLocalName()))) {
        result.add((Element) n);
      }
    }
    return result;
  }
}
