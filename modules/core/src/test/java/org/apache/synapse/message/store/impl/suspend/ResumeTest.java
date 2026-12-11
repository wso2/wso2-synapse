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

import org.apache.axis2.Constants;
import org.apache.synapse.FaultHandler;
import org.apache.synapse.MessageContext;
import org.apache.synapse.SynapseConstants;
import org.apache.synapse.SynapseException;
import org.apache.synapse.commons.json.JsonUtil;
import org.apache.synapse.core.axis2.Axis2MessageContext;
import org.apache.synapse.mediators.AbstractMediator;
import org.apache.synapse.mediators.base.SequenceMediator;
import org.apache.synapse.transport.passthru.PassThroughConstants;
import org.apache.synapse.transport.passthru.util.PassThroughTransportUtils;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNotSame;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

public class ResumeTest {

    private static final String STORE = "S";
    private static final String GROUP = "group1";
    private static final String KEY = "k1";
    private static final String BODY = "{\"result\":\"ok\"}";
    private static final String CALLBACK_PROPERTY = "CALLBACK_KEY";
    private static final long GRACE = 2000;
    private static final long RECORD_ID = 7;

    private final RecordingTable table = new RecordingTable();
    private final CallbackWriter writer = new CallbackWriter(table);
    private final RecordingTransport transport = new RecordingTransport();
    private final List<SuspendMessageStore> stores = new ArrayList<>();
    private final List<String> runs = new CopyOnWriteArrayList<>();

    private CountingEnvironment environment;
    private LogLines logLines;
    private volatile String runProperty = Contexts.CORRELATION_PROPERTY;

    @Before
    public void createEnvironment() throws Exception {
        environment = CountingEnvironment.create(TestExecutors.direct());
        environment.getSynapseConfiguration().addSequence("CallbackOrphanSeq", recording("ORPHAN"));
        logLines = LogLines.attach();
    }

    @After
    public void destroyStores() {
        logLines.detach();
        writer.stop();
        for (SuspendMessageStore store : stores) {
            if (!store.destroyed) {
                store.destroy();
            }
        }
        SuspendServices.withdraw();
    }

    @Test
    public void localHitDispatches() throws Exception {
        SuspendMessageStore store = localStore();
        store.suspend(Contexts.parked(KEY, transport), 1);
        ParkedEntry entry = store.entries.get(KEY);

        store.resume(callback(KEY));

        assertEquals(Collections.singletonList(entry.context()), environment.injected);
        assertEquals(BODY, jsonPayload(entry.context()));
        assertEquals("application/json", axis2(entry.context()).getProperty(Constants.Configuration.CONTENT_TYPE));
        assertEquals(State.CLAIMED, entry.state());
        assertTrue(store.entries.isEmpty());
        assertEquals(0, store.reservedEntries.get());
        assertEquals(0, store.activeJobs.get());
        assertTrue(store.earlyEvents.isEmpty());
        assertEquals(0, store.reservedEarlyEvents.get());
        assertTrue(runs.isEmpty());
        assertTrue(table.calls().isEmpty());
    }

    @Test
    public void localMissPutsEarlyEvent() throws Exception {
        SuspendMessageStore store = localStore();
        long before = System.nanoTime();

        store.resume(callback(KEY));

        EarlyEvent event = store.earlyEvents.get(KEY);
        assertNotNull(event);
        assertEquals(BODY, event.trigger().payload());
        assertTrue(event.expiresAtNanos() - before >= TimeUnit.MILLISECONDS.toNanos(GRACE));
        assertEquals(1, store.earlyEvents.size());
        assertEquals(1, store.reservedEarlyEvents.get());
        assertTrue(store.entries.isEmpty());
        assertTrue(environment.injected.isEmpty());
        assertTrue(runs.isEmpty());
        assertFalse(logLines.containsText("no parked flow"));
    }

    @Test
    public void localRegisteringPutsEarlyEvent() throws Exception {
        SuspendMessageStore store = localStore();
        ParkedEntry entry = registering(store, KEY);

        store.resume(callback(KEY));

        assertEquals(State.REGISTERING, entry.state());
        assertNotNull(store.earlyEvents.get(KEY));
        assertEquals(1, store.reservedEarlyEvents.get());
        assertTrue(environment.injected.isEmpty());
        assertTrue(runs.isEmpty());
        store.entries.remove(KEY);
    }

