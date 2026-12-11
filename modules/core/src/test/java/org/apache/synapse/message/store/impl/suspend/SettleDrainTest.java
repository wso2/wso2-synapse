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
import org.apache.synapse.SynapseConstants;
import org.apache.synapse.SynapseException;
import org.apache.synapse.config.SynapseConfiguration;
import org.apache.synapse.core.axis2.Axis2MessageContext;
import org.apache.synapse.mediators.AbstractMediator;
import org.apache.synapse.mediators.base.SequenceMediator;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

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
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import java.util.function.LongSupplier;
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

public class SettleDrainTest {

    private static final String STORE = "S";
    private static final String KEY = "k1";
    private static final String BODY = "{\"result\":\"ok\"}";
    private static final int ROUNDS = 100;
    private static final String DESTROYING_LINE =
            "Suspending store [S] destroying key [k1], running PendingDestroySeq";
    private static final String HANDED_LINE = "Suspending store [S] handed key [k1] to the destroy path";
    private static final String LATE_LINE = "Suspending store [S] handed key [k1] off after the store was "
            + "destroyed, entry cleaned, no outcome sequence runs";
    private static final String TAKEN_LINE =
            "Suspending store [S] found the callback entry of key [k1] already taken, the flow keeps waiting";

    private final RecordingTable table = new RecordingTable();
    private final CallbackWriter writer = new CallbackWriter(table);
    private final RecordingTransport transport = new RecordingTransport();
    private final List<SuspendMessageStore> stores = new ArrayList<>();
    private final List<ExecutorService> executors = new ArrayList<>();
    private final List<String> runs = new CopyOnWriteArrayList<>();
    private final List<MessageContext> runContexts = new CopyOnWriteArrayList<>();
    private final List<Thread> runThreads = new CopyOnWriteArrayList<>();

    private CountingEnvironment environment;
    private LogLines logLines;
    private boolean writerStarted;

    @Before
    public void createEnvironment() throws Exception {
        environment = CountingEnvironment.create(TestExecutors.direct());
        environment.getSynapseConfiguration().addSequence("CallbackOrphanSeq", recording("ORPHAN"));
        logLines = LogLines.attach();
    }

    @After
    public void destroyStores() {
        logLines.detach();
        try {
            countersNeverNegative();
            for (SuspendMessageStore store : stores) {
                if (!store.destroyed) {
                    store.destroy();
                }
            }
            countersNeverNegative();
        } finally {
            SuspendServices.withdraw();
            writer.stop();
            for (ExecutorService executor : executors) {
                executor.shutdownNow();
            }
        }
    }

    @Test
    public void destroyRunsOutcomeOnReady() throws Exception {
        SuspendMessageStore store = databaseStore(STORE);
        AtomicInteger passes = countPasses(store);
        store.suspend(parkedWithOutcomes(KEY), 1);
        ParkedEntry entry = store.entries.get(KEY);
        assertEquals(State.READY, entry.state());

        store.destroy();

        assertEquals(Collections.singletonList("DESTROY(k1)"), runs);
        assertEquals(1, logLines.count(DESTROYING_LINE));
        assertEquals(State.CLAIMED, entry.state());
        assertTrue(store.entries.isEmpty());
        assertEquals(0, store.reservedEntries.get());
        assertEquals(0, store.activeJobs.get());
        assertEquals(0, store.activeCount());
        assertTrue(table.calls().isEmpty());
        assertEquals(1, passes.get());
        assertTrue(store.draining);
        assertTrue(store.destroyed);
        assertTrue(store.earlyClosed);
        assertNull(SuspendServices.store(STORE));
        assertEquals(0, environment.count.get());
        assertTrue(environment.injected.isEmpty());
        assertFalse(logLines.containsText("draining with"));
        assertFalse(logLines.containsText("drain complete"));
    }

    @Test
    public void finishFailureNamesDestroySequence() throws Exception {
        SuspendMessageStore store = localStore();
        store.suspend(parkedWithOutcomes(KEY), 1);
        // A sequence lookup that fails is handled in the run, so the run is made to fail before it.
        store.entries.get(KEY).context().setEnvironment(null);

        store.destroy();

        String line = "Suspending store [S] outcome sequence [PendingDestroySeq] failed for key [k1]";
        assertEquals(1, logLines.count(line));
        assertEquals(1, logLines.countText("] outcome sequence ["));
        assertEquals(Level.SEVERE, logLines.record(line).getLevel());
        assertTrue(logLines.record(line).getThrown() instanceof NullPointerException);
        assertEquals(SuspendMessageStore.class.getName(), logLines.record(line).getLoggerName());
        assertTrue(runs.isEmpty());
        assertTrue(store.entries.isEmpty());
        assertEquals(0, store.reservedEntries.get());
    }

    @Test
    public void finishFailureNamesTimeoutSequenceWithoutDestroySequence() throws Exception {
        SuspendMessageStore store = localStore();
        store.onDestroySequence = null;
        store.suspend(parkedWithOutcomes(KEY), 1);
        // A sequence lookup that fails is handled in the run, so the run is made to fail before it.
        store.entries.get(KEY).context().setEnvironment(null);

        store.destroy();

        String line = "Suspending store [S] outcome sequence [PendingTimeoutSeq] failed for key [k1]";
        assertEquals(1, logLines.count(line));
        assertEquals(1, logLines.countText("] outcome sequence ["));
        assertEquals(Level.SEVERE, logLines.record(line).getLevel());
        assertTrue(runs.isEmpty());
        assertTrue(store.entries.isEmpty());
        assertEquals(0, store.reservedEntries.get());
    }

    @Test
    public void destroyInLocalModeMakesNoRegistryCall() throws Exception {
        SuspendMessageStore store = localStore();
        store.suspend(parkedWithOutcomes(KEY), 1);
        store.suspend(parkedWithOutcomes("k2"), 1);

        store.destroy();

        assertEquals(Arrays.asList("DESTROY(k1)", "DESTROY(k2)"), sorted(runs));
        assertTrue(store.entries.isEmpty());
        assertEquals(0, store.reservedEntries.get());
        assertEquals(0, store.activeCount());
        assertTrue(table.calls().isEmpty());
    }

