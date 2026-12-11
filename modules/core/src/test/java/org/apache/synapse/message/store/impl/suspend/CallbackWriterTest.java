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

import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.logging.Handler;
import java.util.logging.LogRecord;
import java.util.logging.Logger;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

public class CallbackWriterTest {

    private static final long WAIT = 5000;
    private static final long MISSING_ID = 1000000;

    private RecordingTable table;
    private CallbackWriter writer;
    private ExecutorService callers;
    private LogLines logs;
    private CompletableFuture<Integer> held;

    @Before
    public void setUp() {
        table = new RecordingTable();
        writer = new CallbackWriter(table);
        logs = LogLines.attach();
        callers = Executors.newCachedThreadPool();
        writer.start();
    }

    @After
    public void tearDown() {
        writer.stop();
        callers.shutdownNow();
        logs.detach();
    }

    @Test
    public void ticketsThatWaitTogetherAreWrittenInOneTransaction() throws Exception {
        RecordingTable.Gate gate = holdWriter();
        List<Future<Throwable>> inserts = new ArrayList<>();
        for (int i = 1; i <= 5; i++) {
            insertQueued(record("k" + i), inserts);
        }
        gate.release();

        for (Future<Throwable> insert : inserts) {
            assertNull(insert.get(5, TimeUnit.SECONDS));
        }
        assertEquals(0, count(held));
        assertEquals(Collections.singletonList("insertAll [k1, k2, k3, k4, k5]"), callsStartingWith("insertAll"));
        assertEquals(2, table.transactions());
        assertEquals(2, table.commits());
        assertEquals(Arrays.asList("k1", "k2", "k3", "k4", "k5"), table.keys());
    }

    @Test
    public void moreThanWriterBatchTicketsMakeMoreThanOneTransaction() throws Exception {
        RecordingTable.Gate gate = holdWriter();
        List<CompletableFuture<Integer>> deletes = new ArrayList<>();
        for (int i = 0; i < 2 * SuspendConstants.WRITER_BATCH; i++) {
            deletes.add(writer.delete(2000000 + i));
        }
        gate.release();

        for (CompletableFuture<Integer> delete : deletes) {
            assertEquals(0, count(delete));
        }
        List<String> batches = callsStartingWith("deleteAll");
        assertEquals(2, batches.size());
        for (String batch : batches) {
            assertEquals(SuspendConstants.WRITER_BATCH, batch.split(", ").length);
        }
        assertEquals(3, table.transactions());
    }

    @Test
    public void aFailingStatementRollsBackAndEachTicketRunsAloneOnlyTheFailingOneGetsTheError() throws Exception {
        table.failInsertOfKey("k2");
        RecordingTable.Gate gate = holdWriter();
        List<Future<Throwable>> inserts = new ArrayList<>();
        for (int i = 1; i <= 3; i++) {
            insertQueued(record("k" + i), inserts);
        }
        gate.release();

        assertNull(inserts.get(0).get(5, TimeUnit.SECONDS));
        assertEquals("insert of key k2 failed", inserts.get(1).get(5, TimeUnit.SECONDS).getMessage());
        assertNull(inserts.get(2).get(5, TimeUnit.SECONDS));
        assertEquals(Arrays.asList("insertAll [k1, k2, k3]", "insertAll [k1]", "insertAll [k2]", "insertAll [k3]"),
                callsStartingWith("insertAll"));
        assertEquals(Arrays.asList("k1", "k3"), table.keys());
        logs.await(String.format(SuspendConstants.LOG_WRITER_RERUN, 3, "insert of key k2 failed"), 1);
        assertEquals(0, logs.countText("could not write"));
    }

    @Test
    public void aTicketAloneWithAFailingStatementGetsTheErrorAndIsNotRunAgain() throws Exception {
        table.failInsertOfKey("bad1");
        table.failInsertOfKey("bad2");
        try {
            writer.insert(record("bad1"), WAIT);
            fail("the insert of bad1 fails");
        } catch (SuspendRegistryException e) {
            assertEquals("insert of key bad1 failed", e.getMessage());
        }
        assertEquals(Collections.singletonList("insertAll [bad1]"), callsStartingWith("insertAll"));
        assertEquals(0, logs.countText("could not write"));

        table.failRollback(table.rollbacks() + 1);
        try {
            writer.insert(record("bad2"), WAIT);
            fail("the insert of bad2 fails");
        } catch (SuspendRegistryException e) {
            assertEquals("insert of key bad2 failed", e.getMessage());
        }
        logs.await(String.format(SuspendConstants.LOG_WRITER_FAILED, 1, "insert of key bad2 failed"), 1);
        assertEquals(Arrays.asList("insertAll [bad1]", "insertAll [bad2]"), callsStartingWith("insertAll"));
        assertEquals(0, table.commitCalls());
        assertEquals(0, logs.countText("running each alone"));
    }

    @Test
    public void aFailingDeleteInASharedTransactionTakesTheSamePathAndEveryOtherDeleteKeepsItsExactCount()
            throws Exception {
        long a = table.seed("store1", "a");
        long b = table.seed("store1", "b");
        long c = table.seed("store1", "c");
        long missing = 3000000;
        table.failDeleteOf(b);
        RecordingTable.Gate gate = holdWriter();
        CompletableFuture<Integer> deleteA = writer.delete(a);
        CompletableFuture<Integer> deleteB = writer.delete(b);
        CompletableFuture<Integer> deleteC = writer.delete(c);
        CompletableFuture<Integer> deleteMissing = writer.delete(missing);
        gate.release();

        assertEquals(1, count(deleteA));
        assertEquals("delete of id " + b + " failed", failure(deleteB).getMessage());
        assertEquals(1, count(deleteC));
        assertEquals(0, count(deleteMissing));
        assertEquals(Collections.singletonList("deleteAll " + Arrays.asList(a, b, c, missing)),
                callsStartingWith("deleteAll"));
        assertEquals(Arrays.asList("delete " + MISSING_ID, "delete " + a, "delete " + b, "delete " + c,
                "delete " + missing), callsStartingWith("delete "));
        logs.await(String.format(SuspendConstants.LOG_WRITER_RERUN, 4, "delete of id " + b + " failed"), 1);
        assertFalse(table.holds(a));
        assertTrue(table.holds(b));
        assertFalse(table.holds(c));
    }

