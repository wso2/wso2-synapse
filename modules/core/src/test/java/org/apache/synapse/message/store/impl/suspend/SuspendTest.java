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

import org.apache.axiom.soap.SOAPEnvelope;
import org.apache.axis2.Constants;
import org.apache.axis2.addressing.EndpointReference;
import org.apache.axis2.addressing.RelatesTo;
import org.apache.synapse.MessageContext;
import org.apache.synapse.SequenceType;
import org.apache.synapse.SynapseConstants;
import org.apache.synapse.SynapseException;
import org.apache.synapse.commons.json.JsonUtil;
import org.apache.synapse.continuation.SeqContinuationState;
import org.apache.synapse.core.axis2.Axis2MessageContext;
import org.apache.synapse.mediators.eip.EIPConstants;
import org.apache.synapse.transport.passthru.PassThroughConstants;
import org.apache.synapse.transport.passthru.util.PassThroughTransportUtils;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotSame;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

public class SuspendTest {

    private static final String STORE = "S";
    private static final String GROUP = "group1";
    private static final String KEY = "k1";

    private final RecordingTable table = new RecordingTable();
    private final RecordingTransport transport = new RecordingTransport();
    private final List<SuspendMessageStore> stores = new ArrayList<>();
    private final AtomicReference<ParkedEntry> captured = new AtomicReference<>();

    private CountingEnvironment environment;
    private LogLines logLines;

    @Before
    public void createEnvironment() throws Exception {
        environment = CountingEnvironment.create(TestExecutors.direct());
        logLines = LogLines.attach();
    }

    @After
    public void destroyStores() {
        logLines.detach();
        for (SuspendMessageStore store : stores) {
            store.destroy();
        }
        SuspendServices.withdraw();
    }

    @Test
    public void parksReadyInLocalMode() throws Exception {
        SuspendMessageStore store = localStore();
        MessageContext context = Contexts.parked(KEY, transport);
        ((Axis2MessageContext) context).setContinuationEnabled(true);

        assertFalse(store.suspend(context, 7));

        ParkedEntry entry = store.entries.get(KEY);
        assertNotNull(entry);
        assertNotSame(context, entry.context());
        assertEquals(State.READY, entry.state());
        assertEquals(7, context.getContinuationStateStack().peek().getLeafChild().getPosition());
        assertEquals("SKIP", ((Axis2MessageContext) context).getAxis2MessageContext().getOperationContext()
                .getProperty(Constants.RESPONSE_WRITTEN));
        assertEquals(Boolean.TRUE, context.getProperty(SynapseConstants.CONTINUATION_CALL));
        assertEquals(1, store.reservedEntries.get());
        assertEquals(1, store.activeCount());
        assertEquals(1, store.size());
        assertEquals(0, store.activeJobs.get());
        assertTrue(table.calls().isEmpty());
    }

    @Test
    public void parksACopyOfTheRequest() throws Exception {
        SuspendMessageStore store = localStore();
        MessageContext context = Contexts.parked(KEY, transport);
        ((Axis2MessageContext) context).setContinuationEnabled(true);
        context.setProperty("P1", "v1");
        context.setFrom(new EndpointReference("http://client.example/from"));
        context.setFaultTo(new EndpointReference("http://client.example/fault"));
        context.setRelatesTo(new RelatesTo[] {new RelatesTo("urn:uuid:r1"),
                new RelatesTo("urn:uuid:r2", "http://client.example/relationship")});

        assertFalse(store.suspend(context, 7));

        MessageContext copy = store.entries.get(KEY).context();
        assertNotSame(context, copy);
        assertEquals(context.getMessageID(), copy.getMessageID());
        assertEquals(context.getPropertyKeySet(), copy.getPropertyKeySet());
        for (Object name : context.getPropertyKeySet()) {
            assertEquals(context.getProperty((String) name), copy.getProperty((String) name));
        }
        assertEquals("v1", copy.getProperty("P1"));
        assertEquals(context.getContinuationStateStack().size(), copy.getContinuationStateStack().size());
        assertEquals(7, copy.getContinuationStateStack().peek().getLeafChild().getPosition());
        assertNull(context.getProperty(EIPConstants.AGGREGATE_CORRELATION));
        assertFalse(copy.getPropertyKeySet().contains(EIPConstants.AGGREGATE_CORRELATION));
        assertNotNull(axis2(context).getOperationContext());
        assertSame(axis2(context).getOperationContext(), axis2(copy).getOperationContext());
        assertEquals("http://client.example/from", copy.getFrom().getAddress());
        assertEquals("http://client.example/fault", copy.getFaultTo().getAddress());
        RelatesTo[] relations = axis2(copy).getRelationships();
        assertEquals(2, relations.length);
        assertEquals("urn:uuid:r1", relations[0].getValue());
        assertEquals("urn:uuid:r2", relations[1].getValue());
        assertEquals("http://client.example/relationship", relations[1].getRelationshipType());
    }