    @Test
    public void destroyWaitsForRegistering() throws Exception {
        final SuspendMessageStore store = databaseStore(STORE);
        final AtomicInteger passes = new AtomicInteger(0);
        final CountDownLatch blocked = new CountDownLatch(1);
        final CountDownLatch release = new CountDownLatch(1);
        final CountDownLatch thirdPass = new CountDownLatch(1);
        final CountDownLatch suspendEnded = new CountDownLatch(1);
        store.stepHook = step -> {
            if (SuspendMessageStore.SETTLE_PASS.equals(step)) {
                // The destroy waits at its third pass until the suspend has refused, so a slow machine
                // cannot let the destroy reach its bound first.
                if (passes.incrementAndGet() == 3) {
                    thirdPass.countDown();
                    await(suspendEnded);
                }
            } else if (SuspendMessageStore.AFTER_PUT.equals(step)) {
                blocked.countDown();
                await(release);
            }
        };
        MessageContext request = parkedWithOutcomes(KEY);
        Suspender suspender = startSuspend(store, request);
        assertTrue(blocked.await(10, TimeUnit.SECONDS));
        ParkedEntry entry = store.entries.get(KEY);
        assertEquals(State.REGISTERING, entry.state());

        Thread destroyer = start(store::destroy);
        assertTrue("destroy did not start a third pass", thirdPass.await(10, TimeUnit.SECONDS));

        assertTrue(destroyer.isAlive());
        assertEquals(State.REGISTERING, entry.state());
        assertSame(entry, store.entries.get(KEY));
        assertTrue(runs.isEmpty());

        release.countDown();
        join(suspender.thread);
        suspendEnded.countDown();
        join(destroyer);

        assertTrue(suspender.thrown.get() instanceof SynapseException);
        assertEquals("Suspending store [S] is draining and parks no new flow", suspender.thrown.get().getMessage());
        assertEquals(503, ((Axis2MessageContext) request).getAxis2MessageContext()
                .getProperty(SynapseConstants.HTTP_SC));
        assertNull(suspender.returned.get());
        assertTrue(runs.isEmpty());
        assertFalse(logLines.containsText("destroying key"));
        assertEquals(State.CLAIMED, entry.state());
        assertTrue(store.entries.isEmpty());
        assertEquals(0, store.reservedEntries.get());
        assertEquals(0, store.activeJobs.get());
        assertTrue(table.calls().isEmpty());
    }

    @Test
    public void destroyTakesRegisteringAfterBound() throws Exception {
        final SuspendMessageStore store = localStore();
        CountDownLatch blocked = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        store.stepHook = blockingAt(SuspendMessageStore.AFTER_PUT, blocked, release);
        Suspender suspender = startSuspend(store, parkedWithOutcomes(KEY));
        assertTrue(blocked.await(10, TimeUnit.SECONDS));
        ParkedEntry entry = store.entries.get(KEY);
        assertEquals(State.REGISTERING, entry.state());

        long millis = elapsedMillis(store::destroy);

        assertTrue("destroy took " + millis + " ms", millis >= SuspendConstants.SETTLE_MARGIN_MILLIS);
        assertEquals(Collections.singletonList("DESTROY(k1)"), runs);
        assertEquals(1, logLines.count(DESTROYING_LINE));
        assertEquals(State.REGISTERING, entry.state());
        assertTrue(store.entries.isEmpty());
        assertEquals(0, store.reservedEntries.get());

        release.countDown();
        join(suspender.thread);

        assertNull(suspender.thrown.get());
        assertEquals(Boolean.FALSE, suspender.returned.get());
        assertEquals(Collections.singletonList("DESTROY(k1)"), runs);
        assertEquals(State.CLAIMED, entry.state());
        assertTrue(store.entries.isEmpty());
        assertEquals(0, store.reservedEntries.get());
        assertFalse(logLines.containsText("refused key"));
    }

    @Test
    public void handOffEntriesFinished() throws Exception {
        SuspendMessageStore store = store(STORE, SuspendConstants.REGISTRY_DATABASE, 1);
        store.dispatcher = new Dispatcher(TestExecutors.direct(), 0);
        store.suspend(parkedWithOutcomes(KEY), 1);
        store.suspend(parkedWithOutcomes("k2"), 1);
        ParkedEntry first = store.entries.get(KEY);
        ParkedEntry second = store.entries.get("k2");
        awaitExpiry(first);
        awaitExpiry(second);
        store.startDraining();
        store.sweep();
        assertEquals(1, logLines.count(HANDED_LINE));
        assertEquals(1, logLines.count("Suspending store [S] handed key [k2] to the destroy path"));
        assertEquals(2, store.destroyQueue.size());
        assertEquals(2, store.entries.size());
        assertTrue(runs.isEmpty());
        AtomicInteger passes = countPasses(store);

        store.settleAndFinish();

        assertEquals(Arrays.asList("DESTROY(k1)", "DESTROY(k2)"), sorted(runs));
        assertTrue(store.destroyQueue.isEmpty());
        assertTrue(store.entries.isEmpty());
        assertEquals(0, store.reservedEntries.get());
        assertEquals(0, store.activeJobs.get());
        assertEquals(0, store.activeCount());
        assertEquals(State.CLAIMED, first.state());
        assertEquals(State.CLAIMED, second.state());
        assertTrue(table.calls().isEmpty());
        assertEquals(1, passes.get());
        assertFalse(store.destroyed);
        assertTrue(environment.injected.isEmpty());

        store.destroy();

        assertEquals(2, runs.size());
        assertTrue(table.calls().isEmpty());
    }