    @Test
    public void aFailingDeleteOneByOneInASharedTransactionTakesTheSamePath() throws Exception {
        turnBatchFormOff();
        long a = table.seed("store1", "a");
        long b = table.seed("store1", "b");
        long c = table.seed("store1", "c");
        table.failDeleteOf(b);
        int before = callsStartingWith("delete ").size();
        RecordingTable.Gate gate = holdWriter();
        CompletableFuture<Integer> deleteA = writer.delete(a);
        CompletableFuture<Integer> deleteB = writer.delete(b);
        CompletableFuture<Integer> deleteC = writer.delete(c);
        gate.release();

        assertEquals(1, count(deleteA));
        assertEquals("delete of id " + b + " failed", failure(deleteB).getMessage());
        assertEquals(1, count(deleteC));
        List<String> deletes = callsStartingWith("delete ");
        assertEquals(Arrays.asList("delete " + MISSING_ID, "delete " + a, "delete " + b, "delete " + a,
                "delete " + b, "delete " + c), deletes.subList(before, deletes.size()));
        logs.await(String.format(SuspendConstants.LOG_WRITER_RERUN, 3, "delete of id " + b + " failed"), 1);
        assertEquals(1, callsStartingWith("deleteAll").size());
    }

    @Test
    public void aFailingBeginFailsEveryTicketAndTheNextTransactionWaitsForThePause() throws Exception {
        table.failBegin(2);
        RecordingTable.Gate gate = holdWriter();
        List<CompletableFuture<Integer>> deletes = new ArrayList<>();
        for (int i = 1; i <= 3; i++) {
            deletes.add(writer.delete(10000000 + i));
        }
        gate.release();

        for (CompletableFuture<Integer> delete : deletes) {
            assertEquals("begin 2 failed", failure(delete).getMessage());
        }
        logs.await(String.format(SuspendConstants.LOG_WRITER_FAILED, 3, "begin 2 failed"), 1);
        assertEquals(0, count(writer.delete(10000004)));
        assertPausedBetweenBegins(1, 2);
    }

    @Test
    public void aTicketAloneWithAFailingBeginFailsWritesTheLineWithOneAndPauses() throws Exception {
        table.failBegin(1);
        assertEquals("begin 1 failed", failure(writer.delete(10000001)).getMessage());
        logs.await(String.format(SuspendConstants.LOG_WRITER_FAILED, 1, "begin 1 failed"), 1);
        assertEquals(0, count(writer.delete(10000002)));
        assertPausedBetweenBegins(0, 1);
    }

    @Test
    public void aRerunWhoseThirdBeginFailsFailsThatTicketAndEveryTicketAfterIt() throws Exception {
        table.failInsertOfKey("k2");
        table.failBegin(5);
        RecordingTable.Gate gate = holdWriter();
        List<Future<Throwable>> inserts = new ArrayList<>();
        for (int i = 1; i <= 5; i++) {
            insertQueued(record("k" + i), inserts);
        }
        gate.release();

        assertNull(inserts.get(0).get(5, TimeUnit.SECONDS));
        assertEquals("insert of key k2 failed", inserts.get(1).get(5, TimeUnit.SECONDS).getMessage());
        for (int i = 2; i < 5; i++) {
            assertEquals("begin 5 failed", inserts.get(i).get(5, TimeUnit.SECONDS).getMessage());
        }
        logs.await(String.format(SuspendConstants.LOG_WRITER_RERUN, 5, "insert of key k2 failed"), 1);
        logs.await(String.format(SuspendConstants.LOG_WRITER_FAILED, 3, "begin 5 failed"), 1);
        assertEquals(Arrays.asList("insertAll [k1, k2, k3, k4, k5]", "insertAll [k1]", "insertAll [k2]"),
                callsStartingWith("insertAll"));
        assertEquals(Collections.singletonList("k1"), table.keys());
        assertEquals(0, count(writer.delete(10000001)));
        assertPausedBetweenBegins(4, 5);
    }

    @Test
    public void aFailingCommitFailsEveryTicketAndRunsNothingAgain() throws Exception {
        table.failCommit(2);
        RecordingTable.Gate gate = holdWriter();
        List<Future<Throwable>> inserts = new ArrayList<>();
        for (int i = 1; i <= 3; i++) {
            insertQueued(record("k" + i), inserts);
        }
        gate.release();

        for (Future<Throwable> insert : inserts) {
            assertEquals("commit 2 failed", insert.get(5, TimeUnit.SECONDS).getMessage());
        }
        logs.await(String.format(SuspendConstants.LOG_WRITER_FAILED, 3, "commit 2 failed"), 1);
        assertEquals(Collections.singletonList("insertAll [k1, k2, k3]"), callsStartingWith("insertAll"));
        assertEquals(2, table.commitCalls());
        assertTrue(table.keys().isEmpty());
        assertEquals(0, logs.countText("running each alone"));
    }

