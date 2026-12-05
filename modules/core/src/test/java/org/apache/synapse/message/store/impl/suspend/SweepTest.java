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
import org.apache.synapse.MessageContext;
import org.apache.synapse.core.axis2.Axis2MessageContext;
import org.apache.synapse.mediators.AbstractMediator;
import org.apache.synapse.mediators.base.SequenceMediator;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import java.util.ArrayList;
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
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

public class SweepTest {

    private static final String STORE = "S";
    private static final String GROUP = "group1";
    private static final String KEY = "k1";
    private static final String BODY = "{\"result\":\"ok\"}";
    private static final long SHORT_TIMEOUT = 1;
    private static final long LONG_TIMEOUT = 60000;
    private static final long SHORT_GRACE = 1;
    private static final long LONG_GRACE = 60000;

    private final RecordingTable table = new RecordingTable();
    private final RecordingTransport transport = new RecordingTransport();
    private final List<SuspendMessageStore> stores = new ArrayList<>();
    private final List<String> runs = new CopyOnWriteArrayList<>();

    private CountingEnvironment environment;
    private LogLines logLines;

    @Before
    public void createEnvironment() throws Exception {
        environment = CountingEnvironment.create(TestExecutors.direct());
        environment.getSynapseConfiguration().addSequence("CallbackOrphanSeq", recording("ORPHAN"));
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
    public void expiredEntryTimesOutOnce() throws Exception {
        SuspendMessageStore store = databaseStore(SHORT_TIMEOUT);
        store.suspend(parkedWithOutcomes(KEY), 1);
        ParkedEntry entry = store.entries.get(KEY);
        awaitExpiry(entry);

        store.sweep();
        store.sweep();

        assertEquals(Collections.singletonList("TIMEOUT(k1)"), runs);
        assertEquals(1, logLines.count(
                "Suspending store [S] timed out key [k1] after 1 ms, running PendingTimeoutSeq"));
        assertEquals(State.CLAIMED, entry.state());
        assertTrue(store.entries.isEmpty());
        assertEquals(0, store.reservedEntries.get());
        assertEquals(0, store.activeJobs.get());
        assertEquals(0, store.activeCount());
        assertTrue(table.calls().isEmpty());
        assertTrue(environment.injected.isEmpty());
        assertFalse(logLines.containsText("sweep failed"));
    }

    @Test
    public void unexpiredAndRegisteringEntriesAreLeft() throws Exception {
        SuspendMessageStore store = localStore(LONG_TIMEOUT, LONG_GRACE);
        store.suspend(parkedWithOutcomes(KEY), 1);
        ParkedEntry ready = store.entries.get(KEY);
        ParkedEntry registering = new ParkedEntry("k2", parkedWithOutcomes("k2"), System.nanoTime() - 1);
        store.entries.put("k2", registering);

        store.sweep();

        assertEquals(State.READY, ready.state());
        assertEquals(State.REGISTERING, registering.state());
        assertSame(ready, store.entries.get(KEY));
        assertSame(registering, store.entries.get("k2"));
        assertEquals(0, store.activeJobs.get());
        assertTrue(runs.isEmpty());
        store.entries.remove("k2");
    }

    @Test
    public void sweepWithoutServicesTimesOutTheEntry() throws Exception {
        SuspendMessageStore store = databaseStore(SHORT_TIMEOUT);
        store.suspend(parkedWithOutcomes(KEY), 1);
        ParkedEntry entry = store.entries.get(KEY);
        awaitExpiry(entry);
        SuspendServices.withdraw();

        store.sweep();

        assertEquals(Collections.singletonList("TIMEOUT(k1)"), runs);
        assertTrue(store.entries.isEmpty());
        assertEquals(0, store.reservedEntries.get());
        assertEquals(0, store.activeJobs.get());
        assertTrue(table.calls().isEmpty());
        assertFalse(logLines.containsText("sweep failed"));
    }

    @Test
    public void resumeRacingSweepSettlesOnce() throws Exception {
        final SuspendMessageStore store = localStore(SHORT_TIMEOUT, LONG_GRACE);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            for (int run = 0; run < 20; run++) {
                runs.clear();
                environment.injected.clear();
                final String key = "k" + run;
                store.suspend(parkedWithOutcomes(key), 1);
                ParkedEntry entry = store.entries.get(key);
                awaitExpiry(entry);
                final MessageContext callback = callback(key);
                CyclicBarrier barrier = new CyclicBarrier(2);
                Future<?> resume = pool.submit(released(barrier, () -> store.resume(callback)));
                Future<?> sweep = pool.submit(released(barrier, store::sweep));
                resume.get(10, TimeUnit.SECONDS);
                sweep.get(10, TimeUnit.SECONDS);

                int timeouts = Collections.frequency(runs, "TIMEOUT(" + key + ")");
                assertEquals("run " + run + " gave " + runs, 1, environment.injected.size() + timeouts);
                assertEquals(State.CLAIMED, entry.state());
                assertTrue(store.entries.isEmpty());
                assertEquals(0, store.reservedEntries.get());
                assertEquals(0, store.activeJobs.get());
                store.takeEarly(key, null);
            }
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    public void rejectedSweepPutsBack() throws Exception {
        SuspendMessageStore store = databaseStore(SHORT_TIMEOUT);
        store.dispatcher = new Dispatcher(TestExecutors.direct(), 0);
        store.suspend(parkedWithOutcomes(KEY), 1);
        ParkedEntry entry = store.entries.get(KEY);
        awaitExpiry(entry);
        String line = "Suspending store [S] put back 1 claims, no free dispatch permit";

        store.sweep();

        assertEquals(State.READY, entry.state());
        assertSame(entry, store.entries.get(KEY));
        assertEquals(1, store.reservedEntries.get());
        assertEquals(0, store.activeJobs.get());
        assertEquals(1, store.activeCount());
        assertTrue(runs.isEmpty());
        assertEquals(1, logLines.count(line));
        assertEquals(Level.WARNING, logLines.record(line).getLevel());
        assertTrue(table.calls().isEmpty());

        store.dispatcher = new Dispatcher(TestExecutors.direct(), 10);
        store.sweep();

        assertEquals(1, logLines.count(line));
        assertEquals(Collections.singletonList("TIMEOUT(k1)"), runs);
        assertTrue(store.entries.isEmpty());
        assertEquals(0, store.reservedEntries.get());
        assertEquals(0, store.activeJobs.get());
        assertTrue(table.calls().isEmpty());
    }

    @Test
    public void rejectedSweepWhileDrainingHandsOff() throws Exception {
        SuspendMessageStore store = databaseStore(SHORT_TIMEOUT);
        store.dispatcher = new Dispatcher(TestExecutors.direct(), 0);
        store.suspend(parkedWithOutcomes(KEY), 1);
        ParkedEntry entry = store.entries.get(KEY);
        awaitExpiry(entry);
        synchronized (store.handOffLock) {
            store.draining = true;
        }
        String line = "Suspending store [S] handed key [k1] to the destroy path";

        store.sweep();

        assertEquals(State.CLAIMED, entry.state());
        assertSame(entry, store.destroyQueue.peek());
        assertEquals(1, store.destroyQueue.size());
        assertSame(entry, store.entries.get(KEY));
        assertEquals(1, store.reservedEntries.get());
        assertEquals(0, store.activeJobs.get());
        assertTrue(runs.isEmpty());
        assertEquals(1, logLines.count(line));
        assertTrue(table.calls().isEmpty());

        store.sweep();

        assertEquals(1, store.destroyQueue.size());
        assertEquals(1, logLines.count(line));
        store.destroyQueue.clear();
        store.entries.remove(KEY);
    }

    @Test
    public void localEarlyExpiryRunsOrphanOnce() throws Exception {
        SuspendMessageStore store = localStore(LONG_TIMEOUT, SHORT_GRACE);
        store.resume(callback(KEY));
        awaitExpiry(store.earlyEvents.get(KEY));

        store.sweep();
        store.sweep();

        assertEquals(Collections.singletonList("ORPHAN(EXPIRED_EVENT, k1)"), runs);
        assertEquals(1, logLines.count("Suspending store [S] no parked flow for key [k1], "
                + "reason EXPIRED_EVENT, running CallbackOrphanSeq"));
        assertTrue(store.earlyEvents.isEmpty());
        assertEquals(0, store.reservedEarlyEvents.get());
        assertTrue(environment.injected.isEmpty());
        assertTrue(table.calls().isEmpty());
    }

    @Test
    public void earlyEventInsideGraceIsLeft() throws Exception {
        SuspendMessageStore store = localStore(LONG_TIMEOUT, LONG_GRACE);
        store.resume(callback(KEY));
        EarlyEvent event = store.earlyEvents.get(KEY);

        store.sweep();

        assertSame(event, store.earlyEvents.get(KEY));
        assertEquals(1, store.reservedEarlyEvents.get());
        assertTrue(runs.isEmpty());
        assertSame(event, store.takeEarly(KEY, null));
    }

    @Test
    public void rejectedEarlyExpiryKeepsEvent() throws Exception {
        SuspendMessageStore store = localStore(LONG_TIMEOUT, SHORT_GRACE);
        store.dispatcher = new Dispatcher(TestExecutors.direct(), 0);
        store.resume(callback(KEY));
        EarlyEvent event = store.earlyEvents.get(KEY);
        awaitExpiry(event);

        store.sweep();

        assertSame(event, store.earlyEvents.get(KEY));
        assertEquals(1, store.earlyEvents.size());
        assertEquals(1, store.reservedEarlyEvents.get());
        assertTrue(runs.isEmpty());

        store.dispatcher = new Dispatcher(TestExecutors.direct(), 10);
        store.sweep();

        assertEquals(Collections.singletonList("ORPHAN(EXPIRED_EVENT, k1)"), runs);
        assertTrue(store.earlyEvents.isEmpty());
        assertEquals(0, store.reservedEarlyEvents.get());
    }

    @Test
    public void suspendTakesEventBeforeExpiryJob() throws Exception {
        CountDownLatch gate = new CountDownLatch(1);
        ExecutorService gated = TestExecutors.gated(gate);
        try {
            SuspendMessageStore store = localStore(LONG_TIMEOUT, SHORT_GRACE);
            store.dispatcher = new Dispatcher(gated, 10);
            store.resume(callback(KEY));
            EarlyEvent event = store.earlyEvents.get(KEY);
            awaitExpiry(event);

            store.sweep();

            assertSame(event, store.earlyEvents.get(KEY));
            assertEquals(1, store.reservedEarlyEvents.get());
            assertEquals(9, store.dispatcher.permits.availablePermits());

            MessageContext parked = Contexts.parked(KEY, transport);
            assertFalse(store.suspend(parked, 1));
            ParkedEntry entry = store.entries.get(KEY);
            assertNotNull(entry);

            assertTrue(store.earlyEvents.isEmpty());
            assertEquals(0, store.reservedEarlyEvents.get());
            assertEquals(8, store.dispatcher.permits.availablePermits());
            assertEquals(1, store.activeJobs.get());
            assertTrue(environment.injected.isEmpty());

            gate.countDown();
            gated.shutdown();
            assertTrue(gated.awaitTermination(10, TimeUnit.SECONDS));

            assertEquals(1, environment.injected.size());
            assertSame(entry.context(), environment.injected.get(0));
            assertEquals(parked.getMessageID(), environment.injected.get(0).getMessageID());
            assertTrue(runs.isEmpty());
            assertFalse(logLines.containsText("no parked flow"));
            assertTrue(store.entries.isEmpty());
            assertEquals(0, store.reservedEntries.get());
            assertEquals(0, store.activeJobs.get());
            assertEquals(10, store.dispatcher.permits.availablePermits());
        } finally {
            gate.countDown();
            gated.shutdownNow();
        }
    }

    @Test
    public void expiryJobWinsThenSuspendFindsNothing() throws Exception {
        SuspendMessageStore store = localStore(LONG_TIMEOUT, SHORT_GRACE);
        store.resume(callback(KEY));
        awaitExpiry(store.earlyEvents.get(KEY));

        store.sweep();

        assertEquals(Collections.singletonList("ORPHAN(EXPIRED_EVENT, k1)"), runs);
        assertTrue(store.earlyEvents.isEmpty());
        assertEquals(0, store.reservedEarlyEvents.get());

        assertFalse(store.suspend(Contexts.parked(KEY, transport), 1));

        ParkedEntry entry = store.entries.get(KEY);
        assertEquals(State.READY, entry.state());
        assertEquals(1, store.reservedEntries.get());
        assertEquals(0, store.activeJobs.get());
        assertTrue(environment.injected.isEmpty());
        assertEquals(1, runs.size());
    }

    @Test
    public void interruptedSweepLogsNoFailure() throws Exception {
        SuspendMessageStore store = localStore(SHORT_TIMEOUT, LONG_GRACE);
        store.dispatcher = new Dispatcher(TestExecutors.direct(), 0);
        store.suspend(parkedWithOutcomes(KEY), 1);
        awaitExpiry(store.entries.get(KEY));
        store.stepHook = failingRevert("sweep step broke");

        Thread.currentThread().interrupt();
        try {
            store.sweep();
        } finally {
            assertTrue(Thread.interrupted());
        }

        assertFalse(logLines.containsText("sweep failed"));
        store.entries.remove(KEY);
    }

    @Test
    public void sweepFailureLogsOnce() throws Exception {
        SuspendMessageStore store = localStore(SHORT_TIMEOUT, LONG_GRACE);
        store.dispatcher = new Dispatcher(TestExecutors.direct(), 0);
        store.suspend(parkedWithOutcomes(KEY), 1);
        store.suspend(parkedWithOutcomes("k2"), 1);
        awaitExpiry(store.entries.get(KEY));
        awaitExpiry(store.entries.get("k2"));
        store.stepHook = failingRevert("sweep step broke");
        String line = "Suspending store [S] sweep failed, sweep step broke";

        store.sweep();

        assertEquals(1, logLines.count(line));
        assertEquals(1, logLines.countText("sweep failed"));
        assertEquals(Level.WARNING, logLines.record(line).getLevel());

        store.stepHook = step -> { };
        store.sweep();

        assertEquals(1, logLines.countText("sweep failed"));
        store.entries.remove(KEY);
    }

    private MessageContext parkedWithOutcomes(String key) throws Exception {
        MessageContext context = Contexts.parked(key, transport);
        context.getConfiguration().addSequence("PendingTimeoutSeq", recording("TIMEOUT"));
        context.getConfiguration().addSequence("PendingDestroySeq", recording("DESTROY"));
        return context;
    }

    private static StepHook failingRevert(String message) {
        return step -> {
            if (SuspendMessageStore.BEFORE_REVERT.equals(step)) {
                throw new IllegalStateException(message);
            }
        };
    }

    private static void awaitExpiry(ParkedEntry entry) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (!entry.isExpired(System.nanoTime())) {
            if (System.nanoTime() > deadline) {
                fail("the entry did not pass its expiry");
            }
            Thread.sleep(1);
        }
    }

    private static void awaitExpiry(EarlyEvent event) throws InterruptedException {
        assertNotNull(event);
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (event.expiresAtNanos() >= System.nanoTime()) {
            if (System.nanoTime() > deadline) {
                fail("the early event did not pass its grace");
            }
            Thread.sleep(1);
        }
    }

    private static Runnable released(final CyclicBarrier barrier, final Runnable step) {
        return () -> {
            try {
                barrier.await(10, TimeUnit.SECONDS);
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
            step.run();
        };
    }

    private SequenceMediator recording(final String label) {
        SequenceMediator sequence = new SequenceMediator();
        sequence.addChild(new AbstractMediator() {
            @Override
            public boolean mediate(MessageContext context) {
                Object reason = context.getProperty(SuspendConstants.PROP_SUSPEND_REASON);
                runs.add(label + "(" + (reason == null ? "" : reason + ", ")
                        + context.getProperty(Contexts.CORRELATION_PROPERTY) + ")");
                return true;
            }

            @Override
            public boolean isContentAware() {
                return false;
            }
        });
        return sequence;
    }

    private static MessageContext callback(String key) throws Exception {
        MessageContext context = Contexts.json(BODY);
        ((Axis2MessageContext) context).getAxis2MessageContext().setProperty(Constants.Configuration.CONTENT_TYPE,
                "application/json");
        context.setProperty(Contexts.CORRELATION_PROPERTY, key);
        return context;
    }

    private SuspendMessageStore localStore(long timeoutMillis, long graceMillis) {
        return store(STORE, SuspendConstants.REGISTRY_NONE, timeoutMillis, graceMillis, "CallbackOrphanSeq");
    }

    private SuspendMessageStore databaseStore(long timeoutMillis) {
        SuspendServices.publish(new SuspendServices.Services(table, new CallbackWriter(table), GROUP));
        return store(STORE, SuspendConstants.REGISTRY_DATABASE, timeoutMillis, LONG_GRACE, "CallbackOrphanSeq");
    }

    private SuspendMessageStore store(String name, String registryMode, long timeoutMillis, long graceMillis,
                                      String onNotFound) {
        Map<String, Object> parameters = new HashMap<>();
        parameters.put(SuspendConstants.PARAM_CORRELATION_PROPERTY, Contexts.CORRELATION_PROPERTY);
        parameters.put(SuspendConstants.PARAM_TIMEOUT, String.valueOf(timeoutMillis));
        parameters.put(SuspendConstants.PARAM_ON_TIMEOUT, "PendingTimeoutSeq");
        parameters.put(SuspendConstants.PARAM_ON_NOT_FOUND, onNotFound);
        parameters.put(SuspendConstants.PARAM_ON_DESTROY, "PendingDestroySeq");
        parameters.put(SuspendConstants.PARAM_MAX_ENTRIES, "3000");
        parameters.put(SuspendConstants.PARAM_GRACE, String.valueOf(graceMillis));
        parameters.put(SuspendConstants.PARAM_HEADERS, SuspendConstants.HEADERS_KEEP);
        parameters.put(SuspendConstants.PARAM_REGISTRY, registryMode);
        SuspendMessageStore store = new SuspendMessageStore();
        store.setName(name);
        store.setParameters(parameters);
        store.init(environment);
        store.sweep.cancel(false);
        store.dispatcher = new Dispatcher(TestExecutors.direct(), 10);
        stores.add(store);
        return store;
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

        @Override
        public void flush() {
        }

        @Override
        public void close() {
        }

        LogRecord record(String line) {
            return records.get(lines.indexOf(line));
        }

        int count(String line) {
            return Collections.frequency(lines, line);
        }

        int countText(String text) {
            int count = 0;
            for (String line : lines) {
                if (line.contains(text)) {
                    count++;
                }
            }
            return count;
        }

        boolean containsText(String text) {
            return countText(text) > 0;
        }
    }
}