    @Test
    public void localClaimedIsDuplicate() throws Exception {
        SuspendMessageStore store = localStore();
        store.suspend(Contexts.parked(KEY, transport), 1);
        ParkedEntry entry = store.entries.get(KEY);
        assertTrue(entry.toClaimed());

        store.resume(callback(KEY));

        assertEquals(Collections.singletonList("ORPHAN(DUPLICATE, k1)"), runs);
        assertEquals(State.CLAIMED, entry.state());
        assertSame(entry, store.entries.get(KEY));
        assertTrue(store.earlyEvents.isEmpty());
        assertEquals(0, store.reservedEarlyEvents.get());
        assertTrue(environment.injected.isEmpty());
        store.entries.remove(KEY);
    }

    @Test
    public void duplicateEarlyEventIsDuplicateEvenWhenFull() throws Exception {
        SuspendMessageStore store = localStore(Contexts.CORRELATION_PROPERTY, 1);
        store.resume(callback(KEY));
        EarlyEvent first = store.earlyEvents.get(KEY);
        assertEquals(1, store.reservedEarlyEvents.get());

        store.resume(callback(KEY));

        assertEquals(Collections.singletonList("ORPHAN(DUPLICATE, k1)"), runs);
        assertSame(first, store.earlyEvents.get(KEY));
        assertEquals(1, store.earlyEvents.size());
        assertEquals(1, store.reservedEarlyEvents.get());
        assertTrue(logLines.contains(
                "Suspending store [S] no parked flow for key [k1], reason DUPLICATE, running CallbackOrphanSeq"));
    }