    @Test
    public void aTicketAloneWithAFailingCommitFailsWritesTheLineWithOneAndTheNextBeginsANewTransaction()
            throws Exception {
        table.failCommit(1);
        try {
            writer.insert(record("k1"), WAIT);
            fail("the commit of k1 fails");
        } catch (SuspendRegistryException e) {
            assertEquals("commit 1 failed", e.getMessage());
        }
        logs.await(String.format(SuspendConstants.LOG_WRITER_FAILED, 1, "commit 1 failed"), 1);
        assertEquals(Collections.singletonList("insertAll [k1]"), callsStartingWith("insertAll"));
        assertTrue(table.keys().isEmpty());

        writer.insert(record("k2"), WAIT);
        assertEquals(2, table.transactions());
        assertEquals(Collections.singletonList("k2"), table.keys());
        assertEquals(0, logs.countText("running each alone"));
    }

    @Test
    public void aDeleteTicketAloneWithAFailingCommitGetsTheErrorOfTheCommitAndTheDeleteIsSentOnce()
            throws Exception {
        long a = table.seed("store1", "a");
        table.failCommit(1);

        assertEquals("commit 1 failed", failure(writer.delete(a)).getMessage());
        logs.await(String.format(SuspendConstants.LOG_WRITER_FAILED, 1, "commit 1 failed"), 1);
        assertEquals(Collections.singletonList("delete " + a), callsStartingWith("delete "));
        assertTrue(callsStartingWith("deleteAll").isEmpty());
        assertEquals(1, table.commitCalls());
        assertTrue(table.holds(a));
        assertEquals(0, logs.countText("running each alone"));
    }

    @Test
    public void twoDeleteTicketsOfOneTransactionWithAFailingCommitBothFailAfterOneDeleteAllCall() throws Exception {
        long a = table.seed("store1", "a");
        long b = table.seed("store1", "b");
        table.failCommit(2);
        RecordingTable.Gate gate = holdWriter();
        CompletableFuture<Integer> deleteA = writer.delete(a);
        CompletableFuture<Integer> deleteB = writer.delete(b);
        gate.release();

        assertEquals("commit 2 failed", failure(deleteA).getMessage());
        assertEquals("commit 2 failed", failure(deleteB).getMessage());
        logs.await(String.format(SuspendConstants.LOG_WRITER_FAILED, 2, "commit 2 failed"), 1);
        assertEquals(0, count(held));
        assertEquals(Collections.singletonList("deleteAll " + Arrays.asList(a, b)), callsStartingWith("deleteAll"));
        assertEquals(Collections.singletonList("delete " + MISSING_ID), callsStartingWith("delete "));
        assertEquals(2, table.commitCalls());
        assertTrue(table.holds(a));
        assertTrue(table.holds(b));
        assertEquals(0, logs.countText("running each alone"));
    }

    @Test
    public void aRollbackThatFailsAfterOneDeleteSucceededFailsEveryTicketAndRunsNothingAgain() throws Exception {
        turnBatchFormOff();
        long a = table.seed("store1", "a");
        long b = table.seed("store1", "b");
        table.failDeleteOf(b);
        table.failRollback(table.rollbacks() + 1);
        RecordingTable.Gate gate = holdWriter();
        CompletableFuture<Integer> deleteA = writer.delete(a);
        CompletableFuture<Integer> deleteB = writer.delete(b);
        gate.release();

        assertEquals("delete of id " + b + " failed", failure(deleteA).getMessage());
        assertEquals("delete of id " + b + " failed", failure(deleteB).getMessage());
        logs.await(String.format(SuspendConstants.LOG_WRITER_FAILED, 2, "delete of id " + b + " failed"), 1);
        assertEquals(1, Collections.frequency(table.calls(), "delete " + a));
        assertEquals(1, Collections.frequency(table.calls(), "delete " + b));
        assertTrue(table.holds(a));
        assertTrue(table.holds(b));
        assertEquals(1, logs.countText("running each alone"));
    }

    @Test
    public void aRollbackThatFailsAfterABatchOfDeletesFailsEveryTicketAndRunsNothingAgain() throws Exception {
        long a = table.seed("store1", "a");
        long b = table.seed("store1", "b");
        table.failDeleteOf(b);
        table.failRollback(1);
        RecordingTable.Gate gate = holdWriter();
        CompletableFuture<Integer> deleteA = writer.delete(a);
        CompletableFuture<Integer> deleteB = writer.delete(b);
        gate.release();

        assertEquals("delete of id " + b + " failed", failure(deleteA).getMessage());
        assertEquals("delete of id " + b + " failed", failure(deleteB).getMessage());
        logs.await(String.format(SuspendConstants.LOG_WRITER_FAILED, 2, "delete of id " + b + " failed"), 1);
        assertEquals(Collections.singletonList("deleteAll " + Arrays.asList(a, b)), callsStartingWith("deleteAll"));
        assertEquals(Collections.singletonList("delete " + MISSING_ID), callsStartingWith("delete "));
        assertTrue(table.holds(a));
        assertEquals(0, logs.countText("running each alone"));
    }

    @Test
    public void aTicketCancelledBeforeItWasTakenIsNotWrittenAndLeavesTheQueue() throws Exception {
        long a = table.seed("store1", "a");
        RecordingTable.Gate gate = holdWriter();
        CompletableFuture<Integer> delete = writer.delete(a);
        assertEquals(1, writer.queue.size());
        assertTrue(delete.cancel(false));
        assertEquals(0, writer.queue.size());
        gate.release();

        assertEquals(0, count(held));
        assertEquals(0, count(writer.delete(MISSING_ID + 1)));
        assertTrue(table.holds(a));
        assertFalse(table.calls().contains("delete " + a));
        assertTrue(callsStartingWith("deleteAll").isEmpty());
    }