    @Test
    public void duplicateKeyFaultsAndKeepsFirst() throws Exception {
        SuspendMessageStore store = localStore();
        MessageContext first = Contexts.parked(KEY, transport);
        MessageContext second = Contexts.parked(KEY, transport);
        store.suspend(first, 1);

        SynapseException refusal = refused(store, second);

        assertEquals("Suspending store [S] already holds a flow for key [k1]", refusal.getMessage());
        assertEquals(refusal.getMessage(), second.getProperty(SynapseConstants.ERROR_MESSAGE));
        assertNull(status(second));
        assertNotSame(first, store.entries.get(KEY).context());
        assertEquals(first.getMessageID(), store.entries.get(KEY).context().getMessageID());
        assertEquals(State.READY, store.entries.get(KEY).state());
        assertEquals(1, store.reservedEntries.get());
        assertTrue(logLines.contains("Suspending store [S] refused key [k1], duplicate key"));
        assertFalse(logLines.containsText("cannot use the database registry"));
    }

    @Test
    public void emptyStackFaults() throws Exception {
        SuspendMessageStore store = localStore();
        MessageContext context = Contexts.xml("<a/>");
        context.setProperty(Contexts.CORRELATION_PROPERTY, KEY);

        SynapseException refusal = refused(store, context);

        assertEquals("Suspending store [S] cannot park key [k1], the message has no continuation state",
                refusal.getMessage());
        assertEquals(refusal.getMessage(), context.getProperty(SynapseConstants.ERROR_MESSAGE));
        assertTrue(store.entries.isEmpty());
        assertEquals(0, store.reservedEntries.get());
        assertTrue(logLines.contains("Suspending store [S] refused key [k1], empty continuation stack"));
    }

    @Test
    public void missingKeyFaults() throws Exception {
        SuspendMessageStore store = localStore();
        MessageContext context = Contexts.parked(KEY, transport);
        context.setProperty(Contexts.CORRELATION_PROPERTY, " ");

        SynapseException refusal = refused(store, context);

        assertEquals("Suspending store [S] cannot read a valid key from property [CORRELATION_ID]",
                refusal.getMessage());
        assertTrue(store.entries.isEmpty());
        assertEquals(0, store.reservedEntries.get());
        assertTrue(logLines.contains("Suspending store [S] refused key [ ], key missing"));
    }

    @Test
    public void invalidKeyFaults() throws Exception {
        SuspendMessageStore store = localStore();
        MessageContext context = Contexts.parked("a key", transport);

        SynapseException refusal = refused(store, context);

        assertEquals("Suspending store [S] cannot read a valid key from property [CORRELATION_ID]",
                refusal.getMessage());
        assertTrue(store.entries.isEmpty());
        assertEquals(0, store.reservedEntries.get());
        assertTrue(logLines.contains("Suspending store [S] refused key [a key], key invalid"));
    }

    @Test
    public void capacityFaultsAndReleases() throws Exception {
        Map<String, Object> parameters = parameters(SuspendConstants.REGISTRY_NONE);
        parameters.put(SuspendConstants.PARAM_MAX_ENTRIES, "1");
        SuspendMessageStore store = store(parameters);
        store.suspend(Contexts.parked(KEY, transport), 1);
        MessageContext second = Contexts.parked("k2", transport);

        SynapseException refusal = refused(store, second);

        assertEquals("Suspending store [S] is at capacity, 1 flows are parked", refusal.getMessage());
        assertEquals(503, status(second));
        assertEquals(1, store.reservedEntries.get());
        assertEquals(1, store.entries.size());
        assertNull(store.entries.get("k2"));
        assertTrue(logLines.contains("Suspending store [S] refused key [k2], capacity reached"));
    }

