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
import org.apache.synapse.commons.json.JsonUtil;
import org.apache.synapse.core.axis2.Axis2MessageContext;
import org.apache.synapse.mediators.AbstractMediator;
import org.apache.synapse.mediators.base.SequenceMediator;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TestName;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotSame;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

public class ParkedEntryInterleavingTest {

    private static final int LOOPS = 20;
    private static final String STORE = "S";
    private static final String KEY = "k1";
    private static final String BODY = "{\"result\":\"ok\"}";
    private static final String DESTROY_RUN = "DESTROY(k1)";
    private static final String TIMEOUT_RUN = "TIMEOUT(k1)";
    private static final String EXPIRED_RUN = "ORPHAN(EXPIRED_EVENT, k1)";
    private static final long LONG_TIMEOUT = 60000;
    private static final long SHORT_TIMEOUT = 1;
    private static final long LONG_GRACE = 60000;
    private static final long NO_GRACE = 0;

    @Rule
    public TestName testName = new TestName();

    private RecordingTable table;
    private List<CallbackWriter> writers;
    private RecordingTransport transport;
    private List<String> runs;
    private List<ParkedEntry> parkedEntries;
    private Map<String, Pause> pauses;
    private List<CountDownLatch> latches;
    private List<ExecutorService> executors;
    private CountingEnvironment environment;
    private SuspendMessageStore store;

    @Test
    public void c1aCallbackBeforeSuspend() throws Exception {
        loop(() -> {
            store = localStore();
            MessageContext parked = parked(KEY);

            store.resume(callback(KEY));

            assertTrue(store.entries.isEmpty());
            assertEquals(1, store.earlyEvents.size());
            assertEquals(1, store.reservedEarlyEvents.get());
            assertActions(0);

            assertFalse(store.suspend(parked, 1));

            assertTrue(table.calls().isEmpty());
            assertActions(1);
            assertInjectedIsTheEntryOf(parked);
            assertAllZero();
        });
    }

    @Test
    public void c1bCallbackDuringRegistering() throws Exception {
        loop(() -> {
            store = localStore();
            final MessageContext parked = parked(KEY);
            Pause afterPut = pauseAt(SuspendMessageStore.AFTER_PUT);
            Call suspend = start(() -> store.suspend(parked, 1));
            reached(afterPut);
            ParkedEntry entry = store.entries.get(KEY);
            assertEquals(State.REGISTERING, entry.state());

            store.resume(callback(KEY));

            assertEquals(State.REGISTERING, entry.state());
            assertSame(entry, store.entries.get(KEY));
            assertEquals(1, store.earlyEvents.size());
            assertEquals(1, store.reservedEarlyEvents.get());
            assertActions(0);
            assertTrue(suspend.thread.isAlive());

            afterPut.release.countDown();
            join(suspend);

            assertNull(suspend.thrown.get());
            assertEquals(Boolean.FALSE, suspend.returned.get());
            assertEquals(State.CLAIMED, entry.state());
            assertTrue(table.calls().isEmpty());
            assertActions(1);
            assertInjectedIsTheEntryOf(parked);
            assertAllZero();
        });
    }

    @Test
    public void c1cCallbackAfterReady() throws Exception {
        loop(() -> {
            store = localStore();
            MessageContext parked = parked(KEY);

            assertFalse(store.suspend(parked, 1));

            ParkedEntry entry = store.entries.get(KEY);
            assertEquals(State.READY, entry.state());
            assertTrue(store.earlyEvents.isEmpty());
            assertActions(0);

            store.resume(callback(KEY));

            assertEquals(State.CLAIMED, entry.state());
            assertTrue(table.calls().isEmpty());
            assertActions(1);
            assertInjectedIsTheEntryOf(parked);
            assertAllZero();
        });
    }