    @Test
    public void claimedEntryIsFinishedAtTheBound() throws Exception {
        SuspendMessageStore store = databaseStore(STORE);
        store.suspend(parkedWithOutcomes(KEY), 1);
        ParkedEntry entry = store.entries.get(KEY);
        assertTrue(entry.toClaimed());

        long millis = elapsedMillis(store::destroy);

        assertTrue("destroy took " + millis + " ms",
                millis >= SuspendConstants.CLAIM_WAIT_MILLIS + SuspendConstants.SETTLE_MARGIN_MILLIS);
        assertEquals(Collections.singletonList("DESTROY(k1)"), runs);
        assertEquals(1, logLines.count(DESTROYING_LINE));
        assertTrue(store.entries.isEmpty());
        assertEquals(State.CLAIMED, entry.state());
        assertEquals(0, store.reservedEntries.get());
        assertTrue(table.calls().isEmpty());
        assertTrue(store.destroyed);
    }

    @Test
    public void finalizeAllIsIdempotent() throws Exception {
        SuspendMessageStore first = databaseStore(STORE);
        SuspendMessageStore second = databaseStore("T");
        first.suspend(parkedWithOutcomes(KEY), 1);
        second.suspend(parkedWithOutcomes("k2"), 1);
        ParkedEntry firstEntry = first.entries.get(KEY);
        ParkedEntry secondEntry = second.entries.get("k2");

        SuspendServices.startDrain();

        assertTrue(first.draining);
        assertTrue(second.draining);
        assertEquals(State.READY, firstEntry.state());
        assertEquals(State.READY, secondEntry.state());
        assertEquals(2, SuspendServices.activeCount());
        assertTrue(runs.isEmpty());
        assertEquals(1, logLines.count("Suspending store [S] draining with 1 active flows"));
        assertEquals(1, logLines.count("Suspending store [T] draining with 1 active flows"));
        assertEquals(Level.INFO, logLines.record("Suspending store [S] draining with 1 active flows").getLevel());
        assertFalse(logLines.containsText("drain complete"));

        SuspendServices.finalizeAll();

        assertEquals(1, logLines.count("Suspending store [S] drain complete"));
        assertEquals(1, logLines.count("Suspending store [T] drain complete"));
        assertEquals(Level.INFO, logLines.record("Suspending store [S] drain complete").getLevel());
        assertEquals(SuspendServices.class.getName(),
                logLines.record("Suspending store [S] drain complete").getLoggerName());
        assertTrue(logLines.lines.indexOf(DESTROYING_LINE)
                < logLines.lines.indexOf("Suspending store [S] drain complete"));
        assertEquals(Arrays.asList("DESTROY(k1)", "DESTROY(k2)"), sorted(runs));
        assertEquals(0, SuspendServices.activeCount());
        assertTrue(first.entries.isEmpty());
        assertTrue(second.entries.isEmpty());
        assertEquals(0, first.reservedEntries.get());
        assertEquals(0, second.reservedEntries.get());
        assertFalse(first.destroyed);
        assertFalse(second.destroyed);
        assertSame(first, SuspendServices.store(STORE));
        assertSame(second, SuspendServices.store("T"));
        assertTrue(table.calls().isEmpty());

        SuspendServices.finalizeAll();

        assertEquals(2, runs.size());
        assertTrue(table.calls().isEmpty());
        assertEquals(0, SuspendServices.activeCount());

        first.destroy();
        second.destroy();

        assertEquals(2, runs.size());
        assertTrue(table.calls().isEmpty());
        assertEquals(2, logLines.countText("draining with"));
        assertFalse(logLines.containsText("outcome sequence"));
    }

    @Test
    public void finalizeAllContinuesAfterOneStoreFails() throws Exception {
        final SuspendMessageStore first = databaseStore(STORE);
        final SuspendMessageStore second = databaseStore("T");
        first.suspend(parkedWithOutcomes(KEY), 1);
        second.suspend(parkedWithOutcomes("k2"), 1);
        final AtomicReference<SuspendMessageStore> failed = new AtomicReference<>();
        final AtomicInteger finals = new AtomicInteger(0);
        first.stepHook = failingFirst(first, failed, finals);
        second.stepHook = failingFirst(second, failed, finals);

        SuspendServices.startDrain();
        SuspendServices.finalizeAll();
        first.stepHook = step -> { };
        second.stepHook = step -> { };

        assertNotNull(failed.get());
        assertEquals(2, finals.get());
        assertEquals(Arrays.asList("DESTROY(k1)", "DESTROY(k2)"), sorted(runs));
        assertTrue(first.entries.isEmpty());
        assertTrue(second.entries.isEmpty());
        String line = "Suspending store [" + failed.get().getName()
                + "] outcome sequence [PendingDestroySeq] failed for key [none]";
        assertEquals(1, logLines.count(line));
        assertEquals(1, logLines.countText("] outcome sequence ["));
        LogRecord record = logLines.record(line);
        assertEquals(Level.SEVERE, record.getLevel());
        assertTrue(record.getThrown() instanceof IllegalStateException);
        assertEquals(SuspendServices.class.getName(), record.getLoggerName());
        SuspendMessageStore passed = failed.get() == first ? second : first;
        assertEquals(0, logLines.count("Suspending store [" + failed.get().getName() + "] drain complete"));
        assertEquals(1, logLines.count("Suspending store [" + passed.getName() + "] drain complete"));
    }

    @Test
    public void revertPausedAcrossDestroy() throws Exception {
        final SuspendMessageStore store = store(STORE, SuspendConstants.REGISTRY_NONE, 1);
        store.dispatcher = new Dispatcher(TestExecutors.direct(), 0);
        store.suspend(parkedWithOutcomes(KEY), 1);
        ParkedEntry entry = store.entries.get(KEY);
        awaitExpiry(entry);
        CountDownLatch blocked = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        store.stepHook = blockingAt(SuspendMessageStore.BEFORE_REVERT, blocked, release);
        Thread holder = start(store::sweep);
        assertTrue(blocked.await(10, TimeUnit.SECONDS));
        assertEquals(State.CLAIMED, entry.state());

        store.destroy();

        assertTrue(store.destroyed);
        assertEquals(Collections.singletonList("DESTROY(k1)"), runs);
        assertTrue(store.entries.isEmpty());
        assertEquals(0, store.reservedEntries.get());
        assertTrue(holder.isAlive());

        release.countDown();
        join(holder);

        assertEquals(1, logLines.count(LATE_LINE));
        assertEquals(Level.SEVERE, logLines.record(LATE_LINE).getLevel());
        assertEquals(State.CLAIMED, entry.state());
        assertTrue(store.entries.isEmpty());
        assertEquals(0, store.reservedEntries.get());
        assertEquals(0, store.activeJobs.get());
        assertTrue(store.destroyQueue.isEmpty());
        assertEquals(Collections.singletonList("DESTROY(k1)"), runs);
        assertEquals(1, logLines.count(DESTROYING_LINE));
        assertTrue(environment.injected.isEmpty());
        assertFalse(logLines.contains(HANDED_LINE));
        assertFalse(logLines.containsText("claim put back"));
    }