    @Test
    public void drainingFaults() throws Exception {
        SuspendMessageStore store = localStore();
        synchronized (store.handOffLock) {
            store.draining = true;
        }
        MessageContext context = Contexts.parked(KEY, transport);

        SynapseException refusal = refused(store, context);

        assertEquals("Suspending store [S] is draining and parks no new flow", refusal.getMessage());
        assertEquals(503, status(context));
        assertTrue(store.entries.isEmpty());
        assertEquals(0, store.reservedEntries.get());
        assertTrue(logLines.contains("Suspending store [S] refused key [k1], store draining"));
    }

    @Test
    public void envelopeFailureReleasesSlot() throws Exception {
        SuspendMessageStore store = localStore();
        MessageContext parked = Contexts.parked(KEY, transport);
        MessageContext context = new Axis2MessageContext(((Axis2MessageContext) parked).getAxis2MessageContext(),
                parked.getConfiguration(), parked.getEnvironment()) {
            @Override
            public SOAPEnvelope getEnvelope() {
                throw new IllegalStateException("envelope cannot be built");
            }
        };
        context.setProperty(Contexts.CORRELATION_PROPERTY, KEY);
        context.pushContinuationState(new SeqContinuationState(SequenceType.NAMED, "parked"));

        try {
            store.suspend(context, 1);
            fail("the envelope failure must be thrown");
        } catch (SynapseException e) {
            assertEquals("envelope cannot be built", e.getMessage());
            assertTrue(e.getCause() instanceof IllegalStateException);
        }

        assertEquals("envelope cannot be built", context.getProperty(SynapseConstants.ERROR_MESSAGE));
        assertNull(status(context));
        assertTrue(store.entries.isEmpty());
        assertEquals(0, store.reservedEntries.get());
        assertFalse(logLines.containsText("refused key"));
    }

    @Test
    public void holderUnavailableFailsClosed() throws Exception {
        SuspendMessageStore store = databaseStore();
        SuspendServices.withdraw();
        MessageContext context = Contexts.parked(KEY, transport);

        SynapseException refusal = refused(store, context);

        assertEquals("Suspending store [S] cannot use the database registry, "
                + SuspendServices.unavailableCause() + ". The operation is refused", refusal.getMessage());
        assertTrue(refusal.getMessage().contains("no datasource is configured for suspending stores"));
        assertEquals(503, status(context));
        assertRefusedAndCleaned(store);
        assertTrue(table.calls().isEmpty());
        assertTrue(logLines.contains("Suspending store [S] refused key [k1], registry failure"));
        assertErrorBeforeRefusal(refusal.getMessage());
    }

    @Test
    public void registryFailureAfterAcceptedCallAnswers503() throws Exception {
        SuspendMessageStore store = databaseStore();
        SuspendServices.withdraw();
        MessageContext context = Contexts.parked(KEY, transport);
        axis2(context).setProperty(PassThroughConstants.SC_ACCEPTED, Boolean.TRUE);

        refused(store, context);

        assertEquals(503, status(context));
        assertEquals(Boolean.FALSE, axis2(context).getProperty(PassThroughConstants.SC_ACCEPTED));
    }

    @Test
    public void drainingAfterAcceptedCallAnswers503() throws Exception {
        SuspendMessageStore store = localStore();
        synchronized (store.handOffLock) {
            store.draining = true;
        }
        MessageContext context = Contexts.parked(KEY, transport);
        axis2(context).setProperty(PassThroughConstants.SC_ACCEPTED, Boolean.TRUE);

        refused(store, context);

        assertEquals(503, status(context));
        assertEquals(Boolean.FALSE, axis2(context).getProperty(PassThroughConstants.SC_ACCEPTED));
    }