    @Test
    public void c1dReleasedTogether() throws Exception {
        loop(() -> {
            store = localStore();
            final MessageContext parked = parked(KEY);
            final MessageContext callback = callback(KEY);
            final CyclicBarrier barrier = new CyclicBarrier(2);
            Call suspend = start(() -> {
                barrier.await(10, TimeUnit.SECONDS);
                return store.suspend(parked, 1);
            });
            Call resume = start(() -> {
                barrier.await(10, TimeUnit.SECONDS);
                store.resume(callback);
                return null;
            });
            join(suspend);
            join(resume);

            assertNull(suspend.thrown.get());
            assertNull(resume.thrown.get());
            assertEquals(Boolean.FALSE, suspend.returned.get());
            assertTrue(table.calls().isEmpty());
            assertActions(1);
            assertInjectedIsTheEntryOf(parked);
            assertAllZero();
        });
    }

    @Test
    public void c3bSuspendAfterDestroy() throws Exception {
        loop(() -> {
            store = databaseStore(LONG_TIMEOUT, LONG_GRACE);
            final MessageContext parked = parked(KEY);
            Pause afterDrainCheck = pauseAt(SuspendMessageStore.AFTER_DRAIN_CHECK);
            Call suspend = start(() -> store.suspend(parked, 1));
            reached(afterDrainCheck);
            assertTrue(store.entries.isEmpty());
            assertEquals(0, store.reservedEntries.get());

            store.destroy();

            assertTrue(store.destroyed);
            assertActions(0);
            assertTrue(suspend.thread.isAlive());

            afterDrainCheck.release.countDown();
            join(suspend);

            assertNull(suspend.returned.get());
            assertTrue(suspend.thrown.get() instanceof SynapseException);
            assertEquals("Suspending store [S] is draining and parks no new flow",
                    suspend.thrown.get().getMessage());
            assertEquals(503, ((Axis2MessageContext) parked).getAxis2MessageContext()
                    .getProperty(SynapseConstants.HTTP_SC));
            assertTrue(table.calls().isEmpty());
            assertActions(0);
            assertAllZero();
        });
    }

    @Test
    public void c6SecondDrainingCheckAfterDestroyTook() throws Exception {
        loop(() -> {
            store = localStore();
            final MessageContext parked = parked(KEY);
            Pause afterPut = pauseAt(SuspendMessageStore.AFTER_PUT);
            Call suspend = start(() -> store.suspend(parked, 1));
            reached(afterPut);
            ParkedEntry entry = store.entries.get(KEY);
            assertEquals(State.REGISTERING, entry.state());
            assertEquals(1, store.reservedEntries.get());

            destroyPassesItsBound();

            assertActions(0, DESTROY_RUN);
            assertEquals(State.REGISTERING, entry.state());
            assertTrue(store.entries.isEmpty());
            assertEquals(0, store.reservedEntries.get());
            assertTrue(suspend.thread.isAlive());

            afterPut.release.countDown();
            join(suspend);

            assertNull(suspend.thrown.get());
            assertEquals(Boolean.FALSE, suspend.returned.get());
            assertActions(0, DESTROY_RUN);
            assertEquals(State.CLAIMED, entry.state());
            assertAllZero();
        });
    }

    @Test
    public void callbackBeforeParkIsWrittenAndThePollResumesTheFlow() throws Exception {
        loop(() -> {
            store = databaseStore(LONG_TIMEOUT, LONG_GRACE);
            MessageContext parked = parked(KEY);

            store.resume(callback(KEY));

            assertTrue(store.entries.isEmpty());
            assertEquals(Collections.singletonList(KEY), table.keys());
            assertActions(0);

            assertFalse(store.suspend(parked, 1));

            ParkedEntry entry = store.entries.get(KEY);
            assertEquals(State.READY, entry.state());
            assertActions(0);

            poll(writers.get(0)).tick();

            assertTrue(table.keys().isEmpty());
            assertEquals(State.CLAIMED, entry.state());
            assertActions(1);
            assertInjectedIsTheEntryOf(parked);
            assertEquals(BODY, payloadOf(environment.injected.get(0)));
            assertAllZero();
        });
    }