    @Test
    public void revertPausedAcrossFinaliser() throws Exception {
        final SuspendMessageStore store = store(STORE, SuspendConstants.REGISTRY_NONE, 1);
        store.dispatcher = new Dispatcher(TestExecutors.direct(), 0);
        store.suspend(parkedWithOutcomes(KEY), 1);
        ParkedEntry entry = store.entries.get(KEY);
        awaitExpiry(entry);
        CountDownLatch blocked = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        store.stepHook = blockingAt(SuspendMessageStore.BEFORE_REVERT, blocked, release);
        Thread holder = start(store::sweep);
        assertTrue(blocked.await(10, TimeUnit.SECONDS));
        assertEquals(State.CLAIMED, entry.state());

        store.settleAndFinish();

        assertFalse(store.destroyed);
        assertEquals(Collections.singletonList("DESTROY(k1)"), runs);
        assertTrue(store.entries.isEmpty());
        assertEquals(0, store.reservedEntries.get());
        assertTrue(holder.isAlive());

        release.countDown();
        join(holder);

        assertEquals(1, logLines.count(HANDED_LINE));
        assertSame(entry, store.destroyQueue.peek());
        assertEquals(1, store.destroyQueue.size());
        assertTrue(store.entries.isEmpty());
        assertEquals(State.CLAIMED, entry.state());
        assertEquals(0, store.reservedEntries.get());
        assertEquals(0, store.activeJobs.get());
        assertEquals(Collections.singletonList("DESTROY(k1)"), runs);

        store.destroy();

        assertEquals(Collections.singletonList("DESTROY(k1)"), runs);
        assertEquals(1, logLines.count(DESTROYING_LINE));
        assertTrue(store.destroyQueue.isEmpty());
        assertTrue(store.entries.isEmpty());
        assertEquals(0, store.reservedEntries.get());
        assertEquals(0, store.activeJobs.get());
        assertFalse(logLines.contains(LATE_LINE));
        assertTrue(environment.injected.isEmpty());
    }

    @Test
    public void destroyRunsEarlyEventsWithStoreGone() throws Exception {
        SuspendMessageStore store = localStore();
        store.resume(callback(KEY));
        store.resume(callback("k2"));
        assertEquals(2, store.earlyEvents.size());
        assertEquals(2, store.reservedEarlyEvents.get());
        assertTrue(runs.isEmpty());

        store.destroy();

        assertEquals(Arrays.asList("ORPHAN(STORE_GONE, k1)", "ORPHAN(STORE_GONE, k2)"), sorted(runs));
        assertEquals(1, logLines.count(
                "Suspending store [S] no parked flow for key [k1], reason STORE_GONE, running CallbackOrphanSeq"));
        assertEquals(1, logLines.count(
                "Suspending store [S] no parked flow for key [k2], reason STORE_GONE, running CallbackOrphanSeq"));
        assertTrue(store.earlyEvents.isEmpty());
        assertEquals(0, store.reservedEarlyEvents.get());
        assertTrue(store.earlyClosed);
        assertTrue(environment.injected.isEmpty());
    }

    @Test
    public void callbackPausedBeforeEarlyPutAcrossDestroy() throws Exception {
        final SuspendMessageStore store = localStore();
        CountDownLatch blocked = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        store.stepHook = blockingAt(SuspendMessageStore.BEFORE_EARLY_PUT, blocked, release);
        final MessageContext callback = callback(KEY);
        final AtomicReference<Throwable> thrown = new AtomicReference<>();
        Thread caller = start(() -> {
            try {
                store.resume(callback);
            } catch (Throwable t) {
                thrown.set(t);
            }
        });
        assertTrue(blocked.await(10, TimeUnit.SECONDS));
        assertTrue(store.stripe(KEY).isLocked());
        assertFalse(store.earlyClosed);
        assertEquals(1, store.reservedEarlyEvents.get());

        final Thread destroyer = start(store::destroy);
        awaitTrue("destroy did not wait on the stripe of the key",
                () -> store.stripe(KEY).hasQueuedThread(destroyer));

        assertTrue(store.earlyClosed);
        assertTrue(store.earlyEvents.isEmpty());
        assertEquals(1, store.reservedEarlyEvents.get());
        assertTrue(runs.isEmpty());

        release.countDown();
        join(caller);
        join(destroyer);

        assertNull(thrown.get());
        assertEquals(Collections.singletonList("ORPHAN(STORE_GONE, k1)"), runs);
        assertSame("the run was on " + runThreads.get(0).getName() + ", destroy is " + destroyer.getName()
                + ", the callback is " + caller.getName(), destroyer, runThreads.get(0));
        assertTrue(store.earlyEvents.isEmpty());
        assertEquals(0, store.reservedEarlyEvents.get());
        assertTrue(store.destroyed);
        assertTrue(environment.injected.isEmpty());
    }

    @Test
    public void callbackAfterEarlyClose() throws Exception {
        SuspendMessageStore store = localStore();
        store.destroy();
        assertTrue(store.earlyClosed);
        assertTrue(runs.isEmpty());

        store.resume(callback(KEY));

        assertEquals(Collections.singletonList("ORPHAN(STORE_GONE, k1)"), runs);
        assertSame(Thread.currentThread(), runThreads.get(0));
        assertTrue(store.earlyEvents.isEmpty());
        assertEquals(0, store.reservedEarlyEvents.get());
        assertTrue(environment.injected.isEmpty());
    }

