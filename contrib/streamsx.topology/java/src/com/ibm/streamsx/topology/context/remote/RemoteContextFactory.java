package com.ibm.streamsx.topology.context.remote;

import com.google.gson.JsonObject;
import com.ibm.streamsx.topology.internal.context.remote.ToolkitRemoteContext;
import com.ibm.streamsx.topology.internal.messages.Messages;

public class RemoteContextFactory {
    
    public static RemoteContext<?> getRemoteContext(String type, JsonObject deploy) {
        return getRemoteContext(RemoteContext.Type.valueOf(type), true, deploy);
    }

    public static RemoteContext<?> getRemoteContext(final RemoteContext.Type type, final boolean keepArtifact) {
        return getRemoteContext (type, keepArtifact, null);
    }

    public static RemoteContext<?> getRemoteContext(final RemoteContext.Type type, final boolean keepArtifact, final JsonObject deploy) {
        switch (type) {
        case TOOLKIT:
            return new ToolkitRemoteContext(keepArtifact);
        default:
            throw new IllegalArgumentException(Messages.getString("CONTEXT_UNKNOWN_TYPE", type));
        }
    }
}