    @Test
    public void pollClaimsBeforeTheSweepAndTheSweepRunsNothing() throws Exception {
        loop(() -> {
            store = databaseStore(SHORT_TIMEOUT, LONG_GRACE);
            MessageContext parked = parked(KEY);
            assertFalse(store.suspend(parked, 1));
            ParkedEntry entry = store.entries.get(KEY);
            long id = table.seed(STORE, KEY, "application/json", BODY);
            RecordingTable.Gate delete = table.blockAt("begin");
            final CallbackPoll poll = poll(writers.get(0));
            Call tick = start(() -> {
                poll.tick();
                return null;
            });
            assertTrue(delete.awaitArrival());
            assertEquals(State.CLAIMED, entry.state());
            awaitExpiry(entry);

            store.sweep();

            assertEquals(State.CLAIMED, entry.state());
            assertSame(entry, store.entries.get(KEY));
            assertEquals(0, store.activeJobs.get());
            assertActions(0);

            delete.release();
            join(tick);

            assertFalse(table.holds(id));
            assertActions(1);
            assertInjectedIsTheEntryOf(parked);
            assertAllZero();
        });
    }

    @Test
    public void sweepClaimsBeforeThePollAndTheEntryEndsAsExpired() throws Exception {
        loop(() -> {
            store = databaseStore(SHORT_TIMEOUT, NO_GRACE);
            CountDownLatch latch = new CountDownLatch(1);
            store.dispatcher = new Dispatcher(gated(latch), 10);
            assertFalse(store.suspend(parked(KEY), 1));
            ParkedEntry entry = store.entries.get(KEY);
            long id = table.seed(STORE, KEY, "application/json", BODY);
            awaitExpiry(entry);
            store.sweep();
            assertEquals(State.CLAIMED, entry.state());
            assertEquals(1, store.activeJobs.get());
            CallbackPoll poll = poll(writers.get(0));

            poll.tick();

            assertTrue(table.holds(id));
            assertEquals(State.CLAIMED, entry.state());
            assertSame(entry, store.entries.get(KEY));
            assertEquals(9, store.dispatcher.permits.availablePermits());
            assertActions(0);

            latch.countDown();
            awaitTrue("the timeout job did not end", () -> store.activeJobs.get() == 0
                    && store.dispatcher.permits.availablePermits() == 10);

            assertActions(0, TIMEOUT_RUN);

            poll.tick();
            awaitTrue("the expired entry did not run", () -> runs.size() == 2
                    && store.dispatcher.permits.availablePermits() == 10);

            assertFalse(table.holds(id));
            assertActions(0, TIMEOUT_RUN, EXPIRED_RUN);
            assertAllZero();
        });
    }

    @Test
    public void pollClaimsBeforeTheCallbackAndTheCallbackEndsAsExpired() throws Exception {
        loop(() -> {
            store = databaseStore(LONG_TIMEOUT, NO_GRACE);
            final MessageContext parked = parked(KEY);
            assertFalse(store.suspend(parked, 1));
            ParkedEntry entry = store.entries.get(KEY);
            long first = table.seed(STORE, KEY, "application/json", BODY);
            RecordingTable.Gate delete = table.blockAt("begin");
            final CallbackPoll poll = poll(writers.get(0));
            Call tick = start(() -> {
                poll.tick();
                return null;
            });
            assertTrue(delete.awaitArrival());
            assertEquals(State.CLAIMED, entry.state());
            final MessageContext callback = callback(KEY);
            Call resume = start(() -> {
                store.resume(callback);
                return null;
            });
            awaitTrue("the callback was not handed to the writer", () -> writers.get(0).queue.size() == 1);

            delete.release();
            join(tick);
            join(resume);

            assertNull(resume.thrown.get());
            assertFalse(table.holds(first));
            assertEquals(Collections.singletonList(KEY), table.keys());
            assertActions(1);
            assertInjectedIsTheEntryOf(parked);

            poll.tick();

            assertEquals(Collections.singletonList(KEY), table.keys());
            assertActions(1);

            poll.tick();

            assertTrue(table.keys().isEmpty());
            assertActions(1, EXPIRED_RUN);
            assertAllZero();
        });
    }