    @Test
    public void earlyCapacityAcrossStripes() throws Exception {
        final SuspendMessageStore store = localStore(Contexts.CORRELATION_PROPERTY, 1);
        assertNotSame(store.stripe("a"), store.stripe("b"));
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            for (int run = 0; run < 200; run++) {
                runs.clear();
                CyclicBarrier barrier = new CyclicBarrier(2);
                Future<?> first = pool.submit(resumeFrom(barrier, store, callback("a")));
                Future<?> second = pool.submit(resumeFrom(barrier, store, callback("b")));
                first.get(10, TimeUnit.SECONDS);
                second.get(10, TimeUnit.SECONDS);

                assertEquals(1, store.earlyEvents.size());
                assertEquals(1, store.reservedEarlyEvents.get());
                String kept = store.earlyEvents.keySet().iterator().next();
                String refused = "a".equals(kept) ? "b" : "a";
                assertEquals(Collections.singletonList("ORPHAN(NOT_FOUND, " + refused + ")"), runs);

                assertNotNull(store.takeEarly(kept, null));
                assertTrue(store.earlyEvents.isEmpty());
                assertEquals(0, store.reservedEarlyEvents.get());
            }
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    public void localOrphanCarriesCallbackKeyUnderConfiguredProperty() throws Exception {
        SuspendMessageStore store = localStore(CALLBACK_PROPERTY, 1);
        store.resume(callback(CALLBACK_PROPERTY, KEY));
        MessageContext second = callback(CALLBACK_PROPERTY, "k2");
        second.setProperty(Contexts.CORRELATION_PROPERTY, "other");

        store.resume(second);

        assertEquals(Collections.singletonList("ORPHAN(NOT_FOUND, k2)"), runs);
        assertTrue(logLines.contains(
                "Suspending store [S] no parked flow for key [k2], reason NOT_FOUND, running CallbackOrphanSeq"));
    }

    @Test
    public void earlyClosedCallbackRunsStoreGone() throws Exception {
        SuspendMessageStore store = localStore();
        store.earlyClosed = true;

        store.resume(callback(KEY));

        assertEquals(Collections.singletonList("ORPHAN(STORE_GONE, k1)"), runs);
        assertTrue(store.earlyEvents.isEmpty());
        assertEquals(0, store.reservedEarlyEvents.get());
        assertTrue(environment.injected.isEmpty());
    }

    @Test
    public void databaseLocalHitDispatches() throws Exception {
        SuspendMessageStore store = databaseStore();
        store.suspend(Contexts.parked(KEY, transport), 1);
        ParkedEntry entry = store.entries.get(KEY);

        store.resume(callback(KEY));

        assertEquals(Collections.singletonList(entry.context()), environment.injected);
        assertTrue(table.calls().isEmpty());
        assertTrue(store.entries.isEmpty());
        assertEquals(0, store.reservedEntries.get());
        assertEquals(0, store.activeJobs.get());
        assertTrue(table.keys().isEmpty());
    }

    @Test
    public void resumeWithoutServicesFailsClosed() throws Exception {
        SuspendMessageStore store = databaseStore();
        SuspendServices.withdraw();
        MessageContext callback = callback(KEY);

        SynapseException refusal = refused(store, callback);

        String message = "Suspending store [S] cannot use the database registry, "
                + "no datasource is configured for suspending stores. The operation is refused";
        assertEquals(message, refusal.getMessage());
        assertEquals(message, callback.getProperty(SynapseConstants.ERROR_MESSAGE));
        assertNull(status(callback));
        assertTrue(table.calls().isEmpty());
        assertErrorBeforeRefusal(message);
    }

    @Test
    public void databaseMissWritesEntry() throws Exception {
        SuspendMessageStore store = databaseStore();
        long before = System.currentTimeMillis();

        store.resume(callback(KEY));

        List<OpenEntry> open = table.readOpen(0);
        assertEquals(1, open.size());
        assertEquals(STORE, open.get(0).storeName());
        assertEquals(KEY, open.get(0).correlationKey());
        TriggerRecord record = table.readContent(Collections.singletonList(open.get(0).id())).get(0);
        assertEquals(GROUP, record.groupId());
        assertEquals("application/json", record.contentType());
        assertEquals(BODY, record.payload());
        assertTrue(record.createdAtMillis() >= before);
        assertTrue(record.createdAtMillis() <= System.currentTimeMillis());
        assertTrue(runs.isEmpty());
        assertTrue(environment.injected.isEmpty());
        assertTrue(store.entries.isEmpty());
    }

    @Test
    public void databaseWriteFailureRefusesTheCallback() throws Exception {
        SuspendMessageStore store = databaseStore();
        table.failInsertOfKey(KEY);
        MessageContext callback = callback(KEY);

        SynapseException refusal = refused(store, callback);

        String message = "Suspending store [S] could not keep the callback for key [k1], insert of key k1 failed. "
                + "The callback is refused";
        assertEquals(SynapseException.class, refusal.getClass());
        assertEquals(message, refusal.getMessage());
        assertEquals(message, callback.getProperty(SynapseConstants.ERROR_MESSAGE));
        assertNull(status(callback));
        assertTrue(table.keys().isEmpty());
        assertTrue(runs.isEmpty());
        assertTrue(environment.injected.isEmpty());
        assertErrorBeforeRefusal(message);
    }

    @Test
    public void orphanJobRunsTheNotFoundSequenceOnce() throws Exception {
        databaseStore();
        TriggerRecord record = entryRecord(STORE, KEY, "application/json", BODY);

        new OrphanJob(record, SuspendConstants.REASON_EXPIRED_EVENT).run();

        assertEquals(Collections.singletonList("ORPHAN(EXPIRED_EVENT, k1)"), runs);
        assertTrue(table.calls().isEmpty());
        assertEquals(1, logLines.count("Suspending store [S] no parked flow for key [k1], reason EXPIRED_EVENT, "
                + "running CallbackOrphanSeq"));
    }

    @Test
    public void orphanFromEntryCarriesEntryKeyUnderConfiguredProperty() throws Exception {
        store(parameters(SuspendConstants.REGISTRY_DATABASE, CALLBACK_PROPERTY, 3000));
        TriggerRecord record = entryRecord(STORE, "k9", "application/json", BODY);

        new OrphanJob(record, SuspendConstants.REASON_EXPIRED_EVENT).run();

        assertEquals(Collections.singletonList("ORPHAN(EXPIRED_EVENT, k9)"), runs);
        assertTrue(logLines.contains(
                "Suspending store [S] no parked flow for key [k9], reason EXPIRED_EVENT, running CallbackOrphanSeq"));
    }

    @Test
    public void orphanJobForUnknownStoreLogsStoreGone() throws Exception {
        databaseStore();
        TriggerRecord record = entryRecord("GONE", KEY, "application/json", BODY);
        String line = "Suspending store [GONE] named by a callback entry for key [k1] is not deployed on this node, "
                + "entry removed";

        new OrphanJob(record, SuspendConstants.REASON_EXPIRED_EVENT).run();

        assertTrue(runs.isEmpty());
        assertTrue(table.calls().isEmpty());
        assertEquals(1, logLines.count(line));
        assertEquals(Level.WARNING, logLines.record(line).getLevel());
    }

    @Test
    public void orphanJobFailureNamesNotFoundSequence() throws Exception {
        databaseStore();
        TriggerRecord record = entryRecord(STORE, KEY, "application/xml", "<result>ok");
        String line = "Suspending store [S] outcome sequence [CallbackOrphanSeq] failed for key [k1]";

        new OrphanJob(record, SuspendConstants.REASON_EXPIRED_EVENT).run();

        assertEquals(1, logLines.count(line));
        assertEquals(Level.SEVERE, logLines.record(line).getLevel());
        assertTrue(logLines.record(line).getThrown() instanceof SynapseException);
        assertTrue(logLines.record(line).getThrown().getMessage().startsWith(
                "Suspending store could not install the trigger payload for key [k1], "));
        assertTrue(runs.isEmpty());
        assertTrue(table.calls().isEmpty());
    }

    @Test
    public void orphanContextHeadersIgnoreCase() throws Exception {
        Map<String, String> headers = new HashMap<>();
        headers.put("Authorization", "Bearer abc");
        headers.put("X-Custom", "one");
        Trigger trigger = Trigger.of(BODY, "application/json", headers);

        MessageContext context = OrphanContextFactory.create(environment, trigger, STORE, KEY, CALLBACK_PROPERTY,
                SuspendConstants.REASON_NOT_FOUND);

        Map<?, ?> found = (Map<?, ?>) ((Axis2MessageContext) context).getAxis2MessageContext()
                .getProperty(org.apache.axis2.context.MessageContext.TRANSPORT_HEADERS);
        assertEquals(2, found.size());
        assertEquals("Bearer abc", found.get("authorization"));
        assertEquals("one", found.get("x-custom"));
        assertEquals(KEY, context.getProperty(CALLBACK_PROPERTY));
    }

    @Test
    public void resumeJobInjectsWithMarker() throws Exception {
        SuspendMessageStore store = localStore();
        MessageContext context = Contexts.parked(KEY, transport);
        ((Axis2MessageContext) context).setContinuationEnabled(true);
        axis2(context).setProperty(SynapseConstants.HTTP_SC, 202);
        axis2(context).setProperty(PassThroughConstants.SC_ACCEPTED, Boolean.TRUE);
        axis2(context).setProperty(PassThroughConstants.NO_ENTITY_BODY, Boolean.TRUE);
        store.suspend(context, 1);
        MessageContext parked = store.entries.get(KEY).context();
        parked.getPropertyKeySet().remove(SynapseConstants.CONTINUATION_CALL);
        final AtomicReference<Object> marker = new AtomicReference<>();
        environment.onInject = injected -> marker.set(injected.getProperty(SynapseConstants.CONTINUATION_CALL));

        store.resume(callback(KEY));

        assertEquals(1, environment.injected.size());
        assertSame(parked, environment.injected.get(0));
        assertEquals(context.getMessageID(), environment.injected.get(0).getMessageID());
        assertEquals(Boolean.TRUE, marker.get());
        assertEquals(BODY, jsonPayload(parked));
        assertEquals("application/json", axis2(parked).getProperty(Constants.Configuration.MESSAGE_TYPE));
        assertEquals("application/json", axis2(parked).getProperty(Constants.Configuration.CONTENT_TYPE));
        assertNull(status(parked));
        assertEquals(Boolean.FALSE, axis2(parked).getProperty(PassThroughConstants.SC_ACCEPTED));
        assertNull(axis2(parked).getProperty(PassThroughConstants.NO_ENTITY_BODY));
        assertEquals(Collections.singletonMap("Content-Type", "application/json"),
                axis2(parked).getProperty(org.apache.axis2.context.MessageContext.TRANSPORT_HEADERS));
        assertEquals(1, parked.getContinuationStateStack().size());
        assertEquals(0, store.activeJobs.get());
        assertTrue(transport.sent().isEmpty());
    }

    @Test
    public void resumeJobDetachesBeforeBody() throws Exception {
        final SuspendMessageStore store = localStore();
        store.suspend(Contexts.parked(KEY, transport), 1);
        final List<Object> seen = new CopyOnWriteArrayList<>();
        environment.onInject = injected -> {
            seen.add(store.entries.isEmpty());
            seen.add(store.reservedEntries.get());
            seen.add(store.activeJobs.get());
        };

        store.resume(callback(KEY));

        assertEquals(Arrays.<Object>asList(true, 0, 1), seen);
        assertEquals(1, environment.injected.size());
        assertEquals(0, store.activeJobs.get());
    }

    @Test
    public void resumeJobFaultHandlerRunsOnException() throws Exception {
        SuspendMessageStore store = databaseStore();
        MessageContext context = Contexts.parked(KEY, transport);
        final AtomicInteger handled = new AtomicInteger();
        context.pushFaultHandler(new FaultHandler() {
            @Override
            public void onFault(MessageContext faulted) {
                handled.incrementAndGet();
            }
        });
        store.suspend(context, 1);
        MessageContext parked = store.entries.get(KEY).context();
        final RuntimeException failure = new IllegalStateException("inject broke");
        environment.onInject = injected -> {
            throw failure;
        };

        store.resume(callback(KEY));

        assertEquals(1, handled.get());
        assertTrue(parked.getFaultStack().isEmpty());
        assertEquals(500, status(parked));
        assertSame(failure, parked.getProperty(SynapseConstants.ERROR_EXCEPTION));
        assertEquals("inject broke", parked.getProperty(SynapseConstants.ERROR_MESSAGE));
        assertEquals(0, store.activeJobs.get());
        assertTrue(table.calls().isEmpty());
        assertTrue(table.keys().isEmpty());
        assertTrue(store.entries.isEmpty());
        assertEquals(0, store.reservedEntries.get());
        assertTrue(transport.sent().isEmpty());
        assertFalse(logLines.containsText("no fault handler was found"));
    }

    @Test
    public void resumeJobEmptyFaultStackAnswers500() throws Exception {
        SuspendMessageStore store = localStore();
        store.suspend(Contexts.parked(KEY, transport), 1);
        final RuntimeException failure = new IllegalStateException("inject broke");
        environment.onInject = injected -> {
            throw failure;
        };
        String line = "Suspending store [S] resume of key [k1] failed and no fault handler was found, "
                + "answering 500";

        store.resume(callback(KEY));

        assertEquals(Collections.<Object>singletonList(500), transport.sent());
        assertEquals(1, logLines.count(line));
        assertEquals(Level.SEVERE, logLines.record(line).getLevel());
        assertSame(failure, logLines.record(line).getThrown());
        assertEquals(0, store.activeJobs.get());
        assertTrue(store.entries.isEmpty());
        assertEquals(0, store.reservedEntries.get());
    }

    @Test
    public void installFailureGoesToFaultHandler() throws Exception {
        SuspendMessageStore store = localStore();
        MessageContext context = Contexts.parked(KEY, transport);
        final AtomicInteger handled = new AtomicInteger();
        context.pushFaultHandler(new FaultHandler() {
            @Override
            public void onFault(MessageContext faulted) {
                handled.incrementAndGet();
            }
        });
        store.suspend(context, 1);
        ParkedEntry entry = store.entries.get(KEY);
        MessageContext parked = entry.context();
        assertTrue(entry.toClaimed());

        store.dispatchClaimed(entry, Trigger.of("<result>ok", "application/xml", null));

        assertEquals(1, handled.get());
        assertEquals(500, status(parked));
        assertTrue(((String) parked.getProperty(SynapseConstants.ERROR_MESSAGE)).startsWith(
                "Suspending store could not install the trigger payload for key [k1], "));
        assertTrue(environment.injected.isEmpty());
        assertEquals(0, store.activeJobs.get());
        assertTrue(store.entries.isEmpty());
    }

    @Test
    public void blockedInlineContinuationKeepsCountsRight() throws Exception {
        final SuspendMessageStore store = localStore();
        store.dispatcher = new Dispatcher(TestExecutors.direct(), 0);
        store.suspend(Contexts.parked(KEY, transport), 1);
        final CountDownLatch entered = new CountDownLatch(1);
        final CountDownLatch release = new CountDownLatch(1);
        environment.onInject = injected -> {
            entered.countDown();
            await(release);
        };
        AtomicReference<Throwable> thrown = new AtomicReference<>();
        Thread callback = startResume(store, callback(KEY), thrown);
        await(entered);

        assertTrue(store.entries.isEmpty());
        assertEquals(0, store.reservedEntries.get());
        assertEquals(1, store.activeJobs.get());
        assertEquals(1, store.activeCount());

        release.countDown();
        callback.join(10000);

        assertFalse(callback.isAlive());
        assertNull(thrown.get());
        assertEquals(0, store.activeJobs.get());
        assertEquals(0, store.activeCount());
        assertEquals(1, environment.injected.size());
        assertTrue(logLines.contains(
                "Suspending store [S] has no free dispatch permit for key [k1], running inline"));
    }

    @Test
    public void unsupportedContentTypeAfterAcceptedCallAnswersFaultStatus() throws Exception {
        SuspendMessageStore store = localStore();
        MessageContext callback = callback(KEY);
        axis2(callback).setProperty(Constants.Configuration.CONTENT_TYPE, "text/plain");

        assertRejectedAfterAcceptedCall(store, callback,
                "Callback trigger for key [k1] refused, content type [text/plain] is not JSON or XML");
    }

    @Test
    public void emptyBodyAfterAcceptedCallAnswersFaultStatus() throws Exception {
        SuspendMessageStore store = localStore();
        MessageContext callback = Contexts.xml("<result>ok</result>");
        callback.getEnvelope().getBody().getFirstElement().detach();
        callback.setProperty(Contexts.CORRELATION_PROPERTY, KEY);
        axis2(callback).setProperty(Constants.Configuration.CONTENT_TYPE, "application/json");

        assertRejectedAfterAcceptedCall(store, callback, "Callback trigger for key [k1] refused, the body is empty");
    }

    @Test
    public void oversizedTriggerAfterAcceptedCallAnswersFaultStatus() throws Exception {
        long pollIntervalMillis = SuspendServices.pollIntervalMillis();
        long writeWaitMillis = SuspendServices.writeWaitMillis();
        long maxTriggerBytes = SuspendServices.maxTriggerBytes();
        long drainTimeoutMillis = SuspendServices.drainTimeoutMillis();
        SuspendServices.configure(pollIntervalMillis, writeWaitMillis, 1024, drainTimeoutMillis);
        try {
            SuspendMessageStore store = databaseStore();
            char[] filler = new char[2048];
            Arrays.fill(filler, 'x');
            String body = "{\"result\":\"" + new String(filler) + "\"}";
            MessageContext callback = Contexts.json(body);
            callback.setProperty(Contexts.CORRELATION_PROPERTY, KEY);
            axis2(callback).setProperty(Constants.Configuration.CONTENT_TYPE, "application/json");

            assertRejectedAfterAcceptedCall(store, callback, "Callback trigger for key [k1] refused, "
                    + body.length() + " bytes exceed the limit of 1024 bytes");
        } finally {
            SuspendServices.configure(pollIntervalMillis, writeWaitMillis, maxTriggerBytes, drainTimeoutMillis);
        }
    }

    @Test
    public void resumedCallbackKeepsItsAcceptedFlag() throws Exception {
        SuspendMessageStore store = localStore();
        MessageContext request = Contexts.parked(KEY, transport);
        store.suspend(request, 1);
        MessageContext parked = store.entries.get(KEY).context();
        MessageContext callback = callback(KEY);
        axis2(callback).setProperty(PassThroughConstants.SC_ACCEPTED, Boolean.TRUE);

        store.resume(callback);

        assertEquals(1, environment.injected.size());
        assertSame(parked, environment.injected.get(0));
        assertEquals(request.getMessageID(), environment.injected.get(0).getMessageID());
        assertEquals(Boolean.TRUE, axis2(callback).getProperty(PassThroughConstants.SC_ACCEPTED));
        assertEquals(202, PassThroughTransportUtils.determineHttpStatusCode(axis2(callback)));
        assertTrue(store.entries.isEmpty());
        assertEquals(0, store.reservedEntries.get());
        assertEquals(0, store.activeJobs.get());
    }

    private void assertRejectedAfterAcceptedCall(SuspendMessageStore store, MessageContext callback,
                                                 String message) {
        axis2(callback).setProperty(PassThroughConstants.SC_ACCEPTED, Boolean.TRUE);
        try {
            store.resume(callback);
            fail("the callback must be rejected");
        } catch (SynapseException e) {
            assertEquals(message, e.getMessage());
        }
        axis2(callback).setProperty(SynapseConstants.HTTP_SC, 500);

        assertEquals(500, PassThroughTransportUtils.determineHttpStatusCode(axis2(callback)));
        assertTrue(store.earlyEvents.isEmpty());
        assertEquals(0, store.reservedEarlyEvents.get());
        assertTrue(store.entries.isEmpty());
        assertEquals(0, store.reservedEntries.get());
        assertEquals(0, store.activeJobs.get());
        assertTrue(environment.injected.isEmpty());
        assertTrue(runs.isEmpty());
        assertTrue(table.calls().isEmpty());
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

    private void assertErrorBeforeRefusal(String message) {
        String refusedLine = "Suspending store [S] refused key [k1], registry failure";
        assertEquals(Level.SEVERE, logLines.record(message).getLevel());
        assertEquals(Level.WARNING, logLines.record(refusedLine).getLevel());
        assertEquals(1, logLines.count(message));
        assertTrue(logLines.indexOf(message) < logLines.indexOf(refusedLine));
    }

    private SynapseException refused(SuspendMessageStore store, MessageContext callback) {
        try {
            store.resume(callback);
        } catch (SynapseException e) {
            return e;
        }
        fail("the resume must be refused");
        return null;
    }

    private static Runnable resumeFrom(final CyclicBarrier barrier, final SuspendMessageStore store,
                                       final MessageContext callback) {
        return () -> {
            try {
                barrier.await(10, TimeUnit.SECONDS);
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
            store.resume(callback);
        };
    }

    private static Thread startResume(SuspendMessageStore store, MessageContext callback,
                                      AtomicReference<Throwable> thrown) {
        Thread thread = new Thread(() -> {
            try {
                store.resume(callback);
            } catch (Throwable t) {
                thrown.set(t);
            }
        });
        thread.start();
        return thread;
    }

    private static Object status(MessageContext context) {
        return axis2(context).getProperty(SynapseConstants.HTTP_SC);
    }

    private static org.apache.axis2.context.MessageContext axis2(MessageContext context) {
        return ((Axis2MessageContext) context).getAxis2MessageContext();
    }

    private static String jsonPayload(MessageContext context) {
        return new String(JsonUtil.jsonPayloadToByteArray(axis2(context)), StandardCharsets.UTF_8);
    }

    private SequenceMediator recording(final String label) {
        SequenceMediator sequence = new SequenceMediator();
        sequence.addChild(new AbstractMediator() {
            @Override
            public boolean mediate(MessageContext context) {
                Object reason = context.getProperty(SuspendConstants.PROP_SUSPEND_REASON);
                runs.add(label + "(" + (reason == null ? "" : reason + ", ") + context.getProperty(runProperty)
                        + ")");
                return true;
            }

            @Override
            public boolean isContentAware() {
                return false;
            }
        });
        return sequence;
    }

    private ParkedEntry registering(SuspendMessageStore store, String key) throws Exception {
        ParkedEntry entry = new ParkedEntry(key, Contexts.parked(key, transport),
                System.nanoTime() + TimeUnit.SECONDS.toNanos(60));
        store.entries.put(key, entry);
        return entry;
    }

    private static MessageContext callback(String key) throws Exception {
        return callback(Contexts.CORRELATION_PROPERTY, key);
    }

    private static MessageContext callback(String property, String key) throws Exception {
        MessageContext context = Contexts.json(BODY);
        ((Axis2MessageContext) context).getAxis2MessageContext().setProperty(Constants.Configuration.CONTENT_TYPE,
                "application/json");
        context.setProperty(property, key);
        return context;
    }

    private SuspendMessageStore localStore() {
        return localStore(Contexts.CORRELATION_PROPERTY, 3000);
    }

    private SuspendMessageStore localStore(String correlationProperty, int maxEntries) {
        return store(parameters(SuspendConstants.REGISTRY_NONE, correlationProperty, maxEntries));
    }

    private static TriggerRecord entryRecord(String storeName, String key, String contentType, String payload) {
        return new TriggerRecord(RECORD_ID, GROUP, storeName, key, contentType, new HashMap<String, String>(),
                payload, 1);
    }

    private SuspendMessageStore databaseStore() {
        writer.start();
        SuspendServices.publish(new SuspendServices.Services(table, writer, GROUP));
        return store(parameters(SuspendConstants.REGISTRY_DATABASE, Contexts.CORRELATION_PROPERTY, 3000));
    }

    private SuspendMessageStore store(Map<String, Object> parameters) {
        SuspendMessageStore store = new SuspendMessageStore();
        store.setName(STORE);
        store.setParameters(parameters);
        store.init(environment);
        store.sweep.cancel(false);
        runProperty = (String) parameters.get(SuspendConstants.PARAM_CORRELATION_PROPERTY);
        store.dispatcher = new Dispatcher(TestExecutors.direct(), 10);
        stores.add(store);
        return store;
    }

    private static Map<String, Object> parameters(String registryMode, String correlationProperty, int maxEntries) {
        Map<String, Object> parameters = new HashMap<>();
        parameters.put(SuspendConstants.PARAM_CORRELATION_PROPERTY, correlationProperty);
        parameters.put(SuspendConstants.PARAM_TIMEOUT, "8000");
        parameters.put(SuspendConstants.PARAM_ON_TIMEOUT, "PendingTimeoutSeq");
        parameters.put(SuspendConstants.PARAM_ON_NOT_FOUND, "CallbackOrphanSeq");
        parameters.put(SuspendConstants.PARAM_ON_DESTROY, "PendingDestroySeq");
        parameters.put(SuspendConstants.PARAM_MAX_ENTRIES, String.valueOf(maxEntries));
        parameters.put(SuspendConstants.PARAM_GRACE, String.valueOf(GRACE));
        parameters.put(SuspendConstants.PARAM_HEADERS, SuspendConstants.HEADERS_KEEP);
        parameters.put(SuspendConstants.PARAM_REGISTRY, registryMode);
        return parameters;
    }

    private static final class LogLines extends Handler {

        private static final Class<?>[] SOURCES = {SuspendMessageStore.class, SuspendServices.class,
                EntryJob.class, ResumeJob.class, OrphanJob.class, OutcomeRunner.class};

        private final List<String> lines = new CopyOnWriteArrayList<>();
        private final List<LogRecord> records = new CopyOnWriteArrayList<>();

        // Java logging holds a logger only while something else holds it. A logger that is collected comes
        // back new and without this handler, so the handler keeps the loggers it is attached to.
        private final List<Logger> loggers = new CopyOnWriteArrayList<>();

        static LogLines attach() {
            LogLines handler = new LogLines();
            for (Class<?> source : SOURCES) {
                Logger logger = Logger.getLogger(source.getName());
                logger.addHandler(handler);
                handler.loggers.add(logger);
            }
            return handler;
        }

        void detach() {
            for (Logger logger : loggers) {
                logger.removeHandler(this);
            }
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