    @Test
    public void capacityAfterAcceptedCallAnswers503() throws Exception {
        Map<String, Object> parameters = parameters(SuspendConstants.REGISTRY_NONE);
        parameters.put(SuspendConstants.PARAM_MAX_ENTRIES, "1");
        SuspendMessageStore store = store(parameters);
        store.suspend(Contexts.parked(KEY, transport), 1);
        MessageContext second = Contexts.parked("k2", transport);
        axis2(second).setProperty(PassThroughConstants.SC_ACCEPTED, Boolean.TRUE);

        refused(store, second);

        assertEquals(503, status(second));
        assertEquals(Boolean.FALSE, axis2(second).getProperty(PassThroughConstants.SC_ACCEPTED));
    }

    @Test
    public void refusalWithNoStatusClearsAcceptedFlag() throws Exception {
        SuspendMessageStore store = localStore();
        store.suspend(Contexts.parked(KEY, transport), 1);
        MessageContext second = Contexts.parked(KEY, transport);
        axis2(second).setProperty(PassThroughConstants.SC_ACCEPTED, Boolean.TRUE);

        refused(store, second);

        assertNull(status(second));
        assertEquals(Boolean.FALSE, axis2(second).getProperty(PassThroughConstants.SC_ACCEPTED));
    }

    @Test
    public void preparationFailureAfterAcceptedCallAnswersFaultStatus() throws Exception {
        SuspendMessageStore store = localStore();
        MessageContext parked = Contexts.parked(KEY, transport);
        MessageContext context = new Axis2MessageContext(axis2(parked), parked.getConfiguration(),
                parked.getEnvironment()) {
            @Override
            public SOAPEnvelope getEnvelope() {
                throw new IllegalStateException("envelope cannot be built");
            }
        };
        context.setProperty(Contexts.CORRELATION_PROPERTY, KEY);
        context.pushContinuationState(new SeqContinuationState(SequenceType.NAMED, "parked"));
        axis2(context).setProperty(PassThroughConstants.SC_ACCEPTED, Boolean.TRUE);

        SynapseException refusal = refused(store, context);
        axis2(context).setProperty(SynapseConstants.HTTP_SC, 500);

        assertEquals("envelope cannot be built", refusal.getMessage());
        assertEquals(refusal.getMessage(), context.getProperty(SynapseConstants.ERROR_MESSAGE));
        assertEquals(500, PassThroughTransportUtils.determineHttpStatusCode(axis2(context)));
        assertTrue(store.entries.isEmpty());
        assertTrue(store.earlyEvents.isEmpty());
        assertEquals(0, store.reservedEntries.get());
        assertEquals(0, store.reservedEarlyEvents.get());
        assertEquals(0, store.activeCount());
        assertNull(captured.get());
        assertTrue(table.calls().isEmpty());
    }

    @Test
    public void parksReadyInDatabaseModeWithoutWriting() throws Exception {
        SuspendMessageStore store = databaseStore();

        assertFalse(store.suspend(Contexts.parked(KEY, transport), 1));

        ParkedEntry entry = captured.get();
        assertSame(entry, store.entries.get(KEY));
        assertEquals(State.READY, entry.state());
        assertEquals(1, store.reservedEntries.get());
        assertTrue(table.calls().isEmpty());
    }

    @Test
    public void secondDrainingCheckRefuses() throws Exception {
        SuspendMessageStore store = localStore();
        CountDownLatch blocked = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        store.stepHook = step -> {
            if (SuspendMessageStore.AFTER_DRAIN_CHECK.equals(step)) {
                blocked.countDown();
                await(release);
            }
        };
        MessageContext context = Contexts.parked(KEY, transport);
        AtomicReference<Throwable> thrown = new AtomicReference<>();
        AtomicReference<Boolean> returned = new AtomicReference<>();
        Thread suspender = new Thread(() -> {
            try {
                returned.set(store.suspend(context, 1));
            } catch (Throwable t) {
                thrown.set(t);
            }
        });
        suspender.start();
        assertTrue(blocked.await(10, TimeUnit.SECONDS));

        synchronized (store.handOffLock) {
            store.draining = true;
        }
        release.countDown();
        suspender.join(10000);

        assertFalse(suspender.isAlive());
        assertNull(returned.get());
        assertTrue(thrown.get() instanceof SynapseException);
        assertEquals("Suspending store [S] is draining and parks no new flow", thrown.get().getMessage());
        assertEquals(503, status(context));
        assertTrue(store.entries.isEmpty());
        assertEquals(0, store.reservedEntries.get());
        assertEquals(0, store.activeCount());
        assertTrue(logLines.contains("Suspending store [S] refused key [k1], store draining"));
    }