    @Test
    public void startDrainingRefusesSuspendAndKeepsResume() throws Exception {
        SuspendMessageStore store = localStore();
        store.suspend(parkedWithOutcomes(KEY), 1);
        ParkedEntry entry = store.entries.get(KEY);

        store.startDraining();

        assertTrue(store.draining);
        assertFalse(store.destroyed);
        assertEquals(1, logLines.count("Suspending store [S] draining with 1 active flows"));
        assertEquals(State.READY, entry.state());
        MessageContext second = parkedWithOutcomes("k2");
        try {
            store.suspend(second, 1);
            fail("a draining store must refuse the suspend");
        } catch (SynapseException e) {
            assertEquals("Suspending store [S] is draining and parks no new flow", e.getMessage());
        }
        assertEquals(503, ((Axis2MessageContext) second).getAxis2MessageContext()
                .getProperty(SynapseConstants.HTTP_SC));
        assertEquals(1, store.activeCount());

        store.resume(callback(KEY));

        assertEquals(Collections.singletonList(entry.context()), environment.injected);
        assertTrue(runs.isEmpty());
        assertTrue(store.entries.isEmpty());
        assertEquals(0, store.activeCount());
    }

    @Test
    public void activeCountIncludesInFlight() throws Exception {
        SuspendMessageStore store = localStore();
        CountDownLatch latch = new CountDownLatch(1);
        ExecutorService gated = gated(latch);
        store.dispatcher = new Dispatcher(gated, 10);
        store.suspend(parkedWithOutcomes(KEY), 1);
        ParkedEntry entry = store.entries.get(KEY);
        assertEquals(1, store.activeCount());
        assertEquals(1, SuspendServices.activeCount());

        store.resume(callback(KEY));

        // The entry stays in the map until its job starts. So a waiting job counts the flow twice.
        assertSame(entry, store.entries.get(KEY));
        assertEquals(State.CLAIMED, entry.state());
        assertEquals(1, store.reservedEntries.get());
        assertEquals(1, store.activeJobs.get());
        assertEquals(2, store.activeCount());
        assertEquals(2, SuspendServices.activeCount());
        assertTrue(environment.injected.isEmpty());

        latch.countDown();
        gated.shutdown();
        assertTrue(gated.awaitTermination(10, TimeUnit.SECONDS));

        assertEquals(1, environment.injected.size());
        assertTrue(store.entries.isEmpty());
        assertEquals(0, store.activeJobs.get());
        assertEquals(0, store.activeCount());
        assertEquals(0, SuspendServices.activeCount());
    }

    @Test
    public void activeCountIgnoresOrphanJobs() throws Exception {
        SuspendMessageStore store = databaseStore(STORE);
        CountDownLatch latch = new CountDownLatch(1);
        ExecutorService gated = gated(latch);
        store.dispatcher = new Dispatcher(gated, 10);
        TriggerRecord record = new TriggerRecord(1, RecordingTable.GROUP, STORE, KEY, "application/json",
                new HashMap<String, String>(), BODY, 1);
        assertTrue(store.dispatcher.tryReserve());

        store.expire(record);

        assertEquals(0, store.activeJobs.get());
        assertEquals(0, store.activeCount());
        assertEquals(0, SuspendServices.activeCount());
        assertTrue(runs.isEmpty());
        assertTrue(table.calls().isEmpty());

        latch.countDown();
        gated.shutdown();
        assertTrue(gated.awaitTermination(10, TimeUnit.SECONDS));

        assertEquals(Collections.singletonList("ORPHAN(EXPIRED_EVENT, k1)"), runs);
        assertEquals(0, store.activeJobs.get());
        assertEquals(0, store.activeCount());
        assertEquals(10, store.dispatcher.permits.availablePermits());
    }

    @Test
    public void resumeJobWaitingAtDestroyRunsNothingInLocalMode() throws Exception {
        SuspendMessageStore store = localStore();
        CountDownLatch latch = new CountDownLatch(1);
        ExecutorService gated = gated(latch);
        store.dispatcher = new Dispatcher(gated, 10);
        continueInjectedFlows();
        MessageContext request = parkedWithOutcomes(KEY);
        answerInParkedSequence(request, "OLD");
        store.suspend(request, 1);
        ParkedEntry entry = store.entries.get(KEY);

        store.resume(callback(KEY));

        assertSame(entry, store.entries.get(KEY));
        assertEquals(State.CLAIMED, entry.state());
        assertEquals(1, store.activeJobs.get());
        assertEquals(9, store.dispatcher.permits.availablePermits());

        assertDestroyAtTheBoundThenRedeployAndRelease(store, entry, request, latch, gated,
                SuspendConstants.SETTLE_MARGIN_MILLIS);
    }

    @Test
    public void resumeJobWaitingAtDestroyRunsNothingInDatabaseMode() throws Exception {
        SuspendMessageStore store = databaseStore(STORE);
        CountDownLatch latch = new CountDownLatch(1);
        ExecutorService gated = gated(latch);
        store.dispatcher = new Dispatcher(gated, 10);
        continueInjectedFlows();
        MessageContext request = parkedWithOutcomes(KEY);
        answerInParkedSequence(request, "OLD");
        store.suspend(request, 1);
        ParkedEntry entry = store.entries.get(KEY);
        long id = table.seed(STORE, KEY, "application/json", BODY);

        new CallbackPoll(table, writer).tick();

        assertFalse(table.holds(id));
        assertSame(entry, store.entries.get(KEY));
        assertEquals(State.CLAIMED, entry.state());
        assertEquals(1, store.activeJobs.get());
        assertEquals(9, store.dispatcher.permits.availablePermits());

        assertDestroyAtTheBoundThenRedeployAndRelease(store, entry, request, latch, gated,
                SuspendConstants.CLAIM_WAIT_MILLIS + SuspendConstants.SETTLE_MARGIN_MILLIS);
        assertFalse(logLines.containsText("the callback is lost"));
    }

