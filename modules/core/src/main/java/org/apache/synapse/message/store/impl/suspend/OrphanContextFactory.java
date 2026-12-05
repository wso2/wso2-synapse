/*
 *  Copyright (c) 2026, WSO2 LLC. (http://www.wso2.org) All Rights Reserved.
 *
 *  WSO2 LLC. licenses this file to you under the Apache License,
 *  Version 2.0 (the "License"); you may not use this file except
 *  in compliance with the License.
 *  You may obtain a copy of the License at
 *
 *  http://www.apache.org/licenses/LICENSE-2.0
 *
 *  Unless required by applicable law or agreed to in writing,
 *  software distributed under the License is distributed on an
 *  "AS IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY
 *  KIND, either express or implied. See the License for the
 *  specific language governing permissions and limitations
 *  under the License.
 */

package org.apache.synapse.message.store.impl.suspend;

import org.apache.synapse.MessageContext;
import org.apache.synapse.SynapseConstants;
import org.apache.synapse.core.SynapseEnvironment;
import org.apache.synapse.core.axis2.Axis2MessageContext;
import org.apache.synapse.core.axis2.ResponseState;

import java.util.Map;
import java.util.TreeMap;

final class OrphanContextFactory {

    private OrphanContextFactory() {
    }

    static MessageContext create(SynapseEnvironment env, Trigger trigger, String storeName, String key,
                                 String correlationProperty, String reason) {
        MessageContext ctx = env.createMessageContext();
        OutcomeRunner.installPayload(ctx, trigger, key);
        Map<String, String> headers = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
        headers.putAll(trigger.headers());
        ((Axis2MessageContext) ctx).getAxis2MessageContext().setProperty(
                org.apache.axis2.context.MessageContext.TRANSPORT_HEADERS, headers);
        ctx.setProperty(correlationProperty, key);
        ctx.setProperty(SuspendConstants.PROP_SUSPEND_STORE, storeName);
        ctx.setProperty(SuspendConstants.PROP_SUSPEND_REASON, reason);
        ResponseState responseState = new ResponseState();
        responseState.setRespondDone();
        ctx.setProperty(SynapseConstants.RESPONSE_STATE, responseState);
        return ctx;
    }
}
