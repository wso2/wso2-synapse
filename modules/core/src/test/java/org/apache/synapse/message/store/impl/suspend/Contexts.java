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
import org.apache.synapse.SequenceType;
import org.apache.synapse.continuation.SeqContinuationState;
import org.apache.synapse.mediators.TestUtils;

final class Contexts {

    static final String CORRELATION_PROPERTY = "CORRELATION_ID";

    private Contexts() {
    }

    static MessageContext json(String body) throws Exception {
        return TestUtils.getTestContextJson(body, null);
    }

    static MessageContext xml(String body) throws Exception {
        return TestUtils.getAxis2MessageContext(body, null);
    }

    static MessageContext parked(String key, RecordingTransport transport) throws Exception {
        MessageContext context = xml("<a/>");
        context.setProperty(CORRELATION_PROPERTY, key);
        context.pushContinuationState(new SeqContinuationState(SequenceType.NAMED, "parked"));
        transport.attach(context);
        return context;
    }
}