    @Test
    public void callbackClaimsBeforeThePollAndThePollFindsNoReadyFlow() throws Exception {
        loop(() -> {
            store = databaseStore(LONG_TIMEOUT, LONG_GRACE);
            MessageContext parked = parked(KEY);
            assertFalse(store.suspend(parked, 1));
            ParkedEntry entry = store.entries.get(KEY);
            long id = table.seed(STORE, KEY, "application/json", BODY);
            RecordingTable.Gate read = table.blockAt("readContent");
            final CallbackPoll poll = poll(writers.get(0));
            Call tick = start(() -> {
                poll.tick();
                return null;
            });
            assertTrue(read.awaitArrival());
            assertEquals(State.READY, entry.state());
            assertEquals(9, store.dispatcher.permits.availablePermits());

            store.resume(callback(KEY));

            assertEquals(State.CLAIMED, entry.state());
            assertActions(1);
            assertInjectedIsTheEntryOf(parked);

            read.release();
            join(tick);

            assertNull(tick.thrown.get());
            assertTrue(table.holds(id));
            assertFalse(table.calls().contains("begin"));
            assertEquals(10, store.dispatcher.permits.availablePermits());
            assertActions(1);
            assertAllZero();
        });
    }

    @Test
    public void callbackClaimsBeforeThePollAndItsJobWaitsSoThePollDoesNotClaimTheFlow() throws Exception {
        loop(() -> {
            store = databaseStore(LONG_TIMEOUT, LONG_GRACE);
            CountDownLatch latch = new CountDownLatch(1);
            store.dispatcher = new Dispatcher(gated(latch), 10);
            MessageContext parked = parked(KEY);
            assertFalse(store.suspend(parked, 1));
            ParkedEntry entry = store.entries.get(KEY);
            long id = table.seed(STORE, KEY, "application/json", BODY);
            RecordingTable.Gate read = table.blockAt("readContent");
            final CallbackPoll poll = poll(writers.get(0));
            Call tick = start(() -> {
                poll.tick();
                return null;
            });
            assertTrue(read.awaitArrival());
            assertEquals(State.READY, entry.state());
            assertEquals(9, store.dispatcher.permits.availablePermits());

            store.resume(callback(KEY));

            assertSame(entry, store.entries.get(KEY));
            assertEquals(State.CLAIMED, entry.state());
            assertEquals(8, store.dispatcher.permits.availablePermits());
            assertActions(0);

            read.release();
            join(tick);

            assertNull(tick.thrown.get());
            assertTrue(table.holds(id));
            assertFalse(table.calls().contains("begin"));
            assertSame(entry, store.entries.get(KEY));
            assertEquals(State.CLAIMED, entry.state());
            assertEquals(9, store.dispatcher.permits.availablePermits());
            assertActions(0);

            latch.countDown();
            awaitTrue("the job did not end", () -> store.dispatcher.permits.availablePermits() == 10);

            assertActions(1);
            assertInjectedIsTheEntryOf(parked);
            assertTrue(table.holds(id));
            assertAllZero();
        });
    }

    @Test
    public void removalGetsTheEntryBeforeTheClaimOfTheHolder() throws Exception {
        loop(() -> {
            store = databaseStore(LONG_TIMEOUT, NO_GRACE);
            long id = table.seed(STORE, KEY, "application/json", BODY);
            final CallbackPoll holder = poll(writers.get(0));
            CallbackPoll other = poll(writer());
            other.tick();
            assertFalse(store.suspend(parked(KEY), 1));
            ParkedEntry entry = store.entries.get(KEY);
            RecordingTable.Gate claim = table.blockAt("begin");
            Call tick = start(() -> {
                holder.tick();
                return null;
            });
            assertTrue(claim.awaitArrival());
            assertEquals(State.CLAIMED, entry.state());

            other.tick();

            assertFalse(table.holds(id));
            assertActions(0, EXPIRED_RUN);

            claim.release();
            join(tick);

            assertEquals(State.READY, entry.state());
            assertSame(entry, store.entries.get(KEY));
            assertEquals(10, store.dispatcher.permits.availablePermits());
            assertEquals(0, store.activeJobs.get());
            assertActions(0, EXPIRED_RUN);
        });
    }