    @Test
    public void destroyAfterTheResumeStartedRunsNoOutcomeInLocalMode() throws Exception {
        SuspendMessageStore store = localStore();
        store.dispatcher = new Dispatcher(running(), 10);
        MessageContext request = parkedWithOutcomes(KEY);
        answerInParkedSequence(request, "OLD");
        CountDownLatch started = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        holdInjectedFlows(started, release);
        store.suspend(request, 1);
        ParkedEntry entry = store.entries.get(KEY);

        store.resume(callback(KEY));

        assertDestroyRunsNothingOnTheStartedJob(store, entry, request, started, release);
    }

    @Test
    public void destroyAfterTheResumeStartedRunsNoOutcomeInDatabaseMode() throws Exception {
        SuspendMessageStore store = databaseStore(STORE);
        store.dispatcher = new Dispatcher(running(), 10);
        MessageContext request = parkedWithOutcomes(KEY);
        answerInParkedSequence(request, "OLD");
        CountDownLatch started = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        holdInjectedFlows(started, release);
        store.suspend(request, 1);
        ParkedEntry entry = store.entries.get(KEY);
        long id = table.seed(STORE, KEY, "application/json", BODY);

        new CallbackPoll(table, writer).tick();

        assertFalse(table.holds(id));
        assertDestroyRunsNothingOnTheStartedJob(store, entry, request, started, release);
    }

    @Test
    public void timeoutJobWaitingAtDestroyRunsOnlyTheDestroySequence() throws Exception {
        SuspendMessageStore store = store(STORE, SuspendConstants.REGISTRY_NONE, 1);
        CountDownLatch latch = new CountDownLatch(1);
        ExecutorService gated = gated(latch);
        store.dispatcher = new Dispatcher(gated, 10);
        store.suspend(parkedWithOutcomes(KEY), 1);
        ParkedEntry entry = store.entries.get(KEY);
        awaitExpiry(entry);

        store.sweep();

        assertSame(entry, store.entries.get(KEY));
        assertEquals(State.CLAIMED, entry.state());
        assertEquals(1, store.activeJobs.get());
        assertEquals(9, store.dispatcher.permits.availablePermits());

        long millis = elapsedMillis(store::destroy);

        assertTrue("destroy took " + millis + " ms", millis >= SuspendConstants.SETTLE_MARGIN_MILLIS);
        assertEquals(Collections.singletonList("DESTROY(k1)"), runs);
        assertTrue(store.entries.isEmpty());

        latch.countDown();
        gated.shutdown();
        assertTrue(gated.awaitTermination(10, TimeUnit.SECONDS));

        assertEquals(Collections.singletonList("DESTROY(k1)"), runs);
        assertFalse(logLines.containsText("running PendingTimeoutSeq"));
        assertEquals(0, store.activeJobs.get());
        assertEquals(10, store.dispatcher.permits.availablePermits());
        assertTrue(store.entries.isEmpty());
        assertEquals(0, store.reservedEntries.get());
        assertTrue(environment.injected.isEmpty());
    }

    @Test
    public void pollClaimNotBackAtTheBoundGetsNoResumeAfterTheDestroy() throws Exception {
        SuspendMessageStore store = databaseStore(STORE);
        store.suspend(parkedWithOutcomes(KEY), 1);
        ParkedEntry entry = store.entries.get(KEY);
        long id = table.seed(STORE, KEY, "application/json", BODY);
        RecordingTable.Gate gate = table.blockAt("begin");
        // The clock of the poll goes back at each read, so its wait for the delete outlasts the bound of the destroy.
        Thread poller = start(new CallbackPoll(table, writer, backwards())::tick);
        assertTrue(gate.awaitArrival());
        assertEquals(State.CLAIMED, entry.state());
        assertEquals(9, store.dispatcher.permits.availablePermits());

        long millis = elapsedMillis(store::destroy);

        assertTrue("destroy took " + millis + " ms",
                millis >= SuspendConstants.CLAIM_WAIT_MILLIS + SuspendConstants.SETTLE_MARGIN_MILLIS);
        assertEquals(Collections.singletonList("DESTROY(k1)"), runs);
        assertTrue(store.entries.isEmpty());
        assertTrue(poller.isAlive());

        gate.release();
        join(poller);

        assertFalse(table.holds(id));
        assertEquals(Collections.singletonList("DESTROY(k1)"), runs);
        assertTrue(environment.injected.isEmpty());
        assertEquals(10, store.dispatcher.permits.availablePermits());
        assertEquals(0, store.activeJobs.get());
        assertEquals(0, store.reservedEntries.get());
        assertEquals(1, logLines.count(LATE_LINE));
        assertFalse(logLines.containsText("does not know the outcome"));
    }

    @Test
    public void twoThreadsFinishTheSameEntryOnce() throws Exception {
        final SuspendMessageStore store = localStore();
        List<String> expected = new ArrayList<>();
        for (int i = 0; i < ROUNDS; i++) {
            store.suspend(parkedWithOutcomes("k" + i), 1);
            expected.add("DESTROY(k" + i + ")");
        }
        store.startDraining();
        List<ParkedEntry> handed = new ArrayList<>();
        for (int i = 0; i < ROUNDS; i++) {
            ParkedEntry entry = store.entries.get("k" + i);
            assertTrue(entry.toClaimed());
            assertEquals(Dispatcher.Result.HANDED_OFF, store.revertOrHandOff(entry, false));
            handed.add(entry);
        }
        assertEquals(ROUNDS, store.destroyQueue.size());

        for (ParkedEntry entry : handed) {
            final CyclicBarrier barrier = new CyclicBarrier(2);
            // One thread finishes the entry as the settle loop does, from the map. The other finishes it as the
            // destroy does, from the destroy queue.
            final ParkedEntry fromMap = store.entries.get(entry.key());
            final ParkedEntry fromQueue = store.destroyQueue.poll();
            assertSame(entry, fromQueue);
            final AtomicReference<Throwable> settleError = new AtomicReference<>();
            final AtomicReference<Throwable> queueError = new AtomicReference<>();
            Thread settle = start(() -> {
                try {
                    await(barrier);
                    store.finish(fromMap);
                } catch (Throwable t) {
                    settleError.set(t);
                }
            });
            Thread queue = start(() -> {
                try {
                    await(barrier);
                    store.finish(fromQueue);
                } catch (Throwable t) {
                    queueError.set(t);
                }
            });
            join(settle);
            join(queue);
            assertNull(settleError.get());
            assertNull(queueError.get());
            assertEquals(entry.key(), 1, Collections.frequency(runs, "DESTROY(" + entry.key() + ")"));
        }

        assertEquals(sorted(expected), sorted(runs));
        assertTrue(store.entries.isEmpty());
        assertTrue(store.destroyQueue.isEmpty());
        assertEquals(0, store.reservedEntries.get());
    }

