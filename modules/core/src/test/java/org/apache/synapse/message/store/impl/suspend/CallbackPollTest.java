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
import org.apache.synapse.commons.json.JsonUtil;
import org.apache.synapse.core.axis2.Axis2MessageContext;
import org.apache.synapse.mediators.AbstractMediator;
import org.apache.synapse.mediators.base.SequenceMediator;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import java.lang.reflect.Field;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BooleanSupplier;
import java.util.function.LongSupplier;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotSame;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

public class CallbackPollTest {

    private static final String STORE = "S";
    private static final String KEY = "k1";
    private static final String BODY = "{\"result\":\"ok\"}";
    private static final String JSON = "application/json";
    private static final long GRACE_MILLIS = 1000;
    private static final long LONG_GRACE_MILLIS = 60000;
    private static final String TAKEN_LINE =
            "Suspending store [S] found the callback entry of key [k1] already taken, the flow keeps waiting";
    private static final String LATE_LINE = "Suspending store [S] handed key [k1] off after the store was "
            + "destroyed, entry cleaned, no outcome sequence runs";
    private static final String WAIT_PASSED_LINE = "Suspending store [S] does not know the outcome of the claim "
            + "of the callback entry of key [%s], the delete was not confirmed within 10000 ms, nothing runs "
            + "without a confirmed claim";

    private final RecordingTable table = new RecordingTable();
    private final CallbackWriter writer = new CallbackWriter(table);
    private final CallbackWriter idle = new CallbackWriter(table);
    private final RecordingTransport transport = new RecordingTransport();
    private final AtomicLong clock = new AtomicLong(0);
    private final List<SuspendMessageStore> stores = new ArrayList<>();
    private final List<String> runs = new CopyOnWriteArrayList<>();

    private CountingEnvironment environment;
    private LogLines logLines;
    private CallbackPoll poll;

    @Before
    public void createEnvironment() throws Exception {
        environment = CountingEnvironment.create(TestExecutors.direct());
        environment.getSynapseConfiguration().addSequence("CallbackOrphanSeq", recording("ORPHAN"));
        logLines = LogLines.attach();
        writer.start();
        SuspendServices.publish(new SuspendServices.Services(table, writer, RecordingTable.GROUP));
        poll = new CallbackPoll(table, writer, clock::get);
    }

    @After
    public void destroyStores() {
        logLines.detach();
        try {
            for (SuspendMessageStore store : stores) {
                if (!store.destroyed) {
                    store.destroy();
                }
            }
        } finally {
            SuspendServices.withdraw();
            writer.stop();
            idle.stop();
        }
    }

    @Test
    public void holderTakesTheEntryAndTheFlowResumesWithItsContent() throws Exception {
        SuspendMessageStore store = databaseStore(STORE, LONG_GRACE_MILLIS);
        MessageContext request = parked(KEY);
        store.suspend(request, 1);
        ParkedEntry entry = store.entries.get(KEY);
        long id = table.seed(STORE, KEY, JSON, BODY);

        poll.tick();

        assertFalse(table.holds(id));
        assertEquals(1, environment.injected.size());
        MessageContext resumed = environment.injected.get(0);
        assertSame(entry.context(), resumed);
        assertNotSame(request, resumed);
        assertEquals(request.getMessageID(), resumed.getMessageID());
        assertEquals(BODY, payloadOf(resumed));
        assertEquals(State.CLAIMED, entry.state());
        assertTrue(store.entries.isEmpty());
        assertEquals(0, store.reservedEntries.get());
        assertEquals(0, store.activeJobs.get());
        assertEquals(10, permits(store));
        assertEquals(Arrays.asList("highestId", "readOpen 0", "readContent [" + id + "]"),
                table.calls().subList(0, 3));
        assertEquals(1, Collections.frequency(table.calls(), "delete " + id));
        assertTrue(runs.isEmpty());
    }

    @Test
    public void countZeroPutsTheFlowBackAndReleasesThePermit() throws Exception {
        SuspendMessageStore store = databaseStore(STORE, LONG_GRACE_MILLIS);
        store.suspend(parked(KEY), 1);
        ParkedEntry entry = store.entries.get(KEY);
        long id = table.seed(STORE, KEY, JSON, BODY);
        RecordingTable.Gate delete = table.blockAt("begin");
        Thread tick = start(poll::tick);
        assertTrue(delete.awaitArrival());
        assertEquals(State.CLAIMED, entry.state());

        table.remove(id);
        delete.release();
        join(tick);

        assertEquals(State.READY, entry.state());
        assertSame(entry, store.entries.get(KEY));
        assertEquals(10, permits(store));
        assertEquals(1, logLines.count(TAKEN_LINE));
        assertEquals(Level.WARNING, logLines.record(TAKEN_LINE).getLevel());
        assertTrue(environment.injected.isEmpty());
        assertTrue(runs.isEmpty());
    }