    @Test
    public void claimOfTheHolderGetsTheEntryBeforeTheRemoval() throws Exception {
        loop(() -> {
            store = databaseStore(LONG_TIMEOUT, NO_GRACE);
            long id = table.seed(STORE, KEY, "application/json", BODY);
            final CallbackPoll holder = poll(writers.get(0));
            final CallbackPoll other = poll(writer());
            other.tick();
            MessageContext parked = parked(KEY);
            assertFalse(store.suspend(parked, 1));
            ParkedEntry entry = store.entries.get(KEY);
            RecordingTable.Gate claim = table.blockAt("begin");
            Call holderTick = start(() -> {
                holder.tick();
                return null;
            });
            assertTrue(claim.awaitArrival());
            assertEquals(State.CLAIMED, entry.state());
            RecordingTable.Gate removal = table.blockAt("begin");
            Call otherTick = start(() -> {
                other.tick();
                return null;
            });
            assertTrue(removal.awaitArrival());
            assertEquals(8, store.dispatcher.permits.availablePermits());

            claim.release();
            join(holderTick);

            assertActions(1);
            assertInjectedIsTheEntryOf(parked);

            removal.release();
            join(otherTick);

            assertFalse(table.holds(id));
            assertActions(1);
            assertEquals(10, store.dispatcher.permits.availablePermits());
            assertAllZero();
        });
    }

    @Test
    public void callbackBetweenTheSweepClaimAndItsPutBackIsTakenByTheNextTick() throws Exception {
        loop(() -> {
            store = databaseStore(SHORT_TIMEOUT, LONG_GRACE);
            store.dispatcher = new Dispatcher(TestExecutors.direct(), 0);
            MessageContext parked = parked(KEY);
            assertFalse(store.suspend(parked, 1));
            ParkedEntry entry = store.entries.get(KEY);
            awaitExpiry(entry);
            Pause beforeRevert = pauseAt(SuspendMessageStore.BEFORE_REVERT);
            Call sweep = start(() -> {
                store.sweep();
                return null;
            });
            reached(beforeRevert);
            assertEquals(State.CLAIMED, entry.state());

            store.resume(callback(KEY));

            assertEquals(Collections.singletonList(KEY), table.keys());
            assertEquals(State.CLAIMED, entry.state());
            assertActions(0);

            beforeRevert.release.countDown();
            join(sweep);

            assertEquals(State.READY, entry.state());
            assertSame(entry, store.entries.get(KEY));
            store.dispatcher.permits.release(1);

            poll(writers.get(0)).tick();

            assertTrue(table.keys().isEmpty());
            assertActions(1);
            assertInjectedIsTheEntryOf(parked);
            assertEquals(BODY, payloadOf(environment.injected.get(0)));
            assertEquals(1, store.dispatcher.permits.availablePermits());
            assertAllZero();
        });
    }

    @Test
    public void destroyWinsOverASuspendHeldAtTheDrainClaimInLocalMode() throws Exception {
        loop(() -> destroyWinsOverASuspendHeldAtTheDrainClaim(localStore()));
    }

    @Test
    public void destroyWinsOverASuspendHeldAtTheDrainClaimInDatabaseMode() throws Exception {
        loop(() -> destroyWinsOverASuspendHeldAtTheDrainClaim(databaseStore(LONG_TIMEOUT, LONG_GRACE)));
    }

    @Test
    public void suspendWinsOverTheDestroyAtTheDrainClaimInLocalMode() throws Exception {
        loop(() -> suspendWinsOverTheDestroyAtTheDrainClaim(localStore()));
    }