    @Test
    public void pollClaimWithCountZeroWhileDrainingIsHandedToTheDestroy() throws Exception {
        SuspendMessageStore store = databaseStore(STORE);
        store.suspend(parkedWithOutcomes(KEY), 1);
        ParkedEntry entry = store.entries.get(KEY);
        long id = table.seed(STORE, KEY, "application/json", BODY);
        RecordingTable.Gate gate = table.blockAt("begin");
        Thread poller = start(new CallbackPoll(table, writer)::tick);
        assertTrue(gate.awaitArrival());
        assertEquals(State.CLAIMED, entry.state());
        assertEquals(9, store.dispatcher.permits.availablePermits());

        // Another node took the entry, and this store drains before the poll puts its claim back.
        table.remove(id);
        store.startDraining();
        gate.release();
        join(poller);

        assertEquals(1, logLines.count(TAKEN_LINE));
        assertEquals(1, logLines.count(HANDED_LINE));
        assertSame(entry, store.destroyQueue.peek());
        assertEquals(1, store.destroyQueue.size());
        assertSame(entry, store.entries.get(KEY));
        assertEquals(State.CLAIMED, entry.state());
        assertEquals(10, store.dispatcher.permits.availablePermits());
        assertTrue(runs.isEmpty());

        store.destroy();

        assertEquals(Collections.singletonList("DESTROY(k1)"), runs);
        assertEquals(1, logLines.count(DESTROYING_LINE));
        assertTrue(store.destroyQueue.isEmpty());
        assertTrue(store.entries.isEmpty());
        assertEquals(0, store.reservedEntries.get());
        assertEquals(0, store.activeJobs.get());
        assertEquals(10, store.dispatcher.permits.availablePermits());
        assertTrue(environment.injected.isEmpty());
        assertFalse(logLines.contains(LATE_LINE));
    }

    private void assertDestroyAtTheBoundThenRedeployAndRelease(SuspendMessageStore store, ParkedEntry entry,
                                                              MessageContext request, CountDownLatch latch,
                                                              ExecutorService gated, long boundMillis)
            throws Exception {
        long millis = elapsedMillis(store::destroy);

        assertTrue("destroy took " + millis + " ms", millis >= boundMillis);
        assertEquals(Collections.singletonList("DESTROY(k1)"), runs);
        assertSame(entry.context(), runContexts.get(0));
        assertNotSame(request, runContexts.get(0));
        assertEquals(request.getMessageID(), runContexts.get(0).getMessageID());
        assertTrue(store.entries.isEmpty());

        SuspendMessageStore redeployed = store(STORE, store.registryMode, 60000);
        answerInParkedSequence(request, "NEW");

        latch.countDown();
        gated.shutdown();
        assertTrue(gated.awaitTermination(10, TimeUnit.SECONDS));

        assertEquals(Collections.singletonList("DESTROY(k1)"), runs);
        assertTrue(environment.injected.isEmpty());
        assertEquals(0, store.activeJobs.get());
        assertEquals(10, store.dispatcher.permits.availablePermits());
        assertTrue(store.entries.isEmpty());
        assertEquals(0, store.reservedEntries.get());
        assertTrue(redeployed.entries.isEmpty());
        assertSame(redeployed, SuspendServices.store(STORE));
    }

    private void assertDestroyRunsNothingOnTheStartedJob(SuspendMessageStore store, ParkedEntry entry,
                                                        MessageContext request, CountDownLatch started,
                                                        CountDownLatch release) throws Exception {
        assertTrue(started.await(10, TimeUnit.SECONDS));
        assertTrue(store.entries.isEmpty());
        assertEquals(1, store.activeJobs.get());

        store.destroy();

        assertTrue(store.destroyed);
        assertTrue(runs.isEmpty());

        release.countDown();
        awaitTrue("the resumed flow did not end", () -> store.activeJobs.get() == 0);
        awaitTrue("the permit did not come back", () -> store.dispatcher.permits.availablePermits() == 10);

        assertEquals(Collections.singletonList("OLD(k1)"), runs);
        assertEquals(1, environment.injected.size());
        assertSame(entry.context(), environment.injected.get(0));
        assertEquals(request.getMessageID(), environment.injected.get(0).getMessageID());
        assertFalse(logLines.containsText("destroying key"));
        assertEquals(0, store.reservedEntries.get());
    }

    private void countersNeverNegative() {
        for (SuspendMessageStore store : stores) {
            assertTrue("reserved " + store.reservedEntries.get(), store.reservedEntries.get() >= 0);
            assertTrue("earlyReserved " + store.reservedEarlyEvents.get(), store.reservedEarlyEvents.get() >= 0);
            assertTrue("inFlight " + store.activeJobs.get(), store.activeJobs.get() >= 0);
            assertTrue("activeCount " + store.activeCount(), store.activeCount() >= 0);
        }
    }

    private static AtomicInteger countPasses(SuspendMessageStore store) {
        final AtomicInteger passes = new AtomicInteger(0);
        store.stepHook = step -> {
            if (SuspendMessageStore.SETTLE_PASS.equals(step)) {
                passes.incrementAndGet();
            }
        };
        return passes;
    }

