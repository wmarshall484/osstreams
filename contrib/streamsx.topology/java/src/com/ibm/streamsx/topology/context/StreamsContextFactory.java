/*
# Licensed Materials - Property of IBM
# Copyright IBM Corp. 2015  
 */
package com.ibm.streamsx.topology.context;

import com.ibm.streamsx.topology.internal.context.ToolkitStreamsContext;
import com.ibm.streamsx.topology.internal.context.streams.BundleStreamsContext;
import com.ibm.streamsx.topology.internal.context.streams.StandaloneStreamsContext;
import com.ibm.streamsx.topology.internal.streams.Util;
import com.ibm.streamsx.topology.internal.messages.Messages;

/**
 * Factory for creating {@code StreamsContext} instances.
 *
 * OSStreams has no Streams instance, REST API or cloud service: the
 * contexts available are those that generate an application toolkit
 * and compile it with the SPL compiler of the local install.
 */
public class StreamsContextFactory {

    /**
     * Get a {@code StreamsContext} from the name of its type.
     */
    public static StreamsContext<?> getStreamsContext(String type) {
        return getStreamsContext(StreamsContext.Type.valueOf(type));
    }

    /**
     * Get a {@code StreamsContext} from its type: {@code TOOLKIT},
     * {@code BUNDLE}, {@code STANDALONE_BUNDLE} or {@code STANDALONE}
     * (runs the standalone bundle with {@code java -jar}).
     */
    @SuppressWarnings("deprecation")
    public static StreamsContext<?> getStreamsContext(StreamsContext.Type type) {
        switch (type) {
        case TOOLKIT:
            return new ToolkitStreamsContext(true);
        case STANDALONE_BUNDLE:
            return new BundleStreamsContext(true, true);
        case BUNDLE:
            return new BundleStreamsContext(false, true);
        case STANDALONE:
            return new StandaloneStreamsContext();
        default:
            throw new IllegalArgumentException(Messages.getString("CONTEXT_UNKNOWN_TYPE", type));
        }
    }

    /**
     * Get the default Streams install location, from the environment
     * variable {@code STREAMS_INSTALL}.
     */
    public static String getDefaultStreamsInstall() {
        return Util.getStreamsInstall();
    }
}