    @Test
    public void suspendWinsOverTheDestroyAtTheDrainClaimInDatabaseMode() throws Exception {
        loop(() -> suspendWinsOverTheDestroyAtTheDrainClaim(databaseStore(LONG_TIMEOUT, LONG_GRACE)));
    }

    private void destroyWinsOverASuspendHeldAtTheDrainClaim(SuspendMessageStore created) throws Exception {
        store = created;
        final MessageContext parked = parked(KEY);
        int reservedBefore = store.reservedEntries.get();
        Pause afterPut = pauseAt(SuspendMessageStore.AFTER_PUT);
        Pause drainClaim = pauseAt(SuspendMessageStore.AFTER_DRAIN_CLAIM);
        Call suspend = start(() -> store.suspend(parked, 1));
        reached(afterPut);
        store.startDraining();
        afterPut.release.countDown();
        reached(drainClaim);
        ParkedEntry entry = store.entries.get(KEY);
        assertEquals(State.CLAIMED, entry.state());

        destroyPassesItsBound();

        assertActions(0, DESTROY_RUN);
        assertTrue(store.entries.isEmpty());
        assertTrue(suspend.thread.isAlive());

        drainClaim.release.countDown();
        join(suspend);

        assertNull(suspend.thrown.get());
        assertEquals(Boolean.FALSE, suspend.returned.get());
        assertNull(((Axis2MessageContext) parked).getAxis2MessageContext().getProperty(SynapseConstants.HTTP_SC));
        assertActions(0, DESTROY_RUN);
        assertEquals(reservedBefore, store.reservedEntries.get());
        assertTrue(table.calls().isEmpty());
        assertAllZero();
    }

    private void suspendWinsOverTheDestroyAtTheDrainClaim(SuspendMessageStore created) throws Exception {
        store = created;
        final MessageContext parked = parked(KEY);
        int reservedBefore = store.reservedEntries.get();
        Pause afterPut = pauseAt(SuspendMessageStore.AFTER_PUT);
        Pause drainClaim = pauseAt(SuspendMessageStore.AFTER_DRAIN_CLAIM);
        Call suspend = start(() -> store.suspend(parked, 1));
        reached(afterPut);
        store.startDraining();
        afterPut.release.countDown();
        reached(drainClaim);
        ParkedEntry entry = store.entries.get(KEY);
        assertEquals(State.CLAIMED, entry.state());
        Pause settlePass = pauseAt(SuspendMessageStore.SETTLE_PASS);
        Call destroy = start(() -> {
            store.destroy();
            return null;
        });
        reached(settlePass);
        assertSame(entry, store.entries.get(KEY));

        drainClaim.release.countDown();
        join(suspend);

        assertNull(suspend.returned.get());
        assertTrue(suspend.thrown.get() instanceof SynapseException);
        assertEquals("Suspending store [S] is draining and parks no new flow", suspend.thrown.get().getMessage());
        assertEquals(503, ((Axis2MessageContext) parked).getAxis2MessageContext()
                .getProperty(SynapseConstants.HTTP_SC));
        assertTrue(store.entries.isEmpty());

        settlePass.release.countDown();
        join(destroy);

        assertNull(destroy.thrown.get());
        assertTrue(store.destroyed);
        assertActions(0);
        assertEquals(reservedBefore, store.reservedEntries.get());
        assertTrue(table.calls().isEmpty());
        assertAllZero();
    }

    private interface Scenario {

        void run() throws Exception;
    }

    private interface Step {

        Object run() throws Exception;
    }

    private static final class Pause {

        final CountDownLatch reached = new CountDownLatch(1);
        final CountDownLatch release = new CountDownLatch(1);
    }

    private static final class Call {

        final AtomicReference<Throwable> thrown = new AtomicReference<>();
        final AtomicReference<Object> returned = new AtomicReference<>();
        Thread thread;
    }

    private void loop(Scenario scenario) throws Exception {
        int completed = 0;
        for (int i = 0; i < LOOPS; i++) {
            open();
            try {
                scenario.run();
            } finally {
                close();
            }
            completed++;
        }
        assertEquals(LOOPS, completed);
        System.out.println("ParkedEntryInterleavingTest " + testName.getMethodName() + " loops " + completed);
    }