    @Test
    public void failingDeletePutsTheFlowBackAndReleasesThePermit() throws Exception {
        SuspendMessageStore store = databaseStore(STORE, LONG_GRACE_MILLIS);
        store.suspend(parked(KEY), 1);
        ParkedEntry entry = store.entries.get(KEY);
        long id = table.seed(STORE, KEY, JSON, BODY);
        table.failDeleteOf(id);

        poll.tick();

        String line = "Suspending store [S] does not know the outcome of the claim of the callback entry of key [k1], "
                + "delete of id " + id + " failed, nothing runs without a confirmed claim";
        assertEquals(1, logLines.count(line));
        assertEquals(Level.WARNING, logLines.record(line).getLevel());
        assertEquals(State.READY, entry.state());
        assertSame(entry, store.entries.get(KEY));
        assertTrue(table.holds(id));
        assertEquals(10, permits(store));
        assertTrue(environment.injected.isEmpty());
        assertTrue(runs.isEmpty());
    }

    @Test
    public void noFreePermitLeavesTheEntryAndTheFlowReady() throws Exception {
        SuspendMessageStore store = databaseStore(STORE, LONG_GRACE_MILLIS);
        store.dispatcher = new Dispatcher(TestExecutors.direct(), 0);
        store.suspend(parked(KEY), 1);
        ParkedEntry entry = store.entries.get(KEY);
        long id = table.seed(STORE, KEY, JSON, BODY);

        poll.tick();

        String line = "Suspend store poll left 1 callbacks for the next tick, no free dispatch permit";
        assertEquals(1, logLines.count(line));
        assertEquals(Level.WARNING, logLines.record(line).getLevel());
        assertTrue(table.holds(id));
        assertEquals(State.READY, entry.state());
        assertEquals(0, permits(store));
        assertEquals(Arrays.asList("highestId", "readOpen 0"), table.calls());
        assertTrue(environment.injected.isEmpty());
    }

    @Test
    public void unheldEntryIsNotRemovedInItsFirstTickWithGraceZero() throws Exception {
        SuspendMessageStore store = databaseStore(STORE, 0);
        long id = table.seed(STORE, "k9", JSON, BODY);

        poll.tick();

        assertTrue(table.holds(id));
        assertEquals(Arrays.asList("highestId", "readOpen 0"), table.calls());
        assertEquals(10, permits(store));
        assertTrue(runs.isEmpty());
    }

    @Test
    public void unheldEntryIsRemovedAfterTheGraceAndRunsNotFoundOnce() throws Exception {
        SuspendMessageStore store = databaseStore(STORE, GRACE_MILLIS);
        long id = table.seed(STORE, "k9", JSON, BODY);

        poll.tick();
        clock.set(TimeUnit.MILLISECONDS.toNanos(GRACE_MILLIS) - 1);
        poll.tick();

        assertTrue(table.holds(id));
        assertTrue(runs.isEmpty());

        clock.set(TimeUnit.MILLISECONDS.toNanos(GRACE_MILLIS));
        poll.tick();

        assertFalse(table.holds(id));
        assertEquals(Collections.singletonList("ORPHAN(EXPIRED_EVENT, k9)"), runs);
        assertEquals(1, logLines.count(
                "Suspending store [S] no parked flow for key [k9], reason EXPIRED_EVENT, running CallbackOrphanSeq"));

        poll.tick();

        assertEquals(Collections.singletonList("ORPHAN(EXPIRED_EVENT, k9)"), runs);
        assertEquals(10, permits(store));
        assertTrue(environment.injected.isEmpty());
    }

    @Test
    public void unheldEntryPastTheGraceWhoseDeleteFailsRunsNoNotFoundSequenceAndStays() throws Exception {
        SuspendMessageStore store = databaseStore(STORE, 0);
        long id = table.seed(STORE, "k9", JSON, BODY);
        poll.tick();
        table.failDeleteOf(id);

        poll.tick();

        assertEquals(1, Collections.frequency(table.calls(), "delete " + id));
        assertTrue(runs.isEmpty());
        assertTrue(table.holds(id));
        assertEquals(10, permits(store));
        assertTrue(environment.injected.isEmpty());
    }

