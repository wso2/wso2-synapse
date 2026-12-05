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

package org.apache.synapse.config.xml;

import org.apache.axiom.om.OMAttribute;
import org.apache.axiom.om.OMElement;
import org.apache.axiom.om.util.AXIOMUtil;
import org.apache.synapse.Mediator;
import org.apache.synapse.MessageContext;
import org.apache.synapse.SequenceType;
import org.apache.synapse.SynapseConstants;
import org.apache.synapse.SynapseException;
import org.apache.synapse.config.SynapseConfiguration;
import org.apache.synapse.continuation.SeqContinuationState;
import org.apache.synapse.mediators.AbstractMediator;
import org.apache.synapse.mediators.TestUtils;
import org.apache.synapse.mediators.base.SequenceMediator;
import org.apache.synapse.mediators.builtin.CallMediator;
import org.apache.synapse.mediators.store.MessageStoreMediator;
import org.apache.synapse.message.store.MessageStore;
import org.apache.synapse.message.store.impl.memory.InMemoryStore;
import org.apache.synapse.message.store.impl.suspend.SuspendMessageStore;
import org.junit.Test;

import javax.xml.namespace.QName;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Properties;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

public class MessageStoreMediatorActionTest {

    private static final String SUSPENDING = "S";
    private static final String IN_MEMORY = "M";
    private static final String RESUME_NEEDS_SUSPENDING_STORE =
            "Store mediator action resume needs a suspending store, [M] is not one";
    private static final String SEQUENCE_NOT_SUPPORTED =
            "Store mediator sequence attribute is not supported with the suspending store [S]";

    @Test
    public void roundTripKeepsAction() throws Exception {
        MessageStoreMediator mediator = create(storeElement("messageStore=\"S\" action=\"resume\""), null);
        assertEquals("resume", mediator.getAction());

        OMElement serialized = new MessageStoreMediatorSerializer().serializeMediator(null, mediator);
        OMAttribute action = serialized.getAttribute(new QName("action"));
        assertEquals("resume", action.getAttributeValue());
        assertEquals("S", serialized.getAttributeValue(new QName("messageStore")));

        MessageStoreMediator again = create(serialized, null);
        assertEquals("resume", again.getAction());
        assertEquals("S", again.getMessageStoreName());

        MessageStoreMediator plain = create(storeElement("messageStore=\"S\""), null);
        assertNull(plain.getAction());
        assertNull(new MessageStoreMediatorSerializer().serializeMediator(null, plain)
                .getAttribute(new QName("action")));
    }

    @Test
    public void unknownActionRejected() throws Exception {
        try {
            create(storeElement("messageStore=\"S\" action=\"suspend\""), null);
            fail("an action other than resume must be rejected");
        } catch (SynapseException e) {
            assertEquals("Store mediator action [suspend] is not supported, only resume", e.getMessage());
        }
    }

    @Test
    public void resumeOnInMemoryStoreRejectedAtFactoryWithConfiguration() throws Exception {
        SynapseConfiguration configuration = new SynapseConfiguration();
        configuration.addMessageStore(IN_MEMORY, inMemoryStore());
        Properties properties = new Properties();
        properties.put(SynapseConstants.SYNAPSE_CONFIGURATION, configuration);
        try {
            create(storeElement("messageStore=\"M\" action=\"resume\""), properties);
            fail("resume on a store that is not suspending must be rejected by the factory");
        } catch (SynapseException e) {
            assertEquals(RESUME_NEEDS_SUSPENDING_STORE, e.getMessage());
        }
    }

    @Test
    public void resumeOnInMemoryStoreRejectedAtInit() throws Exception {
        MessageStoreMediator mediator = create(storeElement("messageStore=\"M\" action=\"resume\""), null);
        MessageContext context = TestUtils.getAxis2MessageContext("<a/>", null);
        context.getEnvironment().getSynapseConfiguration().addMessageStore(IN_MEMORY, inMemoryStore());
        try {
            mediator.init(context.getEnvironment());
            fail("resume on a store that is not suspending must be rejected by init");
        } catch (SynapseException e) {
            assertEquals(RESUME_NEEDS_SUSPENDING_STORE, e.getMessage());
        }
    }

    @Test
    public void resumeOnInMemoryStoreRejectedAtMediate() throws Exception {
        MessageStoreMediator mediator = create(storeElement("messageStore=\"M\" action=\"resume\""), null);
        MessageContext context = TestUtils.getAxis2MessageContext("<a/>", null);
        mediator.init(context.getEnvironment());
        MessageStore store = inMemoryStore();
        context.getConfiguration().addMessageStore(IN_MEMORY, store);
        try {
            mediator.mediate(context);
            fail("resume on a store that is not suspending must be rejected by mediate");
        } catch (SynapseException e) {
            assertEquals(RESUME_NEEDS_SUSPENDING_STORE, e.getMessage());
        }
        assertEquals(0, store.size());
    }