    private void open() throws Exception {
        table = new RecordingTable();
        writers = new ArrayList<>();
        transport = new RecordingTransport();
        runs = new CopyOnWriteArrayList<>();
        parkedEntries = new CopyOnWriteArrayList<>();
        pauses = new ConcurrentHashMap<>();
        latches = new ArrayList<>();
        executors = new ArrayList<>();
        store = null;
        environment = CountingEnvironment.create(TestExecutors.direct());
        environment.getSynapseConfiguration().addSequence("CallbackOrphanSeq", recording("ORPHAN"));
        writer();
    }

    private void close() {
        for (CountDownLatch latch : latches) {
            latch.countDown();
        }
        try {
            if (store != null) {
                assertTrue("reserved " + store.reservedEntries.get(), store.reservedEntries.get() >= 0);
                assertTrue("earlyReserved " + store.reservedEarlyEvents.get(), store.reservedEarlyEvents.get() >= 0);
                assertTrue("inFlight " + store.activeJobs.get(), store.activeJobs.get() >= 0);
                if (!store.destroyed) {
                    store.destroy();
                }
            }
        } finally {
            SuspendServices.withdraw();
            for (CallbackWriter writer : writers) {
                writer.stop();
            }
            for (ExecutorService executor : executors) {
                executor.shutdownNow();
            }
        }
    }

    private void assertActions(int injects, String... outcomeRuns) {
        assertEquals(injects, environment.injected.size());
        assertEquals(Arrays.asList(outcomeRuns), runs);
    }

    // The store parks a copy. The flow that resumes is the copy, with the message id of the request.
    private void assertInjectedIsTheEntryOf(MessageContext request) {
        assertEquals(1, environment.injected.size());
        assertEquals(1, parkedEntries.size());
        MessageContext injected = environment.injected.get(0);
        assertSame(parkedEntries.get(0).context(), injected);
        assertNotSame(request, injected);
        assertEquals(request.getMessageID(), injected.getMessageID());
    }

    private void assertAllZero() {
        assertTrue(store.entries.isEmpty());
        assertTrue(store.earlyEvents.isEmpty());
        assertTrue(store.destroyQueue.isEmpty());
        assertEquals(0, store.reservedEntries.get());
        assertEquals(0, store.reservedEarlyEvents.get());
        assertEquals(0, store.activeJobs.get());
        assertEquals(0, store.activeCount());
    }

    private void destroyPassesItsBound() {
        long bound = (store.usesDatabase() ? SuspendConstants.CLAIM_WAIT_MILLIS : 0)
                + SuspendConstants.SETTLE_MARGIN_MILLIS;
        long start = System.nanoTime();
        store.destroy();
        long millis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
        assertTrue("destroy took " + millis + " ms", millis >= bound);
        assertTrue(store.destroyed);
    }

    private Pause pauseAt(String step) {
        Pause pause = new Pause();
        latches.add(pause.release);
        pauses.put(step, pause);
        return pause;
    }

    private static void reached(Pause pause) throws InterruptedException {
        assertTrue("the step was not reached", pause.reached.await(10, TimeUnit.SECONDS));
    }

    private static Call start(final Step step) {
        final Call call = new Call();
        call.thread = new Thread(() -> {
            try {
                call.returned.set(step.run());
            } catch (Throwable t) {
                call.thrown.set(t);
            }
        });
        call.thread.setDaemon(true);
        call.thread.start();
        return call;
    }

    private static void join(Call call) throws InterruptedException {
        call.thread.join(10000);
        assertFalse("the thread did not end", call.thread.isAlive());
    }