    @Test
    public void groupsOfAPageFollowTheTriggerLimitAndEachIsSettledBeforeTheNextIsRead() throws Exception {
        long pollIntervalMillis = SuspendServices.pollIntervalMillis();
        long writeWaitMillis = SuspendServices.writeWaitMillis();
        long maxTriggerBytes = SuspendServices.maxTriggerBytes();
        long drainTimeoutMillis = SuspendServices.drainTimeoutMillis();
        SuspendServices.configure(pollIntervalMillis, writeWaitMillis, SuspendConstants.MAX_MAX_TRIGGER_BYTES,
                drainTimeoutMillis);
        try {
            SuspendMessageStore store = databaseStore(STORE, LONG_GRACE_MILLIS);
            List<Long> ids = new ArrayList<>();
            for (int i = 1; i <= 20; i++) {
                store.suspend(parked("k" + i), 1);
                ids.add(table.seed(STORE, "k" + i, JSON, BODY));
            }
            final List<Integer> callsAtInject = new CopyOnWriteArrayList<>();
            environment.onInject = context -> callsAtInject.add(table.calls().size());

            poll.tick();

            List<String> calls = table.calls();
            List<Integer> reads = new ArrayList<>();
            List<String> readCalls = new ArrayList<>();
            for (int i = 0; i < calls.size(); i++) {
                if (calls.get(i).startsWith("readContent ")) {
                    reads.add(i);
                    readCalls.add(calls.get(i));
                }
            }
            assertEquals(Arrays.asList("readContent " + ids.subList(0, 8), "readContent " + ids.subList(8, 16),
                    "readContent " + ids.subList(16, 20)), readCalls);
            assertEquals(20, callsAtInject.size());
            for (int i = 0; i < 20; i++) {
                int at = callsAtInject.get(i);
                int group = i / 8;
                assertTrue("inject " + i, at > reads.get(group));
                if (group < 2) {
                    assertTrue("inject " + i, at <= reads.get(group + 1));
                }
            }
            for (long id : ids) {
                assertFalse(table.holds(id));
            }
            assertTrue(store.entries.isEmpty());
            assertEquals(10, permits(store));
        } finally {
            SuspendServices.configure(pollIntervalMillis, writeWaitMillis, maxTriggerBytes, drainTimeoutMillis);
        }
    }

    @Test
    public void holderTakesAnEntryOlderThanTheGrace() throws Exception {
        SuspendMessageStore store = databaseStore(STORE, GRACE_MILLIS);
        long id = table.seed(STORE, KEY, JSON, BODY);
        poll.tick();
        clock.set(TimeUnit.MILLISECONDS.toNanos(5 * GRACE_MILLIS));
        store.suspend(parked(KEY), 1);
        ParkedEntry entry = store.entries.get(KEY);

        poll.tick();

        assertFalse(table.holds(id));
        assertEquals(1, environment.injected.size());
        assertSame(entry.context(), environment.injected.get(0));
        assertTrue(runs.isEmpty());
        assertEquals(10, permits(store));
    }

    @Test
    public void entryOfAStoreNotDeployedIsRemovedAfterTheKeepTimeAndNotBefore() throws Exception {
        SuspendMessageStore local = localStore("L");
        long missing = table.seed("GONE", "k8", JSON, BODY);
        long notDatabase = table.seed("L", "k7", JSON, BODY);
        long keep = TimeUnit.MILLISECONDS.toNanos(SuspendConstants.FOREIGN_ENTRY_KEEP_MILLIS);

        poll.tick();
        clock.set(keep - 1);
        poll.tick();

        assertTrue(table.holds(missing));
        assertTrue(table.holds(notDatabase));

        clock.set(keep);
        poll.tick();

        assertFalse(table.holds(missing));
        assertFalse(table.holds(notDatabase));
        String gone = "Suspending store [GONE] named by a callback entry for key [k8] is not deployed on this node, "
                + "entry removed";
        assertEquals(1, logLines.count(gone));
        assertEquals(Level.WARNING, logLines.record(gone).getLevel());
        assertEquals(1, logLines.count("Suspending store [L] named by a callback entry for key [k7] is not deployed "
                + "on this node, entry removed"));
        assertFalse(table.calls().toString().contains("readContent"));
        assertEquals(10, permits(local));
        assertTrue(runs.isEmpty());
        assertTrue(environment.injected.isEmpty());
    }

    @Test
    public void moreOpenEntriesThanOnePageAreAllRead() throws Exception {
        SuspendMessageStore store = databaseStore(STORE, LONG_GRACE_MILLIS);
        for (int i = 0; i < SuspendConstants.POLL_PAGE; i++) {
            table.seed(STORE, "o" + i, JSON, BODY);
        }
        store.suspend(parked(KEY), 1);
        long id = table.seed(STORE, KEY, JSON, BODY);

        poll.tick();

        assertFalse(table.holds(id));
        assertEquals(1, environment.injected.size());
        assertTrue(table.calls().contains("readOpen 0"));
        assertTrue(table.calls().contains("readOpen " + SuspendConstants.POLL_PAGE));
        assertEquals(SuspendConstants.POLL_PAGE, table.size());
    }