    @Test
    public void sequenceWithSuspendingStoreRejected() throws Exception {
        RecordingStore store = new RecordingStore();
        SynapseConfiguration configuration = new SynapseConfiguration();
        configuration.addMessageStore(SUSPENDING, store);
        Properties properties = new Properties();
        properties.put(SynapseConstants.SYNAPSE_CONFIGURATION, configuration);
        try {
            create(storeElement("messageStore=\"S\" sequence=\"afterStore\""), properties);
            fail("the sequence attribute with a suspending store must be rejected by the factory");
        } catch (SynapseException e) {
            assertEquals(SEQUENCE_NOT_SUPPORTED, e.getMessage());
        }

        MessageStoreMediator mediator = create(storeElement("messageStore=\"S\" sequence=\"afterStore\""), null);
        MessageContext context = TestUtils.getAxis2MessageContext("<a/>", null);
        context.getConfiguration().addMessageStore(SUSPENDING, store);
        try {
            mediator.init(context.getEnvironment());
            fail("the sequence attribute with a suspending store must be rejected by init");
        } catch (SynapseException e) {
            assertEquals(SEQUENCE_NOT_SUPPORTED, e.getMessage());
        }
        try {
            mediator.mediate(context);
            fail("the sequence attribute with a suspending store must be rejected by mediate");
        } catch (SynapseException e) {
            assertEquals(SEQUENCE_NOT_SUPPORTED, e.getMessage());
        }
        assertTrue(store.suspended.isEmpty());
        assertTrue(store.resumed.isEmpty());
    }

    @Test
    public void suspendBranchCallsSuspendWithPosition() throws Exception {
        RecordingStore store = new RecordingStore();
        MessageStoreMediator mediator = create(storeElement("messageStore=\"S\""), null);
        mediator.setMediatorPosition(3);
        MessageContext context = TestUtils.getAxis2MessageContext("<a/>", null);
        context.getConfiguration().addMessageStore(SUSPENDING, store);

        assertFalse(mediator.mediate(context));

        assertEquals(1, store.suspended.size());
        assertSame(context, store.suspended.get(0));
        assertEquals(Collections.singletonList(3), store.positions);
        assertTrue(store.resumed.isEmpty());

        store.suspendResult = true;
        assertTrue(mediator.mediate(context));
        assertEquals(2, store.suspended.size());
    }

    @Test
    public void resumeBranchCallsResumeAndReturnsTrue() throws Exception {
        RecordingStore store = new RecordingStore();
        MessageStoreMediator mediator = create(storeElement("messageStore=\"S\" action=\"resume\""), null);
        MessageContext context = TestUtils.getAxis2MessageContext("<a/>", null);
        context.getConfiguration().addMessageStore(SUSPENDING, store);

        assertTrue(mediator.mediate(context));

        assertEquals(1, store.resumed.size());
        assertSame(context, store.resumed.get(0));
        assertTrue(store.suspended.isEmpty());
    }

    @Test
    public void postMediateGuardTolerantOfAbsentProperties() throws Exception {
        final List<String> ran = new ArrayList<>();
        SequenceMediator sequence = new SequenceMediator();
        sequence.setName("resumed");
        sequence.addChild(recording("before", ran));
        sequence.addChild(recording("after", ran));

        MessageContext context = TestUtils.getAxis2MessageContext("<a/>", null);
        context.getConfiguration().addSequence("resumed", sequence);
        SeqContinuationState state = new SeqContinuationState(SequenceType.NAMED, "resumed");
        state.setPosition(0);
        context.pushContinuationState(state);
        context.setProperty(SynapseConstants.CONTINUATION_CALL, true);
        assertNull(context.getProperty(CallMediator.IS_SOURCE_AVAILABLE));
        assertNull(context.getProperty(CallMediator.IS_TARGET_AVAILABLE));

        assertTrue(context.getEnvironment().injectMessage(context));

        assertEquals(Collections.singletonList("after"), ran);
        assertEquals(Boolean.FALSE, context.getProperty(CallMediator.IS_SOURCE_AVAILABLE));
        assertEquals(Boolean.FALSE, context.getProperty(CallMediator.IS_TARGET_AVAILABLE));
    }

    private static OMElement storeElement(String attributes) throws Exception {
        return AXIOMUtil.stringToOM("<store xmlns=\"http://ws.apache.org/ns/synapse\" " + attributes + "/>");
    }

    private static MessageStoreMediator create(OMElement element, Properties properties) {
        return (MessageStoreMediator) new MessageStoreMediatorFactory().createMediator(element, properties);
    }

    private static MessageStore inMemoryStore() {
        InMemoryStore store = new InMemoryStore();
        store.setName(IN_MEMORY);
        return store;
    }

    private static Mediator recording(final String name, final List<String> ran) {
        return new AbstractMediator() {
            public boolean mediate(MessageContext synCtx) {
                ran.add(name);
                return true;
            }
        };
    }

    private static final class RecordingStore extends SuspendMessageStore {

        final List<MessageContext> suspended = new ArrayList<>();
        final List<Integer> positions = new ArrayList<>();
        final List<MessageContext> resumed = new ArrayList<>();
        boolean suspendResult;

        RecordingStore() {
            setName(SUSPENDING);
        }

        @Override
        public boolean suspend(MessageContext synCtx, int mediatorPosition) {
            suspended.add(synCtx);
            positions.add(mediatorPosition);
            return suspendResult;
        }

        @Override
        public void resume(MessageContext triggering) {
            resumed.add(triggering);
        }
    }
}