    @Test
    public void callersThatGiveUpOneAfterTheOtherOnAWriterBlockedInBeginLeaveTheQueueEmpty() throws Exception {
        RecordingTable.Gate gate = holdWriter();
        for (int i = 1; i <= 3; i++) {
            try {
                writer.insert(record("k" + i), 100);
                fail("the wait of k" + i + " passes");
            } catch (SuspendRegistryException e) {
                assertEquals(String.format(SuspendConstants.MSG_WRITE_WAIT_PASSED, 100), e.getMessage());
            }
            assertEquals(0, writer.queue.size());
        }
        gate.release();

        assertEquals(0, count(held));
        assertEquals(0, count(writer.delete(MISSING_ID + 1)));
        assertTrue(callsStartingWith("insertAll").isEmpty());
        assertTrue(table.keys().isEmpty());
    }

    @Test
    public void aTransactionEndsAtBatchBytesAndEightInsertsOfEightMiBFillOne() throws Exception {
        String eightMiB = text(8 * 1024 * 1024);
        RecordingTable.Gate gate = holdWriter();
        List<Future<Throwable>> inserts = new ArrayList<>();
        for (int i = 1; i <= 9; i++) {
            insertQueued(record("big" + i, eightMiB, headers()), inserts);
        }
        gate.release();

        for (Future<Throwable> insert : inserts) {
            assertNull(insert.get(5, TimeUnit.SECONDS));
        }
        assertEquals(Arrays.asList("insertAll [big1, big2, big3, big4, big5, big6, big7, big8]", "insertAll [big9]"),
                callsStartingWith("insertAll"));
    }

    @Test
    public void aRecordWithASmallPayloadAndLargeHeadersCountsWithItsHeaders() throws Exception {
        String eightMiB = text(8 * 1024 * 1024);
        Map<String, String> large = headers();
        large.put("X-Large", eightMiB);
        RecordingTable.Gate gate = holdWriter();
        List<Future<Throwable>> inserts = new ArrayList<>();
        for (int i = 1; i <= 7; i++) {
            insertQueued(record("big" + i, eightMiB, headers()), inserts);
        }
        insertQueued(record("headers", "{}", large), inserts);
        gate.release();

        for (Future<Throwable> insert : inserts) {
            assertNull(insert.get(5, TimeUnit.SECONDS));
        }
        assertEquals(Arrays.asList("insertAll [big1, big2, big3, big4, big5, big6, big7]", "insertAll [headers]"),
                callsStartingWith("insertAll"));
    }