    @Test
    public void entryWhoseContentIsGonePutsTheFlowBack() throws Exception {
        SuspendMessageStore store = databaseStore(STORE, LONG_GRACE_MILLIS);
        store.suspend(parked(KEY), 1);
        ParkedEntry entry = store.entries.get(KEY);
        long id = table.seed(STORE, KEY, JSON, BODY);
        RecordingTable.Gate read = table.blockAt("readContent");
        Thread tick = start(poll::tick);
        assertTrue(read.awaitArrival());

        table.remove(id);
        read.release();
        join(tick);

        assertEquals(State.READY, entry.state());
        assertSame(entry, store.entries.get(KEY));
        assertEquals(10, permits(store));
        assertFalse(table.calls().contains("begin"));
        assertTrue(environment.injected.isEmpty());
    }

    @Test
    public void firstSeenMapDropsTheIdsThatAreNoLongerOpen() throws Exception {
        SuspendMessageStore store = databaseStore(STORE, GRACE_MILLIS);
        long grace = TimeUnit.MILLISECONDS.toNanos(GRACE_MILLIS);
        long id = table.seed(STORE, "k9", JSON, BODY);
        poll.tick();
        table.remove(id);
        clock.set(2 * grace);
        poll.tick();

        // The id comes back. The poll sees it first now, so its grace starts again.
        table.seedAt(id, STORE, "k9");
        poll.tick();
        clock.set(3 * grace - 1);
        poll.tick();

        assertTrue(table.holds(id));
        assertTrue(runs.isEmpty());

        clock.set(3 * grace);
        poll.tick();

        assertFalse(table.holds(id));
        assertEquals(Collections.singletonList("ORPHAN(EXPIRED_EVENT, k9)"), runs);
        assertEquals(10, permits(store));
    }

    @Test
    public void tickThatFailsInTheMiddleSettlesEveryTake() throws Exception {
        SuspendMessageStore store = databaseStore(STORE, LONG_GRACE_MILLIS);
        store.suspend(parked(KEY), 1);
        store.suspend(parked("k2"), 1);
        long first = table.seed(STORE, KEY, JSON, BODY);
        long second = table.seed(STORE, "k2", JSON, BODY);
        CallbackPoll failing = new CallbackPoll(table, idle, clock::get);
        Thread tick = start(failing::tick);
        awaitTrue("the deletes were not handed to the writer", () -> idle.queue.size() == 2);
        assertEquals(State.CLAIMED, store.entries.get(KEY).state());
        assertEquals(State.CLAIMED, store.entries.get("k2").state());

        // The wait for the first delete fails with an unchecked exception.
        Future<?> wait = idle.queue.peek();
        wait.cancel(false);
        join(tick);

        assertEquals(1, logLines.count("Suspend store poll failed, java.util.concurrent.CancellationException"));
        assertEquals(State.READY, store.entries.get(KEY).state());
        assertEquals(State.READY, store.entries.get("k2").state());
        assertEquals(10, permits(store));
        assertEquals(0, idle.queue.size());
        assertTrue(table.holds(first));
        assertTrue(table.holds(second));
        assertTrue(environment.injected.isEmpty());
        assertTrue(runs.isEmpty());
    }

    @Test
    public void entryWrittenBeforeItsFlowParkedIsTakenByTheFirstTickAfterThePark() throws Exception {
        SuspendMessageStore store = databaseStore(STORE, LONG_GRACE_MILLIS);
        long id = table.seed(STORE, KEY, JSON, BODY);
        poll.tick();
        assertTrue(table.holds(id));
        store.suspend(parked(KEY), 1);
        ParkedEntry entry = store.entries.get(KEY);

        poll.tick();

        assertFalse(table.holds(id));
        assertEquals(1, environment.injected.size());
        assertSame(entry.context(), environment.injected.get(0));
        assertTrue(runs.isEmpty());
    }

    @Test
    public void firstPageIsSettledBeforeTheSecondPageIsRead() throws Exception {
        SuspendMessageStore store = databaseStore(STORE, LONG_GRACE_MILLIS);
        store.suspend(parked(KEY), 1);
        store.suspend(parked("k2"), 1);
        long first = table.seed(STORE, KEY, JSON, BODY);
        for (int i = 1; i < SuspendConstants.POLL_PAGE; i++) {
            table.seed(STORE, "o" + i, JSON, BODY);
        }
        long last = table.seed(STORE, "k2", JSON, BODY);
        final List<Integer> callsAtInject = new CopyOnWriteArrayList<>();
        environment.onInject = context -> callsAtInject.add(table.calls().size());

        poll.tick();

        List<String> calls = table.calls();
        int secondPage = calls.indexOf("readOpen " + SuspendConstants.POLL_PAGE);
        assertTrue(secondPage > 0);
        assertTrue(calls.indexOf("delete " + first) < secondPage);
        assertTrue(calls.indexOf("delete " + last) > secondPage);
        assertEquals(2, callsAtInject.size());
        assertTrue(callsAtInject.get(0) <= secondPage);
        assertFalse(table.holds(first));
        assertFalse(table.holds(last));
    }

