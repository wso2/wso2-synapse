/*
 * Copyright (c) 2026, Choreo Labs LLC. (https://choreolabs.com).
 *
 * Choreo Labs licenses this file to you under the Apache License,
 * Version 2.0 (the "License"); you may not use this file except
 * in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing,
 * software distributed under the License is distributed on an
 * "AS IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY
 * KIND, either express or implied.  See the License for the
 * specific language governing permissions and limitations
 * under the License.
 */

package org.apache.synapse.message.store.impl.suspend;

import org.apache.commons.collections.map.MultiValueMap;
import org.apache.commons.logging.Log;
import org.apache.commons.logging.LogFactory;
import org.apache.synapse.FaultHandler;
import org.apache.synapse.MessageContext;
import org.apache.synapse.SynapseConstants;
import org.apache.synapse.SynapseException;
import org.apache.synapse.core.axis2.Axis2MessageContext;
import org.apache.synapse.transport.nhttp.NhttpConstants;
import org.apache.synapse.transport.passthru.PassThroughConstants;

import java.util.Arrays;
import java.util.Collection;
import java.util.Map;
import java.util.Set;
import java.util.Stack;
import java.util.TreeMap;
import java.util.TreeSet;

final class ResumeJob extends EntryJob {

    private static final Log log = LogFactory.getLog(ResumeJob.class);

    // The headers that the resume removes from the main map or sets in it.
    private static final Set<String> SET_BY_RESUME = new TreeSet<>(String.CASE_INSENSITIVE_ORDER);

    static {
        SET_BY_RESUME.addAll(Arrays.asList("Content-Length", "Transfer-Encoding", "Connection", "Host",
                "Content-Type"));
    }

    private final Trigger trigger;

    ResumeJob(SuspendMessageStore store, ParkedEntry entry, Trigger trigger) {
        super(store, entry);
        this.trigger = trigger;
    }

    Trigger trigger() {
        return trigger;
    }

    @Override
    void body() throws Exception {
        MessageContext ctx = entry().context();
        org.apache.axis2.context.MessageContext axis2Context = ((Axis2MessageContext) ctx).getAxis2MessageContext();
        OutcomeRunner.installPayload(ctx, trigger, entry().key());
        axis2Context.removeProperty(SynapseConstants.HTTP_SC);
        axis2Context.setProperty(PassThroughConstants.SC_ACCEPTED, false);
        applyHeaders(ctx, trigger, store().headersMode);
        ctx.setProperty(SynapseConstants.CONTINUATION_CALL, true);
        store().environment().injectMessage(ctx);
    }

    @Override
    void onFailure(Throwable failure) {
        MessageContext ctx = entry().context();
        org.apache.axis2.context.MessageContext axis2Context = ((Axis2MessageContext) ctx).getAxis2MessageContext();
        axis2Context.setProperty(SynapseConstants.HTTP_SC, 500);
        axis2Context.setAttachmentMap(null);
        Stack<FaultHandler> stack = ctx.getFaultStack();
        if (stack != null && !stack.isEmpty()) {
            Exception fault = failure instanceof Exception ? (Exception) failure : new SynapseException(failure);
            stack.pop().handleFault(ctx, fault);
        } else {
            log.error(String.format(SuspendConstants.LOG_RESUME_NO_FAULT_HANDLER, store().getName(),
                    entry().key()), failure);
            OutcomeRunner.emergency(ctx, 500);
        }
    }

    void applyHeaders(MessageContext ctx, Trigger trigger, String headersMode) {
        org.apache.axis2.context.MessageContext axis2Context = ((Axis2MessageContext) ctx).getAxis2MessageContext();
        Map<String, Object> headers = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
        if (SuspendConstants.HEADERS_KEEP.equals(headersMode)) {
            Object parked = axis2Context.getProperty(org.apache.axis2.context.MessageContext.TRANSPORT_HEADERS);
            if (parked instanceof Map) {
                for (Map.Entry<?, ?> header : ((Map<?, ?>) parked).entrySet()) {
                    headers.put((String) header.getKey(), header.getValue());
                }
            }
            // The transport keeps the second and later values of a repeated header in a map of their own and
            // sends that map too. A copy without the names that the resume removes or sets takes its place, so
            // a repeated Connection does not go out and the map of the parked request stays as it is.
            Object repeated = axis2Context.getProperty(NhttpConstants.EXCESS_TRANSPORT_HEADERS);
            if (repeated instanceof Map) {
                MultiValueMap kept = new MultiValueMap();
                for (Map.Entry<?, ?> header : ((Map<?, ?>) repeated).entrySet()) {
                    if (!SET_BY_RESUME.contains((String) header.getKey())) {
                        for (Object value : (Collection<?>) header.getValue()) {
                            kept.put(header.getKey(), value);
                        }
                    }
                }
                axis2Context.setProperty(NhttpConstants.EXCESS_TRANSPORT_HEADERS, kept);
            }
        } else {
            headers.putAll(trigger.headers());
            // The transport keeps the second and later values of a repeated header in a map of their own and
            // sends that map too. The values there belong to the parked message, so they go with the replace.
            axis2Context.removeProperty(NhttpConstants.EXCESS_TRANSPORT_HEADERS);
        }
        headers.remove("Content-Length");
        headers.remove("Transfer-Encoding");
        headers.remove("Connection");
        headers.remove("Host");
        headers.put("Content-Type", trigger.contentType());
        axis2Context.setProperty(org.apache.axis2.context.MessageContext.TRANSPORT_HEADERS, headers);
    }
}
