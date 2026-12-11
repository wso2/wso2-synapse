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

import org.junit.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

public class DispatcherTest {

    @Test
    public void trySubmitTakesAndReleasesPermit() {
        Dispatcher dispatcher = new Dispatcher(TestExecutors.direct(), 1);
        AtomicInteger permitsInsideJob = new AtomicInteger(-1);

        assertTrue(dispatcher.trySubmit(() -> permitsInsideJob.set(dispatcher.permits.availablePermits())));

        assertEquals(0, permitsInsideJob.get());
        assertEquals(1, dispatcher.permits.availablePermits());
    }

    @Test
    public void trySubmitFalseWhenNoPermit() throws Exception {
        CountDownLatch latch = new CountDownLatch(1);
        CountDownLatch done = new CountDownLatch(1);
        ExecutorService executor = TestExecutors.gated(latch);
        Dispatcher dispatcher = new Dispatcher(executor, 1);
        AtomicBoolean secondRan = new AtomicBoolean(false);
        try {
            assertTrue(dispatcher.trySubmit(done::countDown));
            assertFalse(dispatcher.trySubmit(() -> secondRan.set(true)));

            latch.countDown();
            assertTrue(done.await(5, TimeUnit.SECONDS));
        } finally {
            // A failed assertion must not leave the worker of the gated executor waiting on the latch.
            latch.countDown();
            executor.shutdown();
        }
        assertTrue(executor.awaitTermination(5, TimeUnit.SECONDS));
        assertFalse(secondRan.get());
        assertEquals(1, dispatcher.permits.availablePermits());
    }

    @Test
    public void submitOrInlineRunsOnCallerWhenRejected() {
        Dispatcher dispatcher = new Dispatcher(TestExecutors.rejecting(), 1);
        List<String> order = new ArrayList<>();
        AtomicReference<Thread> jobThread = new AtomicReference<>();

        dispatcher.submitOrInline(() -> {
            order.add("job");
            jobThread.set(Thread.currentThread());
        }, () -> order.add("beforeInline"));

        assertEquals(2, order.size());
        assertEquals("beforeInline", order.get(0));
        assertEquals("job", order.get(1));
        assertSame(Thread.currentThread(), jobThread.get());
    }

    @Test
    public void permitReleasedWhenJobThrows() {
        Dispatcher dispatcher = new Dispatcher(TestExecutors.direct(), 1);
        try {
            dispatcher.trySubmit(() -> {
                throw new IllegalStateException("job failed");
            });
            fail("the direct executor lets the failure of the job through");
        } catch (IllegalStateException e) {
            assertEquals("job failed", e.getMessage());
        }
        assertEquals(1, dispatcher.permits.availablePermits());
    }

    @Test
    public void rejectingExecutorReleasesPermit() {
        Dispatcher dispatcher = new Dispatcher(TestExecutors.rejecting(), 1);
        AtomicBoolean ran = new AtomicBoolean(false);

        assertFalse(dispatcher.trySubmit(() -> ran.set(true)));

        assertFalse(ran.get());
        assertEquals(1, dispatcher.permits.availablePermits());
    }

    @Test
    public void tryReserveTakesOnePermitAndReleaseGivesItBack() {
        Dispatcher dispatcher = new Dispatcher(TestExecutors.direct(), 1);

        assertTrue(dispatcher.tryReserve());
        assertEquals(0, dispatcher.permits.availablePermits());
        assertFalse(dispatcher.tryReserve());

        dispatcher.release();
        assertEquals(1, dispatcher.permits.availablePermits());
    }

    @Test
    public void runReservedRunsOnTheHeldPermitAndReleasesItWhenTheJobEnds() {
        Dispatcher dispatcher = new Dispatcher(TestExecutors.direct(), 1);
        AtomicInteger permitsInsideJob = new AtomicInteger(-1);

        assertTrue(dispatcher.tryReserve());
        assertTrue(dispatcher.runReserved(() -> permitsInsideJob.set(dispatcher.permits.availablePermits())));

        assertEquals(0, permitsInsideJob.get());
        assertEquals(1, dispatcher.permits.availablePermits());
    }

    @Test
    public void runReservedKeepsThePermitWhileTheJobWaitsInTheExecutor() throws Exception {
        CountDownLatch latch = new CountDownLatch(1);
        CountDownLatch done = new CountDownLatch(1);
        ExecutorService executor = TestExecutors.gated(latch);
        Dispatcher dispatcher = new Dispatcher(executor, 1);
        try {
            assertTrue(dispatcher.tryReserve());
            assertTrue(dispatcher.runReserved(done::countDown));
            assertEquals(0, dispatcher.permits.availablePermits());
            assertFalse(dispatcher.tryReserve());

            latch.countDown();
            assertTrue(done.await(5, TimeUnit.SECONDS));
        } finally {
            // A failed assertion must not leave the worker of the gated executor waiting on the latch.
            latch.countDown();
            executor.shutdown();
        }
        assertTrue(executor.awaitTermination(5, TimeUnit.SECONDS));
        assertEquals(1, dispatcher.permits.availablePermits());
    }

    @Test
    public void runReservedRefusedByTheExecutorReleasesThePermit() {
        Dispatcher dispatcher = new Dispatcher(TestExecutors.rejecting(), 1);
        AtomicBoolean ran = new AtomicBoolean(false);

        assertTrue(dispatcher.tryReserve());
        assertFalse(dispatcher.runReserved(() -> ran.set(true)));

        assertFalse(ran.get());
        assertEquals(1, dispatcher.permits.availablePermits());
    }

    @Test
    public void runReservedReleasesThePermitWhenTheJobThrows() {
        Dispatcher dispatcher = new Dispatcher(TestExecutors.direct(), 1);
        assertTrue(dispatcher.tryReserve());
        try {
            dispatcher.runReserved(() -> {
                throw new IllegalStateException("job failed");
            });
            fail("the direct executor lets the failure of the job through");
        } catch (IllegalStateException e) {
            assertEquals("job failed", e.getMessage());
        }
        assertEquals(1, dispatcher.permits.availablePermits());
    }
}