    @Test
    public void localEarlyEventIsConsumed() throws Exception {
        SuspendMessageStore store = localStore();
        store.stepHook = step -> capture(store, step);
        Trigger trigger = Trigger.of("{\"a\":1}", "application/json", new HashMap<String, String>());
        store.reservedEarlyEvents.incrementAndGet();
        store.earlyEvents.put(KEY, new EarlyEvent(trigger, System.nanoTime() + TimeUnit.SECONDS.toNanos(60)));
        MessageContext context = Contexts.parked(KEY, transport);

        assertFalse(store.suspend(context, 1));

        MessageContext resumed = captured.get().context();
        assertEquals(1, environment.injected.size());
        assertSame(resumed, environment.injected.get(0));
        assertEquals(context.getMessageID(), environment.injected.get(0).getMessageID());
        assertNotSame(context, resumed);
        assertEquals("{\"a\":1}", new String(JsonUtil.jsonPayloadToByteArray(axis2(resumed)),
                StandardCharsets.UTF_8));
        assertTrue(store.earlyEvents.isEmpty());
        assertEquals(0, store.reservedEarlyEvents.get());
        assertEquals(State.CLAIMED, captured.get().state());
        assertTrue(store.entries.isEmpty());
        assertEquals(0, store.reservedEntries.get());
        assertEquals(0, store.activeJobs.get());
        assertEquals(0, store.activeCount());
    }

    @Test
    public void localEarlyEventRunsInlineWithoutPermit() throws Exception {
        SuspendMessageStore store = localStore();
        store.dispatcher = new Dispatcher(TestExecutors.direct(), 0);
        Trigger trigger = Trigger.of("{\"a\":1}", "application/json", new HashMap<String, String>());
        store.reservedEarlyEvents.incrementAndGet();
        store.earlyEvents.put(KEY, new EarlyEvent(trigger, System.nanoTime() + TimeUnit.SECONDS.toNanos(60)));

        assertFalse(store.suspend(Contexts.parked(KEY, transport), 1));

        assertEquals(1, environment.injected.size());
        assertTrue(store.entries.isEmpty());
        assertEquals(0, store.reservedEntries.get());
        assertEquals(0, store.activeJobs.get());
        assertTrue(logLines.contains(
                "Suspending store [S] has no free dispatch permit for key [k1], running inline"));
    }

    @Test
    public void defaultFailureLogsOutcomeFailureLine() throws Exception {
        SuspendMessageStore store = localStore();
        store.suspend(Contexts.parked(KEY, transport), 1);
        ParkedEntry entry = store.entries.get(KEY);
        final IllegalStateException failure = new IllegalStateException("sequence failed");
        assertTrue(entry.toClaimed());
        store.activeJobs.incrementAndGet();

        new EntryJob(store, entry) {
            @Override
            void body() throws Exception {
                throw failure;
            }
        }.run();

        String line = "Suspending store [S] outcome sequence [PendingTimeoutSeq] failed for key [k1]";
        assertEquals(Level.SEVERE, logLines.record(line).getLevel());
        assertSame(failure, logLines.record(line).getThrown());
        assertTrue(store.entries.isEmpty());
        assertEquals(0, store.reservedEntries.get());
        assertEquals(0, store.activeJobs.get());
    }

    private void assertErrorBeforeRefusal(String message) {
        String refusedLine = "Suspending store [S] refused key [k1], registry failure";
        assertEquals(Level.SEVERE, logLines.record(message).getLevel());
        assertEquals(Level.WARNING, logLines.record(refusedLine).getLevel());
        assertEquals(1, logLines.count(message));
        assertTrue(logLines.indexOf(message) < logLines.indexOf(refusedLine));
    }

    private SynapseException refused(SuspendMessageStore store, MessageContext context) {
        try {
            store.suspend(context, 1);
        } catch (SynapseException e) {
            return e;
        }
        fail("the suspend must be refused");
        return null;
    }

