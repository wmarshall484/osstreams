/*
# Licensed Materials - Property of IBM
# Copyright IBM Corp. 2015,2018
 */
package com.ibm.streamsx.topology.internal.context;


import java.util.Collections;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.Future;

import com.google.gson.JsonObject;
import com.ibm.streamsx.topology.internal.context.remote.RemoteContexts;

public abstract class JSONStreamsContext<T> extends StreamsContextImpl<T> {
    
    public static class AppEntity {
        public JsonObject submission;
        public final Map<Object,Object> saved = Collections.synchronizedMap(new HashMap<>());
        
        AppEntity(JsonObject submission) {
            this.submission = submission;
        }
        
        public Object getSavedObject(Object key) {
            return saved.get(key);
        }
        
        public <T> T saveObject(Object key, T value) {
            saved.put(key, value);
            return value;
        }
    }

    protected Future<T> _submit(AppEntity entity) throws Exception {
        preSubmit(entity);
        return postSubmit(entity, action(entity));
    }
    
    /**
     * Pre-submit hook when submitting a Topology.
     */
    protected void preSubmit(AppEntity entity) {        
    }
    
    /**
     * Post-submit hook when submitting a Topology.
     */
    protected Future<T> postSubmit(AppEntity entity, Future<T> future) throws Exception{
        RemoteContexts.writeResultsToFile(entity.submission);
        return future;
    }
    
    @Override
    public final Future<T> submit(JsonObject submission) throws Exception {
    	return _submit(new AppEntity(submission));
    }
    
    /**
     * Workhorse for handling a JSON graph. Sub-classes use Gson
     * to allow sharing code between remote (non-install) contexts
     * and product install contexts.
     */
    protected abstract Future<T> action(AppEntity entity) throws Exception;
}