    // A step is held longer than the bound of a destroy with registry database.
    private static void await(CountDownLatch latch) {
        try {
            if (!latch.await(60, TimeUnit.SECONDS)) {
                throw new IllegalStateException("the test did not release the step");
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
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

    private static String payloadOf(MessageContext context) {
        return new String(JsonUtil.jsonPayloadToByteArray(
                ((Axis2MessageContext) context).getAxis2MessageContext()), StandardCharsets.UTF_8);
    }

    private CallbackWriter writer() {
        CallbackWriter writer = new CallbackWriter(table);
        writer.start();
        writers.add(writer);
        return writer;
    }

    private CallbackPoll poll(CallbackWriter writer) {
        return new CallbackPoll(table, writer);
    }

    private ExecutorService gated(CountDownLatch latch) {
        ExecutorService executor = TestExecutors.gated(latch);
        executors.add(executor);
        latches.add(latch);
        return executor;
    }

    private MessageContext parked(String key) throws Exception {
        MessageContext context = Contexts.parked(key, transport);
        context.getConfiguration().addSequence("PendingTimeoutSeq", recording("TIMEOUT"));
        context.getConfiguration().addSequence("PendingDestroySeq", recording("DESTROY"));
        return context;
    }

    private static MessageContext callback(String key) throws Exception {
        MessageContext context = Contexts.json(BODY);
        ((Axis2MessageContext) context).getAxis2MessageContext().setProperty(Constants.Configuration.CONTENT_TYPE,
                "application/json");
        context.setProperty(Contexts.CORRELATION_PROPERTY, key);
        return context;
    }

    private SequenceMediator recording(final String label) {
        final List<String> recorded = runs;
        SequenceMediator sequence = new SequenceMediator();
        sequence.addChild(new AbstractMediator() {
            @Override
            public boolean mediate(MessageContext context) {
                Object reason = context.getProperty(SuspendConstants.PROP_SUSPEND_REASON);
                recorded.add(label + "(" + (reason == null ? "" : reason + ", ")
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

    private SuspendMessageStore localStore() {
        return store(SuspendConstants.REGISTRY_NONE, LONG_TIMEOUT, LONG_GRACE);
    }

    private SuspendMessageStore databaseStore(long timeoutMillis, long graceMillis) {
        SuspendServices.publish(new SuspendServices.Services(table, writers.get(0), RecordingTable.GROUP));
        return store(SuspendConstants.REGISTRY_DATABASE, timeoutMillis, graceMillis);
    }

    private SuspendMessageStore store(String registryMode, long timeoutMillis, long graceMillis) {
        Map<String, Object> parameters = new HashMap<>();
        parameters.put(SuspendConstants.PARAM_CORRELATION_PROPERTY, Contexts.CORRELATION_PROPERTY);
        parameters.put(SuspendConstants.PARAM_TIMEOUT, String.valueOf(timeoutMillis));
        parameters.put(SuspendConstants.PARAM_ON_TIMEOUT, "PendingTimeoutSeq");
        parameters.put(SuspendConstants.PARAM_ON_NOT_FOUND, "CallbackOrphanSeq");
        parameters.put(SuspendConstants.PARAM_ON_DESTROY, "PendingDestroySeq");
        parameters.put(SuspendConstants.PARAM_MAX_ENTRIES, "3000");
        parameters.put(SuspendConstants.PARAM_GRACE, String.valueOf(graceMillis));
        parameters.put(SuspendConstants.PARAM_HEADERS, SuspendConstants.HEADERS_KEEP);
        parameters.put(SuspendConstants.PARAM_REGISTRY, registryMode);
        final Map<String, Pause> steps = pauses;
        final List<ParkedEntry> captured = parkedEntries;
        final SuspendMessageStore created = new SuspendMessageStore();
        created.setName(STORE);
        created.setParameters(parameters);
        created.init(environment);
        created.sweep.cancel(false);
        created.dispatcher = new Dispatcher(TestExecutors.direct(), 10);
        created.stepHook = step -> {
            if (SuspendMessageStore.AFTER_PUT.equals(step)) {
                captured.add(created.entries.get(KEY));
            }
            Pause pause = steps.remove(step);
            if (pause != null) {
                pause.reached.countDown();
                await(pause.release);
            }
        };
        return created;
    }
}