    private void assertRefusedAndCleaned(SuspendMessageStore store) {
        assertTrue(store.entries.isEmpty());
        assertEquals(0, store.reservedEntries.get());
        assertEquals(0, store.activeJobs.get());
        assertEquals(0, store.activeCount());
        assertNull(captured.get());
    }

    private static Object status(MessageContext context) {
        return ((Axis2MessageContext) context).getAxis2MessageContext().getProperty(SynapseConstants.HTTP_SC);
    }

    private static org.apache.axis2.context.MessageContext axis2(MessageContext context) {
        return ((Axis2MessageContext) context).getAxis2MessageContext();
    }

    private void capture(SuspendMessageStore store, String step) {
        if (SuspendMessageStore.AFTER_PUT.equals(step)) {
            captured.set(store.entries.get(KEY));
        }
    }

    private static void await(CountDownLatch latch) {
        try {
            if (!latch.await(10, TimeUnit.SECONDS)) {
                throw new IllegalStateException("the test did not release the step");
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }

    private SuspendMessageStore localStore() {
        return store(parameters(SuspendConstants.REGISTRY_NONE));
    }

    private SuspendMessageStore databaseStore() {
        SuspendServices.publish(new SuspendServices.Services(table, new CallbackWriter(table), GROUP));
        return store(parameters(SuspendConstants.REGISTRY_DATABASE));
    }

    private SuspendMessageStore store(Map<String, Object> parameters) {
        SuspendMessageStore store = new SuspendMessageStore();
        store.setName(STORE);
        store.setParameters(parameters);
        store.init(environment);
        store.sweep.cancel(false);
        store.dispatcher = new Dispatcher(TestExecutors.direct(), 10);
        store.stepHook = step -> capture(store, step);
        stores.add(store);
        return store;
    }

    private static Map<String, Object> parameters(String registryMode) {
        Map<String, Object> parameters = new HashMap<>();
        parameters.put(SuspendConstants.PARAM_CORRELATION_PROPERTY, Contexts.CORRELATION_PROPERTY);
        parameters.put(SuspendConstants.PARAM_TIMEOUT, "8000");
        parameters.put(SuspendConstants.PARAM_ON_TIMEOUT, "PendingTimeoutSeq");
        parameters.put(SuspendConstants.PARAM_ON_NOT_FOUND, "CallbackOrphanSeq");
        parameters.put(SuspendConstants.PARAM_ON_DESTROY, "PendingDestroySeq");
        parameters.put(SuspendConstants.PARAM_MAX_ENTRIES, "3000");
        parameters.put(SuspendConstants.PARAM_GRACE, "2000");
        parameters.put(SuspendConstants.PARAM_HEADERS, SuspendConstants.HEADERS_KEEP);
        parameters.put(SuspendConstants.PARAM_REGISTRY, registryMode);
        return parameters;
    }

    private static final class LogLines extends Handler {

        private final List<String> lines = new CopyOnWriteArrayList<>();
        private final List<LogRecord> records = new CopyOnWriteArrayList<>();

        // Java logging holds a logger only while something else holds it. A logger that is collected comes
        // back new and without this handler, so the handler keeps the loggers it is attached to.
        private final Logger storeLogger = Logger.getLogger(SuspendMessageStore.class.getName());
        private final Logger entryJobLogger = Logger.getLogger(EntryJob.class.getName());

        static LogLines attach() {
            LogLines handler = new LogLines();
            handler.storeLogger.addHandler(handler);
            handler.entryJobLogger.addHandler(handler);
            return handler;
        }

        void detach() {
            storeLogger.removeHandler(this);
            entryJobLogger.removeHandler(this);
        }

        @Override
        public void publish(LogRecord record) {
            lines.add(record.getMessage());
            records.add(record);
        }

        LogRecord record(String line) {
            return records.get(lines.indexOf(line));
        }

        int indexOf(String line) {
            return lines.indexOf(line);
        }

        int count(String line) {
            return Collections.frequency(lines, line);
        }

        @Override
        public void flush() {
        }

        @Override
        public void close() {
        }

        boolean contains(String line) {
            return lines.contains(line);
        }

        boolean containsText(String text) {
            for (String line : lines) {
                if (line.contains(text)) {
                    return true;
                }
            }
            return false;
        }
    }
}
