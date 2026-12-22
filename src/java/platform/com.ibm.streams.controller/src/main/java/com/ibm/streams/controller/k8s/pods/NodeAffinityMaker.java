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

package com.ibm.streams.controller.k8s.pods;

import com.ibm.streams.instance.sam.model.topology.Hostpool;
import io.fabric8.kubernetes.api.model.NodeAffinity;
import io.fabric8.kubernetes.api.model.NodeAffinityBuilder;
import io.fabric8.kubernetes.api.model.NodeSelectorBuilder;
import io.fabric8.kubernetes.api.model.NodeSelectorRequirement;
import io.fabric8.kubernetes.api.model.NodeSelectorTerm;
import io.fabric8.kubernetes.api.model.NodeSelectorTermBuilder;
import java.math.BigInteger;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;
import java.util.regex.Pattern;

/*
 * The node affinity of a PE placed in a tagged host pool. As in Streams, the tags of a pool are
 * conjunctive: a node qualifies if it carries every tag of the pool.
 *
 * A node carries the tag T if it has the label tags.streams.ibm.com/T (any value), or the label
 * streams.ibm.com/hostpool=T. The second form is the one earlier versions of the controller
 * understood; it gives a node at most one tag.
 *
 * Node selector terms are ORed and the expressions of a term are ANDed. For the tags T1..Tn the
 * affinity is one term with the n tag labels, and for each i one term where Ti is matched
 * through the hostpool label instead. Two tags cannot both be matched through the hostpool
 * label, so no other combination can match a node.
 */
public class NodeAffinityMaker {

  public static final String TAG_LABEL_PREFIX = "tags.streams.ibm.com/";
  public static final String HOSTPOOL_LABEL_KEY = "streams.ibm.com/hostpool";

  /*
   * The name part of a label key, which is also the syntax of a label value: at most 63
   * characters, alphanumeric at both ends, '-', '_' and '.' in between.
   */
  private static final Pattern LABEL_NAME =
      Pattern.compile("^[A-Za-z0-9]([-A-Za-z0-9_.]{0,61}[A-Za-z0-9])?$");

  private final TreeSet<String> tags;

  public NodeAffinityMaker() {
    this.tags = new TreeSet<>();
  }

  public static boolean isValidTag(String tag) {
    return tag != null && LABEL_NAME.matcher(tag).matches();
  }

  /*
   * Refuse host pools whose tags cannot be node labels: the API server would reject the pods of
   * their PEs.
   */
  public static void validateTags(Map<BigInteger, Hostpool> hostPools) {
    hostPools.values().stream()
        .filter(hp -> hp.getTags() != null)
        .forEach(
            hp ->
                hp.getTags().stream()
                    .filter(tag -> !isValidTag(tag))
                    .findFirst()
                    .ifPresent(
                        tag -> {
                          throw new IllegalArgumentException(
                              "Host pool "
                                  + hp.getName()
                                  + ": the tag '"
                                  + tag
                                  + "' cannot be a Kubernetes node label (at most 63"
                                  + " characters: letters, digits, '-', '_' and '.', starting"
                                  + " and ending with a letter or digit)");
                        }));
  }

  public NodeAffinityMaker add(String tag) {
    if (!isValidTag(tag)) {
      throw new IllegalArgumentException("Invalid host pool tag: '" + tag + "'");
    }
    tags.add(tag);
    return this;
  }

  private static NodeSelectorRequirement hasTagLabel(String tag) {
    return new NodeSelectorRequirement(TAG_LABEL_PREFIX + tag, "Exists", Collections.emptyList());
  }

  private static NodeSelectorRequirement hasHostpoolLabel(String tag) {
    return new NodeSelectorRequirement(HOSTPOOL_LABEL_KEY, "In", Collections.singletonList(tag));
  }

  private List<NodeSelectorTerm> getNodeSelectorTerms() {
    var terms = new ArrayList<NodeSelectorTerm>();
    var all = new ArrayList<NodeSelectorRequirement>();
    tags.forEach(tag -> all.add(hasTagLabel(tag)));
    terms.add(new NodeSelectorTermBuilder().withMatchExpressions(all).build());
    for (var viaHostpool : tags) {
      var exprs = new ArrayList<NodeSelectorRequirement>();
      exprs.add(hasHostpoolLabel(viaHostpool));
      tags.stream().filter(t -> !t.equals(viaHostpool)).forEach(t -> exprs.add(hasTagLabel(t)));
      terms.add(new NodeSelectorTermBuilder().withMatchExpressions(exprs).build());
    }
    return terms;
  }

  public NodeAffinity build() {
    return new NodeAffinityBuilder()
        .withRequiredDuringSchedulingIgnoredDuringExecution(
            new NodeSelectorBuilder().withNodeSelectorTerms(getNodeSelectorTerms()).build())
        .build();
  }
}