    @Test
    public void entryCommittedUnderALowerIdAfterItsPageWasReadIsTakenByTheNextPass() throws Exception {
        SuspendMessageStore store = databaseStore(STORE, LONG_GRACE_MILLIS);
        store.suspend(parked(KEY), 1);
        table.seed(STORE, "k8", JSON, BODY);
        long late = table.reserveId();
        table.seed(STORE, "k9", JSON, BODY);

        poll.tick();

        assertTrue(environment.injected.isEmpty());

        table.seedAt(late, STORE, KEY);
        poll.tick();

        assertFalse(table.holds(late));
        assertEquals(1, environment.injected.size());
        assertTrue(store.entries.isEmpty());
    }

    @Test
    public void executorRefusingTheResumeJobLosesTheCallbackAndPutsTheFlowBack() throws Exception {
        SuspendMessageStore store = databaseStore(STORE, LONG_GRACE_MILLIS);
        store.dispatcher = new Dispatcher(TestExecutors.rejecting(), 10);
        store.suspend(parked(KEY), 1);
        ParkedEntry entry = store.entries.get(KEY);
        long id = table.seed(STORE, KEY, JSON, BODY);

        poll.tick();

        String line = "Suspending store [S] executor refused the job for key [k1] after its callback entry was "
                + "deleted, the callback is lost";
        assertEquals(1, logLines.count(line));
        assertEquals(Level.SEVERE, logLines.record(line).getLevel());
        assertTrue(environment.injected.isEmpty());
        assertTrue(runs.isEmpty());
        assertEquals(State.READY, entry.state());
        assertSame(entry, store.entries.get(KEY));
        assertEquals(10, permits(store));
        assertEquals(0, store.activeJobs.get());
        assertFalse(table.holds(id));
        assertEquals(1, Collections.frequency(table.calls(), "delete " + id));
    }

    @Test
    public void executorRefusingTheJobOfAnExpiredEntryRunsNoSequence() throws Exception {
        SuspendMessageStore store = databaseStore(STORE, 0);
        store.dispatcher = new Dispatcher(TestExecutors.rejecting(), 10);
        long id = table.seed(STORE, "k9", JSON, BODY);
        poll.tick();

        poll.tick();

        String line = "Suspending store [S] executor refused the job for key [k9] after its callback entry was "
                + "deleted, the callback is lost";
        assertEquals(1, logLines.count(line));
        assertEquals(Level.SEVERE, logLines.record(line).getLevel());
        assertTrue(runs.isEmpty());
        assertFalse(table.holds(id));
        assertEquals(1, Collections.frequency(table.calls(), "delete " + id));
        assertEquals(10, permits(store));
    }

    @Test
    public void countOneAfterTheStoreWasDestroyedRunsNothingAndLeavesNothing() throws Exception {
        SuspendMessageStore store = databaseStore(STORE, LONG_GRACE_MILLIS);
        store.suspend(parked(KEY), 1);
        ParkedEntry entry = store.entries.get(KEY);
        long id = table.seed(STORE, KEY, JSON, BODY);
        RecordingTable.Gate delete = table.blockAt("begin");
        // The clock of the poll goes back at each read, so its wait for the delete outlasts the bound of the destroy.
        Thread tick = start(new CallbackPoll(table, writer, backwards())::tick);
        assertTrue(delete.awaitArrival());
        assertEquals(State.CLAIMED, entry.state());
        store.destroy();
        assertTrue(store.destroyed);
        List<String> afterDestroy = new ArrayList<>(runs);
        assertEquals(Collections.singletonList("DESTROY(k1)"), afterDestroy);

        delete.release();
        join(tick);

        assertFalse(table.holds(id));
        assertEquals(afterDestroy, runs);
        assertTrue(environment.injected.isEmpty());
        assertEquals(1, logLines.count(LATE_LINE));
        assertTrue(store.entries.isEmpty());
        assertEquals(0, store.reservedEntries.get());
        assertEquals(0, store.activeJobs.get());
        assertEquals(10, permits(store));
    }

    @Test
    public void deletesOfAPageShareOneDeadline() throws Exception {
        SuspendMessageStore store = databaseStore(STORE, LONG_GRACE_MILLIS);
        store.suspend(parked(KEY), 1);
        store.suspend(parked("k2"), 1);
        table.seed(STORE, KEY, JSON, BODY);
        table.seed(STORE, "k2", JSON, BODY);
        CallbackPoll waiting = new CallbackPoll(table, idle);

        long start = System.nanoTime();
        waiting.tick();
        long millis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);