    @Test
    public void anInsertAfterStopFailsAtOnce() throws Exception {
        writer.stop();
        long start = System.nanoTime();
        try {
            writer.insert(record("k1"), WAIT);
            fail("an insert after stop fails");
        } catch (SuspendRegistryException e) {
            assertEquals(SuspendConstants.MSG_WRITER_STOPPED, e.getMessage());
        }
        assertTrue(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start) < 1000);
        assertEquals(SuspendConstants.MSG_WRITER_STOPPED, failure(writer.delete(1)).getMessage());
        assertTrue(table.calls().isEmpty());
    }

    @Test
    public void aTicketCancelledAfterItWasTakenIsWritten() throws Exception {
        RecordingTable.Gate gate = table.blockAt("begin");
        AtomicReference<Throwable> error = new AtomicReference<>();
        Thread caller = new Thread(() -> {
            try {
                writer.insert(record("k1"), WAIT);
            } catch (SuspendRegistryException e) {
                error.set(e);
            }
        });
        caller.start();
        // The caller gives up only after the writer has taken the ticket and waits in begin.
        assertTrue(gate.awaitArrival());
        caller.interrupt();
        caller.join(5000);
        assertFalse(caller.isAlive());
        assertEquals(String.format(SuspendConstants.MSG_WRITE_WAIT_PASSED, WAIT), error.get().getMessage());
        gate.release();

        assertEquals(0, count(writer.delete(MISSING_ID)));
        assertEquals(Collections.singletonList("k1"), table.keys());
    }

    @Test
    public void aTicketAddedAfterStopEmptiedTheQueueFailsAtOnce() throws Exception {
        AtomicBoolean stoppedInHook = new AtomicBoolean();
        writer.stepHook = step -> {
            if (CallbackWriter.BEFORE_QUEUE.equals(step) && stoppedInHook.compareAndSet(false, true)) {
                writer.stop();
            }
        };
        long start = System.nanoTime();
        try {
            writer.insert(record("k1"), WAIT);
            fail("an insert that stop overtook fails");
        } catch (SuspendRegistryException e) {
            assertEquals(SuspendConstants.MSG_WRITER_STOPPED, e.getMessage());
        }
        assertTrue(stoppedInHook.get());
        assertTrue(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start) < 1000);
        assertEquals(0, writer.queue.size());

        CallbackWriter second = new CallbackWriter(table);
        second.start();
        AtomicBoolean secondStopped = new AtomicBoolean();
        second.stepHook = step -> {
            if (CallbackWriter.BEFORE_QUEUE.equals(step) && secondStopped.compareAndSet(false, true)) {
                second.stop();
            }
        };
        CompletableFuture<Integer> delete = second.delete(MISSING_ID);
        assertTrue(secondStopped.get());
        assertTrue(delete.isCompletedExceptionally());
        assertEquals(SuspendConstants.MSG_WRITER_STOPPED, failure(delete).getMessage());
        assertEquals(0, second.queue.size());
        assertTrue(table.calls().isEmpty());
    }

    @Test
    public void aTicketAddedBeforeStopEmptiedTheQueueFailsOnceThroughStop() throws Exception {
        RecordingTable.Gate gate = holdWriter();
        AtomicBoolean stoppedInHook = new AtomicBoolean();
        writer.stepHook = step -> {
            if (CallbackWriter.AFTER_QUEUE.equals(step) && stoppedInHook.compareAndSet(false, true)) {
                writer.stop();
            }
        };
        long start = System.nanoTime();
        try {
            writer.insert(record("k1"), WAIT);
            fail("an insert that stop drained fails");
        } catch (SuspendRegistryException e) {
            assertEquals(SuspendConstants.MSG_WRITER_STOPPED, e.getMessage());
        }
        assertTrue(stoppedInHook.get());
        assertTrue(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start) < 1000);
        assertEquals(0, writer.queue.size());
        assertEquals("interrupted at begin", failure(held).getMessage());
        gate.release();
        assertTrue(table.keys().isEmpty());
    }

    @Test
    public void insertThrowsWithTheWriteWaitMessageWhenTheWaitPasses() throws Exception {
        RecordingTable.Gate gate = holdWriter();
        long start = System.nanoTime();
        try {
            writer.insert(record("k1"), 200);
            fail("the wait of k1 passes");
        } catch (SuspendRegistryException e) {
            assertEquals(String.format(SuspendConstants.MSG_WRITE_WAIT_PASSED, 200), e.getMessage());
        }
        assertTrue(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start) >= 200);
        assertEquals(0, writer.queue.size());
        gate.release();

        assertEquals(0, count(held));
        assertEquals(0, count(writer.delete(MISSING_ID + 1)));
        assertTrue(table.keys().isEmpty());
    }

    @Test
    public void stopFailsTheTicketsThatWait() throws Exception {
        RecordingTable.Gate gate = holdWriter();
        CompletableFuture<Integer> first = writer.delete(MISSING_ID + 1);
        CompletableFuture<Integer> second = writer.delete(MISSING_ID + 2);
        List<Future<Throwable>> inserts = new ArrayList<>();
        insertQueued(record("k1"), inserts);

        writer.stop();

        assertEquals(SuspendConstants.MSG_WRITER_STOPPED, failure(first).getMessage());
        assertEquals(SuspendConstants.MSG_WRITER_STOPPED, failure(second).getMessage());
        assertEquals(SuspendConstants.MSG_WRITER_STOPPED, inserts.get(0).get(5, TimeUnit.SECONDS).getMessage());
        assertEquals(0, writer.queue.size());
        assertEquals("interrupted at begin", failure(held).getMessage());
        gate.release();
    }

    @Test
    public void aCallerInterruptedWhileItWaitsLeavesNoTicketInTheQueue() throws Exception {
        RecordingTable.Gate gate = holdWriter();
        AtomicReference<Throwable> error = new AtomicReference<>();
        AtomicBoolean stillInterrupted = new AtomicBoolean();
        Thread caller = new Thread(() -> {
            try {
                writer.insert(record("k1"), WAIT);
            } catch (SuspendRegistryException e) {
                error.set(e);
                stillInterrupted.set(Thread.currentThread().isInterrupted());
            }
        });
        caller.start();
        awaitQueued(1);
        caller.interrupt();
        caller.join(5000);

        assertEquals(String.format(SuspendConstants.MSG_WRITE_WAIT_PASSED, WAIT), error.get().getMessage());
        assertTrue(stillInterrupted.get());
        assertEquals(0, writer.queue.size());
        gate.release();
        assertEquals(0, count(held));
        assertEquals(0, count(writer.delete(MISSING_ID + 1)));
        assertTrue(table.keys().isEmpty());
    }

    @Test
    public void severalDeleteTicketsOfOneTransactionGoAsOneDeleteAllInAscendingOrderOfId() throws Exception {
        long a = table.seed("store1", "a");
        long b = table.seed("store1", "b");
        long c = table.seed("store1", "c");
        long missing = 4000000;
        RecordingTable.Gate gate = holdWriter();
        CompletableFuture<Integer> deleteMissing = writer.delete(missing);
        CompletableFuture<Integer> deleteC = writer.delete(c);
        CompletableFuture<Integer> deleteA = writer.delete(a);
        CompletableFuture<Integer> deleteB = writer.delete(b);
        gate.release();

        assertEquals(0, count(deleteMissing));
        assertEquals(1, count(deleteC));
        assertEquals(1, count(deleteA));
        assertEquals(1, count(deleteB));
        assertEquals(Collections.singletonList("deleteAll " + Arrays.asList(a, b, c, missing)),
                callsStartingWith("deleteAll"));
        assertEquals(Collections.singletonList("delete " + MISSING_ID), callsStartingWith("delete "));
    }

    @Test
    public void oneDeleteTicketInATransactionGoesThroughDelete() throws Exception {
        long a = table.seed("store1", "a");
        RecordingTable.Gate gate = holdWriter();
        List<Future<Throwable>> inserts = new ArrayList<>();
        insertQueued(record("k1"), inserts);
        CompletableFuture<Integer> deleteA = writer.delete(a);
        insertQueued(record("k2"), inserts);
        gate.release();

        assertNull(inserts.get(0).get(5, TimeUnit.SECONDS));
        assertNull(inserts.get(1).get(5, TimeUnit.SECONDS));
        assertEquals(1, count(deleteA));
        assertEquals(Collections.singletonList("insertAll [k1, k2]"), callsStartingWith("insertAll"));
        assertEquals(Arrays.asList("delete " + MISSING_ID, "delete " + a), callsStartingWith("delete "));
        assertTrue(callsStartingWith("deleteAll").isEmpty());
    }

    @Test
    public void aBatchWithACountThatIsNotExactRollsBackAndEveryTicketRunsAloneWithDelete() throws Exception {
        long a = table.seed("store1", "a");
        long c = table.seed("store1", "c");
        long missing = 5000000;
        table.answerNextDeleteAll(new int[] {0, 2, 1});
        RecordingTable.Gate gate = holdWriter();
        CompletableFuture<Integer> deleteA = writer.delete(a);
        CompletableFuture<Integer> deleteMissing = writer.delete(missing);
        CompletableFuture<Integer> deleteC = writer.delete(c);
        gate.release();

        assertEquals(1, count(deleteA));
        assertEquals(1, count(deleteC));
        assertEquals(0, count(deleteMissing));
        String off = String.format(SuspendConstants.LOG_WRITER_BATCH_OFF, 2);
        logs.await(off, 1);
        logs.await(String.format(SuspendConstants.LOG_WRITER_RERUN, 3, off), 1);
        assertEquals(Collections.singletonList("deleteAll " + Arrays.asList(a, c, missing)),
                callsStartingWith("deleteAll"));
        assertEquals(Arrays.asList("delete " + MISSING_ID, "delete " + a, "delete " + c, "delete " + missing),
                callsStartingWith("delete "));
        assertFalse(table.holds(a));
        assertFalse(table.holds(c));
    }

    @Test
    public void aBatchWithACountThatIsNotExactAndARollbackThatFailsFailsEveryTicketAndRunsNothingAgain()
            throws Exception {
        long a = table.seed("store1", "a");
        long c = table.seed("store1", "c");
        table.answerNextDeleteAll(new int[] {1, 7});
        table.failRollback(1);
        RecordingTable.Gate gate = holdWriter();
        CompletableFuture<Integer> deleteA = writer.delete(a);
        CompletableFuture<Integer> deleteC = writer.delete(c);
        gate.release();

        String off = String.format(SuspendConstants.LOG_WRITER_BATCH_OFF, 7);
        assertEquals(off, failure(deleteA).getMessage());
        assertEquals(off, failure(deleteC).getMessage());
        logs.await(String.format(SuspendConstants.LOG_WRITER_FAILED, 2, off), 1);
        assertEquals(1, logs.count(off));
        assertEquals(Collections.singletonList("deleteAll " + Arrays.asList(a, c)), callsStartingWith("deleteAll"));
        assertEquals(Collections.singletonList("delete " + MISSING_ID), callsStartingWith("delete "));
        assertTrue(table.holds(a));
        assertTrue(table.holds(c));
        assertEquals(0, logs.countText("running each alone"));
    }

    @Test
    public void afterABatchWithACountThatIsNotExactTheNextTransactionMakesNoDeleteAllCall() throws Exception {
        turnBatchFormOff();
        long a = table.seed("store1", "a");
        long b = table.seed("store1", "b");
        int before = callsStartingWith("delete ").size();
        RecordingTable.Gate gate = holdWriter();
        CompletableFuture<Integer> deleteA = writer.delete(a);
        CompletableFuture<Integer> deleteB = writer.delete(b);
        gate.release();

        assertEquals(1, count(deleteA));
        assertEquals(1, count(deleteB));
        assertEquals(1, callsStartingWith("deleteAll").size());
        List<String> deletes = callsStartingWith("delete ");
        assertEquals(Arrays.asList("delete " + MISSING_ID, "delete " + a, "delete " + b),
                deletes.subList(before, deletes.size()));
        assertEquals(1, logs.count(String.format(SuspendConstants.LOG_WRITER_BATCH_OFF, 3)));
    }

    @Test
    public void aBatchWithAnArrayOfTheWrongLengthTakesThePathOfACountThatIsNotExact() throws Exception {
        long a = table.seed("store1", "a");
        long c = table.seed("store1", "c");
        table.answerNextDeleteAll(new int[] {1});
        RecordingTable.Gate gate = holdWriter();
        CompletableFuture<Integer> deleteA = writer.delete(a);
        CompletableFuture<Integer> deleteC = writer.delete(c);
        gate.release();

        assertEquals(1, count(deleteA));
        assertEquals(1, count(deleteC));
        String off = String.format(SuspendConstants.LOG_WRITER_BATCH_OFF, 1);
        logs.await(off, 1);
        logs.await(String.format(SuspendConstants.LOG_WRITER_RERUN, 2, off), 1);
        assertEquals(Arrays.asList("delete " + MISSING_ID, "delete " + a, "delete " + c),
                callsStartingWith("delete "));
    }

    @Test
    public void aDeleteAllThatThrowsTakesThePathOfAFailingStatementAndTheBatchFormStaysOn() throws Exception {
        long a = table.seed("store1", "a");
        long c = table.seed("store1", "c");
        table.failNextDeleteAll();
        RecordingTable.Gate gate = holdWriter();
        CompletableFuture<Integer> deleteA = writer.delete(a);
        CompletableFuture<Integer> deleteC = writer.delete(c);
        gate.release();

        assertEquals(1, count(deleteA));
        assertEquals(1, count(deleteC));
        logs.await(String.format(SuspendConstants.LOG_WRITER_RERUN, 2, "batch of deletes failed"), 1);
        assertEquals(Arrays.asList("delete " + MISSING_ID, "delete " + a, "delete " + c),
                callsStartingWith("delete "));

        long e = table.seed("store1", "e");
        long f = table.seed("store1", "f");
        gate = holdWriter();
        CompletableFuture<Integer> deleteE = writer.delete(e);
        CompletableFuture<Integer> deleteF = writer.delete(f);
        gate.release();

        assertEquals(1, count(deleteE));
        assertEquals(1, count(deleteF));
        assertEquals(Arrays.asList("deleteAll " + Arrays.asList(a, c), "deleteAll " + Arrays.asList(e, f)),
                callsStartingWith("deleteAll"));
        assertEquals(0, logs.countText("deletes run one by one from now on"));
    }

    @Test
    public void twoDeleteTicketsOfTheSameIdInOneBatchGetWhatTheTableGaveAndThen0() throws Exception {
        long a = table.seed("store1", "a");
        RecordingTable.Gate gate = holdWriter();
        CompletableFuture<Integer> first = writer.delete(a);
        CompletableFuture<Integer> second = writer.delete(a);
        gate.release();

        assertEquals(1, count(first));
        assertEquals(0, count(second));
        assertEquals(Collections.singletonList("deleteAll " + Arrays.asList(a, a)), callsStartingWith("deleteAll"));
    }

    @Test
    public void anUncheckedExceptionFromAStatementFailsEveryTicketOfTheRoundAndTheNextTicketIsWritten()
            throws Exception {
        IllegalStateException unchecked = new IllegalStateException("driver broke");
        table.throwInInsertOfKey("k2", unchecked);
        RecordingTable.Gate gate = holdWriter();
        List<Future<Throwable>> inserts = new ArrayList<>();
        for (int i = 1; i <= 3; i++) {
            insertQueued(record("k" + i), inserts);
        }
        gate.release();

        for (Future<Throwable> insert : inserts) {
            Throwable error = insert.get(5, TimeUnit.SECONDS);
            assertEquals("driver broke", error.getMessage());
            assertSame(unchecked, error.getCause().getCause());
        }
        logs.await(String.format(SuspendConstants.LOG_WRITER_FAILED, 3, "driver broke"), 1);
        assertEquals(Arrays.asList("begin", "delete " + MISSING_ID, "commit", "end", "begin",
                "insertAll [k1, k2, k3]", "end"), table.calls());

        writer.insert(record("k4"), WAIT);
        assertEquals(Collections.singletonList("k4"), table.keys());
        assertEquals(Arrays.asList("insertAll [k1, k2, k3]", "insertAll [k4]"), callsStartingWith("insertAll"));
        assertEquals(0, logs.countText("running each alone"));
        assertPausedBetweenBegins(1, 2);
    }

    @Test
    public void anUncheckedExceptionFromABeginFailsEveryTicketWithTheClassNameWhenItHasNoMessage() throws Exception {
        IllegalStateException unchecked = new IllegalStateException();
        table.throwInBegin(2, unchecked);
        RecordingTable.Gate gate = holdWriter();
        List<CompletableFuture<Integer>> deletes = new ArrayList<>();
        for (int i = 1; i <= 3; i++) {
            deletes.add(writer.delete(7000000 + i));
        }
        gate.release();

        String name = IllegalStateException.class.getName();
        for (CompletableFuture<Integer> delete : deletes) {
            Throwable error = failure(delete);
            assertEquals(name, error.getMessage());
            assertSame(unchecked, error.getCause());
        }
        logs.await(String.format(SuspendConstants.LOG_WRITER_FAILED, 3, name), 1);
        assertEquals(Arrays.asList("begin", "delete " + MISSING_ID, "commit", "end", "begin"), table.calls());

        assertEquals(0, count(writer.delete(7000004)));
        assertEquals(2, table.transactions());
        assertPausedBetweenBegins(1, 2);
    }

    @Test
    public void anUncheckedExceptionFromACommitFailsEveryTicketOfTheRoundAndTheNextTicketIsWritten()
            throws Exception {
        IllegalStateException unchecked = new IllegalStateException("commit broke");
        table.throwInCommit(2, unchecked);
        RecordingTable.Gate gate = holdWriter();
        List<Future<Throwable>> inserts = new ArrayList<>();
        for (int i = 1; i <= 3; i++) {
            insertQueued(record("k" + i), inserts);
        }
        gate.release();

        for (Future<Throwable> insert : inserts) {
            Throwable error = insert.get(5, TimeUnit.SECONDS);
            assertEquals("commit broke", error.getMessage());
            assertSame(unchecked, error.getCause().getCause());
        }
        logs.await(String.format(SuspendConstants.LOG_WRITER_FAILED, 3, "commit broke"), 1);
        assertEquals(Arrays.asList("begin", "delete " + MISSING_ID, "commit", "end", "begin",
                "insertAll [k1, k2, k3]", "commit", "end"), table.calls());
        assertTrue(table.keys().isEmpty());

        writer.insert(record("k4"), WAIT);
        assertEquals(Collections.singletonList("k4"), table.keys());
        assertEquals(0, logs.countText("running each alone"));
        assertPausedBetweenBegins(1, 2);
    }

    @Test
    public void anUncheckedExceptionInARerunKeepsTheResultsOfTheTicketsThatRanAndFailsTheOthers() throws Exception {
        IllegalStateException unchecked = new IllegalStateException("driver broke in rerun");
        table.failInsertOfKey("k2");
        table.throwInInsertOfKey("k3", unchecked);
        RecordingTable.Gate gate = holdWriter();
        List<Future<Throwable>> inserts = new ArrayList<>();
        for (int i = 1; i <= 5; i++) {
            insertQueued(record("k" + i), inserts);
        }
        gate.release();

        assertNull(inserts.get(0).get(5, TimeUnit.SECONDS));
        assertEquals("insert of key k2 failed", inserts.get(1).get(5, TimeUnit.SECONDS).getMessage());
        for (int i = 2; i < 5; i++) {
            Throwable error = inserts.get(i).get(5, TimeUnit.SECONDS);
            assertEquals("driver broke in rerun", error.getMessage());
            assertSame(unchecked, error.getCause().getCause());
        }
        logs.await(String.format(SuspendConstants.LOG_WRITER_RERUN, 5, "insert of key k2 failed"), 1);
        logs.await(String.format(SuspendConstants.LOG_WRITER_FAILED, 3, "driver broke in rerun"), 1);
        assertEquals(Arrays.asList("insertAll [k1, k2, k3, k4, k5]", "insertAll [k1]", "insertAll [k2]",
                "insertAll [k3]"), callsStartingWith("insertAll"));
        assertEquals(5, Collections.frequency(table.calls(), "end"));
        assertEquals(Collections.singletonList("k1"), table.keys());

        writer.insert(record("k6"), WAIT);
        assertEquals(Arrays.asList("k1", "k6"), table.keys());
        assertPausedBetweenBegins(4, 5);
    }

    @Test
    public void anUncheckedExceptionFromEndCountsAsARollbackThatIsNotConfirmed() throws Exception {
        table.failInsertOfKey("k2");
        table.throwInEnd(2, new IllegalStateException("end broke"));
        RecordingTable.Gate gate = holdWriter();
        List<Future<Throwable>> inserts = new ArrayList<>();
        for (int i = 1; i <= 3; i++) {
            insertQueued(record("k" + i), inserts);
        }
        gate.release();

        for (Future<Throwable> insert : inserts) {
            assertEquals("insert of key k2 failed", insert.get(5, TimeUnit.SECONDS).getMessage());
        }
        logs.await(String.format(SuspendConstants.LOG_WRITER_FAILED, 3, "insert of key k2 failed"), 1);
        assertEquals(0, logs.countText("running each alone"));
        assertEquals(0, logs.countText("end broke"));
        assertEquals(Collections.singletonList("insertAll [k1, k2, k3]"), callsStartingWith("insertAll"));

        writer.insert(record("k4"), WAIT);
        assertEquals(Collections.singletonList("k4"), table.keys());
    }

    private RecordingTable.Gate holdWriter() throws Exception {
        RecordingTable.Gate gate = table.blockAt("begin");
        held = writer.delete(MISSING_ID);
        assertTrue(gate.awaitArrival());
        return gate;
    }

    private void turnBatchFormOff() throws Exception {
        table.answerNextDeleteAll(new int[] {3, 3});
        RecordingTable.Gate gate = holdWriter();
        CompletableFuture<Integer> first = writer.delete(6000001);
        CompletableFuture<Integer> second = writer.delete(6000002);
        gate.release();
        assertEquals(0, count(first));
        assertEquals(0, count(second));
        logs.await(String.format(SuspendConstants.LOG_WRITER_BATCH_OFF, 3), 1);
    }

    private void insertQueued(TriggerRecord record, List<Future<Throwable>> inserts) throws Exception {
        int before = writer.queue.size();
        inserts.add(callers.submit(() -> {
            try {
                writer.insert(record, WAIT);
                return null;
            } catch (SuspendRegistryException e) {
                return e;
            }
        }));
        awaitQueued(before + 1);
    }

    private void awaitQueued(int size) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (writer.queue.size() != size) {
            if (System.nanoTime() > deadline) {
                fail("the queue did not reach " + size + " tickets, it holds " + writer.queue.size());
            }
            Thread.sleep(5);
        }
    }

    private void assertPausedBetweenBegins(int failed, int next) {
        List<Long> begins = table.beginNanos();
        long pausedMillis = TimeUnit.NANOSECONDS.toMillis(begins.get(next) - begins.get(failed));
        assertTrue("the next begin came " + pausedMillis + " ms after the failed one",
                pausedMillis >= SuspendConstants.WRITER_PAUSE_MILLIS - 5);
    }

    private List<String> callsStartingWith(String prefix) {
        List<String> found = new ArrayList<>();
        for (String call : table.calls()) {
            if (call.startsWith(prefix)) {
                found.add(call);
            }
        }
        return found;
    }

    private static int count(Future<Integer> ticket) throws Exception {
        return ticket.get(5, TimeUnit.SECONDS);
    }

    private static Throwable failure(Future<Integer> ticket) throws Exception {
        try {
            ticket.get(5, TimeUnit.SECONDS);
        } catch (ExecutionException e) {
            return e.getCause();
        }
        fail("the ticket did not fail");
        return null;
    }

    private static Map<String, String> headers() {
        return new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
    }

    private static String text(int length) {
        char[] chars = new char[length];
        Arrays.fill(chars, 'x');
        return new String(chars);
    }

    private static TriggerRecord record(String key) {
        return record(key, "{\"key\":\"" + key + "\"}", headers());
    }

    private static TriggerRecord record(String key, String payload, Map<String, String> headers) {
        return TriggerRecord.of(Trigger.of(payload, SuspendConstants.JSON_SELECTOR, headers), RecordingTable.GROUP,
                "store1", key, System.currentTimeMillis());
    }

    private static final class LogLines extends Handler {

        private final List<String> lines = new CopyOnWriteArrayList<>();

        // Java logging holds a logger only while something else holds it. A logger that is collected comes
        // back new and without this handler, so the handler keeps the loggers it is attached to.
        private final Logger logger = Logger.getLogger(CallbackWriter.class.getName());

        static LogLines attach() {
            LogLines handler = new LogLines();
            handler.logger.addHandler(handler);
            return handler;
        }

        void detach() {
            logger.removeHandler(this);
        }

        @Override
        public void publish(LogRecord record) {
            lines.add(record.getMessage());
        }

        @Override
        public void flush() {
        }

        @Override
        public void close() {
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

        void await(String line, int count) throws InterruptedException {
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            while (count(line) < count) {
                if (System.nanoTime() > deadline) {
                    fail("the line [" + line + "] was written " + count(line) + " times, lines " + lines);
                }
                Thread.sleep(5);
            }
            assertEquals(count, count(line));
        }
    }
}