    private static StepHook blockingAt(final String blockedStep, final CountDownLatch blocked,
                                       final CountDownLatch release) {
        return step -> {
            if (blockedStep.equals(step)) {
                blocked.countDown();
                await(release);
            }
        };
    }

    private static StepHook failingFirst(final SuspendMessageStore store,
                                         final AtomicReference<SuspendMessageStore> failed,
                                         final AtomicInteger finals) {
        return step -> {
            if (SuspendMessageStore.SETTLE_FINAL.equals(step)) {
                finals.incrementAndGet();
                if (failed.compareAndSet(null, store)) {
                    throw new IllegalStateException("the settle pass failed");
                }
            }
        };
    }

    private static LongSupplier backwards() {
        final AtomicLong now = new AtomicLong(0);
        return () -> now.addAndGet(-TimeUnit.SECONDS.toNanos(20));
    }

    private static final class Suspender {

        final AtomicReference<Throwable> thrown = new AtomicReference<>();
        final AtomicReference<Boolean> returned = new AtomicReference<>();
        Thread thread;
    }

    private static Suspender startSuspend(final SuspendMessageStore store, final MessageContext context) {
        final Suspender suspender = new Suspender();
        suspender.thread = start(() -> {
            try {
                suspender.returned.set(store.suspend(context, 1));
            } catch (Throwable t) {
                suspender.thrown.set(t);
            }
        });
        return suspender;
    }

    private static Thread start(Runnable step) {
        Thread thread = new Thread(step);
        thread.setDaemon(true);
        thread.start();
        return thread;
    }

    private static void join(Thread thread) throws InterruptedException {
        thread.join(10000);
        assertFalse("the thread did not end", thread.isAlive());
    }

    private static long elapsedMillis(Runnable step) {
        long start = System.nanoTime();
        step.run();
        return TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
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

    private static void await(CyclicBarrier barrier) {
        try {
            barrier.await(10, TimeUnit.SECONDS);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private static void awaitTrue(String message, BooleanSupplier condition) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (!condition.getAsBoolean()) {
            if (System.nanoTime() > deadline) {
                fail(message);
            }
            Thread.sleep(1);
        }
    }

    private static void awaitExpiry(ParkedEntry entry) throws InterruptedException {
        awaitTrue("the entry did not pass its expiry", () -> entry.isExpired(System.nanoTime()));
    }

    private ExecutorService gated(CountDownLatch latch) {
        ExecutorService executor = TestExecutors.gated(latch);
        executors.add(executor);
        return executor;
    }

    private ExecutorService running() {
        ExecutorService executor = Executors.newSingleThreadExecutor();
        executors.add(executor);
        return executor;
    }

    private static List<String> sorted(List<String> values) {
        List<String> sorted = new ArrayList<>(values);
        Collections.sort(sorted);
        return sorted;
    }

    private MessageContext parkedWithOutcomes(String key) throws Exception {
        MessageContext context = Contexts.parked(key, transport);
        context.getConfiguration().addSequence("PendingTimeoutSeq", recording("TIMEOUT"));
        context.getConfiguration().addSequence("PendingDestroySeq", recording("DESTROY"));
        return context;
    }

    // The flow continues in the sequence it parked in. A redeploy can change that sequence.
    private void answerInParkedSequence(MessageContext request, String label) {
        SynapseConfiguration configuration = request.getConfiguration();
        if (configuration.getLocalRegistry().containsKey("parked")) {
            configuration.removeSequence("parked");
        }
        configuration.addSequence("parked", recording(label));
    }

    // An injected flow goes on in the sequence it parked in, as the engine does after the store.
    private void continueInjectedFlows() {
        environment.onInject = context -> context.getSequence("parked").mediate(context);
    }

    private void holdInjectedFlows(final CountDownLatch started, final CountDownLatch release) {
        environment.onInject = context -> {
            started.countDown();
            await(release);
            context.getSequence("parked").mediate(context);
        };
    }

    private SequenceMediator recording(final String label) {
        SequenceMediator sequence = new SequenceMediator();
        sequence.addChild(new AbstractMediator() {
            @Override
            public boolean mediate(MessageContext context) {
                Object reason = context.getProperty(SuspendConstants.PROP_SUSPEND_REASON);
                runThreads.add(Thread.currentThread());
                runContexts.add(context);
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

    private SuspendMessageStore localStore() {
        return store(STORE, SuspendConstants.REGISTRY_NONE, 60000);
    }

    private SuspendMessageStore databaseStore(String name) {
        return store(name, SuspendConstants.REGISTRY_DATABASE, 60000);
    }

    private SuspendMessageStore store(String name, String registryMode, long timeoutMillis) {
        if (SuspendConstants.REGISTRY_DATABASE.equals(registryMode)) {
            if (!writerStarted) {
                writer.start();
                writerStarted = true;
            }
            SuspendServices.publish(new SuspendServices.Services(table, writer, RecordingTable.GROUP));
        }
        Map<String, Object> parameters = new HashMap<>();
        parameters.put(SuspendConstants.PARAM_CORRELATION_PROPERTY, Contexts.CORRELATION_PROPERTY);
        parameters.put(SuspendConstants.PARAM_TIMEOUT, String.valueOf(timeoutMillis));
        parameters.put(SuspendConstants.PARAM_ON_TIMEOUT, "PendingTimeoutSeq");
        parameters.put(SuspendConstants.PARAM_ON_NOT_FOUND, "CallbackOrphanSeq");
        parameters.put(SuspendConstants.PARAM_ON_DESTROY, "PendingDestroySeq");
        parameters.put(SuspendConstants.PARAM_MAX_ENTRIES, "3000");
        parameters.put(SuspendConstants.PARAM_GRACE, "60000");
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
                EntryJob.class, ResumeJob.class, OrphanJob.class, OutcomeRunner.class, CallbackPoll.class};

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

        boolean contains(String line) {
            return lines.contains(line);
        }

        boolean containsText(String text) {
            return countText(text) > 0;
        }
    }
}