        assertTrue("the tick took " + millis + " ms", millis >= SuspendConstants.CLAIM_WAIT_MILLIS);
        assertTrue("the tick took " + millis + " ms", millis < 2 * SuspendConstants.CLAIM_WAIT_MILLIS);
        assertEquals(State.READY, store.entries.get(KEY).state());
        assertEquals(State.READY, store.entries.get("k2").state());
        assertEquals(1, logLines.count(String.format(WAIT_PASSED_LINE, KEY)));
        assertEquals(1, logLines.count(String.format(WAIT_PASSED_LINE, "k2")));
        assertEquals(10, permits(store));
        assertEquals(0, idle.queue.size());
    }

    @Test
    public void noFlowIsClaimedWhileTheContentIsRead() throws Exception {
        SuspendMessageStore store = databaseStore(STORE, LONG_GRACE_MILLIS);
        store.suspend(parked(KEY), 1);
        ParkedEntry entry = store.entries.get(KEY);
        long id = table.seed(STORE, KEY, JSON, BODY);
        RecordingTable.Gate read = table.blockAt("readContent");
        Thread tick = start(poll::tick);
        assertTrue(read.awaitArrival());

        assertEquals(State.READY, entry.state());
        assertEquals(9, permits(store));

        read.release();
        join(tick);

        assertFalse(table.holds(id));
        assertEquals(1, environment.injected.size());
    }

    @Test
    public void atMostOneHundredEntriesOfAMissingStoreAreRemovedInOnePass() throws Exception {
        int entries = SuspendConstants.FOREIGN_TAKES_PER_PASS + 50;
        for (int i = 0; i < entries; i++) {
            table.seed("GONE", "f" + i, JSON, BODY);
        }
        poll.tick();
        clock.set(TimeUnit.MILLISECONDS.toNanos(SuspendConstants.FOREIGN_ENTRY_KEEP_MILLIS));

        poll.tick();

        assertEquals(50, table.size());
        assertEquals(SuspendConstants.FOREIGN_TAKES_PER_PASS, logLines.countText("is not deployed on this node"));

        poll.tick();

        assertEquals(0, table.size());
        assertEquals(entries, logLines.countText("is not deployed on this node"));
    }

    @Test
    public void passEndsAtTheHighestIdReadAtItsStartWhileNewEntriesKeepComing() throws Exception {
        SuspendMessageStore store = databaseStore(STORE, LONG_GRACE_MILLIS);
        store.suspend(parked(KEY), 1);
        for (int i = 0; i < 10; i++) {
            table.seed(STORE, "o" + i, JSON, BODY);
        }
        final long late = table.reserveId();
        for (int i = 10; i < 999; i++) {
            table.seed(STORE, "o" + i, JSON, BODY);
        }
        final AtomicBoolean lateCommitted = new AtomicBoolean(false);
        final AtomicLong added = new AtomicLong(0);
        // Every open read is followed by a page worth of new entries. After the first read the entry of the flow
        // is committed under a lower id.
        table.onReadOpen(() -> {
            for (int i = 0; i < SuspendConstants.POLL_PAGE; i++) {
                table.seed(STORE, "n" + added.getAndIncrement(), JSON, BODY);
            }
            if (lateCommitted.compareAndSet(false, true)) {
                table.seedAt(late, STORE, KEY);
            }
        });

        poll.tick();

        List<String> reads = new ArrayList<>();
        for (String call : table.calls()) {
            if (call.startsWith("readOpen")) {
                reads.add(call);
            }
        }
        assertEquals(Arrays.asList("readOpen 0", "readOpen 501"), reads);
        assertTrue(table.holds(late));
        assertTrue(environment.injected.isEmpty());

        table.onReadOpen(() -> { });
        poll.tick();

        assertFalse(table.holds(late));
        assertEquals(1, environment.injected.size());
    }

    @Test
    public void fullPageWithNoFreePermitReadsNoContent() throws Exception {
        SuspendMessageStore store = databaseStore(STORE, 0);
        store.dispatcher = new Dispatcher(TestExecutors.direct(), 0);
        for (int i = 0; i < SuspendConstants.POLL_PAGE; i++) {
            table.seed(STORE, "o" + i, JSON, BODY);
        }
        poll.tick();

        poll.tick();

        assertFalse(table.calls().toString().contains("readContent"));
        assertEquals(1, logLines.count(
                "Suspend store poll left 500 callbacks for the next tick, no free dispatch permit"));
        assertEquals(SuspendConstants.POLL_PAGE, table.size());
        assertEquals(0, permits(store));
    }

    @Test
    public void failingContentReadOfExpiredEntriesLeavesThePermitCount() throws Exception {
        SuspendMessageStore store = databaseStore(STORE, 0);
        for (int i = 0; i < 3; i++) {
            table.seed(STORE, "k9" + i, JSON, BODY);
        }
        poll.tick();
        table.throwInReadContent(1, new IllegalStateException("content read broke"));
        int before = permits(store);

        poll.tick();

        assertEquals(before, permits(store));
        assertEquals(1, logLines.count("Suspend store poll failed, content read broke"));
        assertEquals(3, table.size());
        assertTrue(runs.isEmpty());
    }

    @Test
    public void failureAfterSomeTakesGivesBackExactlyThoseOnce() throws Exception {
        SuspendMessageStore store = databaseStore(STORE, LONG_GRACE_MILLIS);
        store.dispatcher = new Dispatcher(TestExecutors.direct(), 2);
        store.suspend(parked(KEY), 1);
        store.suspend(parked("k2"), 1);
        store.suspend(parked("k3"), 1);
        table.seed(STORE, KEY, JSON, BODY);
        table.seed(STORE, "k2", JSON, BODY);
        table.seed(STORE, "k3", JSON, BODY);
        CallbackPoll failing = new CallbackPoll(table, idle, clock::get);
        Thread tick = start(failing::tick);
        awaitTrue("the deletes were not handed to the writer", () -> idle.queue.size() == 2);
        assertEquals(0, permits(store));
        assertEquals(State.CLAIMED, store.entries.get(KEY).state());
        assertEquals(State.CLAIMED, store.entries.get("k2").state());
        assertEquals(State.READY, store.entries.get("k3").state());

        Future<?> wait = idle.queue.peek();
        wait.cancel(false);
        join(tick);

        assertEquals(2, permits(store));
        assertEquals(State.READY, store.entries.get(KEY).state());
        assertEquals(State.READY, store.entries.get("k2").state());
        assertEquals(State.READY, store.entries.get("k3").state());
        assertEquals(0, store.rejectedClaims.get());
        assertEquals(0, idle.queue.size());
        assertEquals(1, logLines.countText("Suspend store poll failed"));
        assertFalse(logLines.containsText("no free dispatch permit"));
    }

    @Test
    public void deadlineOfAGroupStartsBeforeItsFirstClaim() throws Exception {
        SuspendMessageStore store = databaseStore(STORE, LONG_GRACE_MILLIS);
        store.suspend(parked(KEY), 1);
        final ParkedEntry entry = store.entries.get(KEY);
        table.seed(STORE, KEY, JSON, BODY);
        final List<String> reads = new CopyOnWriteArrayList<>();
        LongSupplier watching = () -> {
            boolean contentRead = table.calls().toString().contains("readContent");
            reads.add((contentRead ? "after the content read, " : "before the content read, ") + entry.state());
            return 0;
        };

        new CallbackPoll(table, writer, watching).tick();

        int deadline = reads.indexOf("after the content read, READY");
        int firstClaimed = reads.indexOf("after the content read, CLAIMED");
        assertTrue(reads.toString(), deadline >= 0);
        assertTrue(reads.toString(), firstClaimed > deadline);
        assertEquals(1, environment.injected.size());
    }

    @Test
    public void completePassesEmptyTheFirstSeenMap() throws Exception {
        databaseStore(STORE, LONG_GRACE_MILLIS);
        for (int i = 0; i < 50000; i++) {
            table.seed(STORE, "o" + i, JSON, BODY);
        }
        poll.tick();
        assertEquals(50000, firstSeen(poll).size());
        table.removeAll();

        poll.tick();

        assertTrue(firstSeen(poll).isEmpty());

        poll.tick();

        assertTrue(firstSeen(poll).isEmpty());
    }

    @Test
    public void passThatFailsAfterItsFirstPageRemovesNoId() throws Exception {
        databaseStore(STORE, LONG_GRACE_MILLIS);
        for (int i = 0; i < 600; i++) {
            table.seed(STORE, "o" + i, JSON, BODY);
        }
        poll.tick();
        Map<Long, Long> seen = new HashMap<>(firstSeen(poll));
        assertEquals(600, seen.size());
        for (long id = 501; id < 600; id++) {
            table.remove(id);
        }
        table.throwInReadOpen(4, new IllegalStateException("open read broke"));
        clock.set(TimeUnit.SECONDS.toNanos(5));

        poll.tick();

        assertEquals(1, logLines.count("Suspend store poll failed, open read broke"));
        assertEquals(seen, firstSeen(poll));

        poll.tick();

        assertEquals(501, firstSeen(poll).size());
    }

    @Test
    public void tableThatThrowsFromTheReadsLeavesThePermitsAndTheNextTickWorks() throws Exception {
        SuspendMessageStore store = databaseStore(STORE, LONG_GRACE_MILLIS);
        store.suspend(parked(KEY), 1);
        ParkedEntry entry = store.entries.get(KEY);
        long id = table.seed(STORE, KEY, JSON, BODY);
        table.throwInReadOpen(1, new IllegalStateException());
        table.throwInReadContent(1, new IllegalStateException("content read broke"));

        poll.tick();

        assertEquals(1, logLines.count("Suspend store poll failed, java.lang.IllegalStateException"));
        assertEquals(10, permits(store));
        assertEquals(State.READY, entry.state());

        poll.tick();

        assertEquals(1, logLines.count("Suspend store poll failed, content read broke"));
        assertEquals(10, permits(store));
        assertEquals(State.READY, entry.state());
        assertTrue(table.holds(id));

        poll.tick();

        assertFalse(table.holds(id));
        assertEquals(1, environment.injected.size());
        assertSame(entry.context(), environment.injected.get(0));
        assertEquals(10, permits(store));
    }

    @Test
    public void deleteNotDoneAtTheDeadlineIsUnknownAndLeavesTheQueue() throws Exception {
        SuspendMessageStore store = databaseStore(STORE, LONG_GRACE_MILLIS);
        store.suspend(parked(KEY), 1);
        ParkedEntry entry = store.entries.get(KEY);
        long id = table.seed(STORE, KEY, JSON, BODY);
        // The clock of the poll goes forward at each read, so the deadline has passed when the poll waits.
        CallbackPoll late = new CallbackPoll(table, idle, forwards());

        late.tick();

        String line = String.format(WAIT_PASSED_LINE, KEY);
        assertEquals(1, logLines.count(line));
        assertEquals(Level.WARNING, logLines.record(line).getLevel());
        assertEquals(0, idle.queue.size());
        assertEquals(State.READY, entry.state());
        assertEquals(10, permits(store));
        assertTrue(table.holds(id));
    }

    @Test
    public void tickInterruptedInTheWaitLeavesNoTicketInTheQueue() throws Exception {
        SuspendMessageStore store = databaseStore(STORE, LONG_GRACE_MILLIS);
        store.suspend(parked(KEY), 1);
        store.suspend(parked("k2"), 1);
        table.seed(STORE, KEY, JSON, BODY);
        table.seed(STORE, "k2", JSON, BODY);
        CallbackPoll waiting = new CallbackPoll(table, idle, clock::get);
        Thread tick = start(waiting::tick);
        awaitTrue("the deletes were not handed to the writer", () -> idle.queue.size() == 2);

        tick.interrupt();
        join(tick);

        assertEquals(0, idle.queue.size());
        assertEquals(State.READY, store.entries.get(KEY).state());
        assertEquals(State.READY, store.entries.get("k2").state());
        assertEquals(10, permits(store));
        assertFalse(logLines.containsText("poll failed"));
        assertFalse(logLines.containsText("does not know the outcome"));
    }

    private static int permits(SuspendMessageStore store) {
        return store.dispatcher.permits.availablePermits();
    }

    @SuppressWarnings("unchecked")
    private static Map<Long, Long> firstSeen(CallbackPoll poll) throws Exception {
        Field field = CallbackPoll.class.getDeclaredField("firstSeen");
        field.setAccessible(true);
        return (Map<Long, Long>) field.get(poll);
    }

    private static LongSupplier backwards() {
        final AtomicLong now = new AtomicLong(0);
        return () -> now.addAndGet(-TimeUnit.SECONDS.toNanos(20));
    }

    private static LongSupplier forwards() {
        final AtomicLong now = new AtomicLong(0);
        return () -> now.addAndGet(TimeUnit.SECONDS.toNanos(20));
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

    private static void awaitTrue(String message, BooleanSupplier condition) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (!condition.getAsBoolean()) {
            if (System.nanoTime() > deadline) {
                fail(message);
            }
            Thread.sleep(1);
        }
    }

    private static String payloadOf(MessageContext context) {
        return new String(JsonUtil.jsonPayloadToByteArray(
                ((Axis2MessageContext) context).getAxis2MessageContext()), StandardCharsets.UTF_8);
    }

    private MessageContext parked(String key) throws Exception {
        MessageContext context = Contexts.parked(key, transport);
        context.getConfiguration().addSequence("PendingTimeoutSeq", recording("TIMEOUT"));
        context.getConfiguration().addSequence("PendingDestroySeq", recording("DESTROY"));
        return context;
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

    private SuspendMessageStore localStore(String name) {
        return store(name, SuspendConstants.REGISTRY_NONE, LONG_GRACE_MILLIS);
    }

    private SuspendMessageStore databaseStore(String name, long graceMillis) {
        return store(name, SuspendConstants.REGISTRY_DATABASE, graceMillis);
    }

    private SuspendMessageStore store(String name, String registryMode, long graceMillis) {
        Map<String, Object> parameters = new HashMap<>();
        parameters.put(SuspendConstants.PARAM_CORRELATION_PROPERTY, Contexts.CORRELATION_PROPERTY);
        parameters.put(SuspendConstants.PARAM_TIMEOUT, "60000");
        parameters.put(SuspendConstants.PARAM_ON_TIMEOUT, "PendingTimeoutSeq");
        parameters.put(SuspendConstants.PARAM_ON_NOT_FOUND, "CallbackOrphanSeq");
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

        private static final Class<?>[] SOURCES = {CallbackPoll.class, SuspendMessageStore.class,
                SuspendServices.class, EntryJob.class, ResumeJob.class, OrphanJob.class, OutcomeRunner.class};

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
