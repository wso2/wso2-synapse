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

import org.apache.commons.logging.Log;
import org.apache.commons.logging.LogFactory;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

public final class CallbackWriter {

    private static final Log log = LogFactory.getLog(CallbackWriter.class);

    static final String BEFORE_QUEUE = "BEFORE_QUEUE";
    static final String AFTER_QUEUE = "AFTER_QUEUE";

    private final CallbackTable table;
    final LinkedBlockingQueue<Ticket> queue = new LinkedBlockingQueue<>();
    private volatile boolean stopped;
    private volatile Thread thread;
    private boolean batchForm;
    StepHook stepHook = step -> { };

    public CallbackWriter(CallbackTable table) {
        this.table = table;
    }

    public void start() {
        batchForm = true;
        Thread writer = new Thread(this::loop, "suspend-store-writer");
        writer.setDaemon(true);
        thread = writer;
        writer.start();
    }

    public void stop() {
        stopped = true;
        Thread writer = thread;
        if (writer != null) {
            writer.interrupt();
            try {
                writer.join(SuspendConstants.CLAIM_WAIT_MILLIS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
        SuspendRegistryException error = new SuspendRegistryException(SuspendConstants.MSG_WRITER_STOPPED);
        Ticket ticket;
        while ((ticket = queue.poll()) != null) {
            ticket.completeExceptionally(error);
        }
    }

    void insert(TriggerRecord record, long waitMillis) throws SuspendRegistryException {
        if (stopped) {
            throw new SuspendRegistryException(SuspendConstants.MSG_WRITER_STOPPED);
        }
        Ticket ticket = new Ticket(record, 0, sizeOf(record));
        enqueue(ticket);
        try {
            ticket.get(waitMillis, TimeUnit.MILLISECONDS);
        } catch (TimeoutException e) {
            ticket.cancel(false);
            throw new SuspendRegistryException(String.format(SuspendConstants.MSG_WRITE_WAIT_PASSED, waitMillis));
        } catch (InterruptedException e) {
            ticket.cancel(false);
            Thread.currentThread().interrupt();
            throw new SuspendRegistryException(String.format(SuspendConstants.MSG_WRITE_WAIT_PASSED, waitMillis));
        } catch (ExecutionException e) {
            throw new SuspendRegistryException(e.getCause().getMessage(), e.getCause());
        }
    }

    CompletableFuture<Integer> delete(long id) {
        Ticket ticket = new Ticket(null, id, 0);
        if (stopped) {
            ticket.completeExceptionally(new SuspendRegistryException(SuspendConstants.MSG_WRITER_STOPPED));
            return ticket;
        }
        enqueue(ticket);
        return ticket;
    }

    /**
     * A ticket added after stop has emptied the queue is never taken. So the stop flag is read again after
     * the add, and a ticket that is still in the queue then fails at once. A ticket that stop or the writer
     * took from the queue is completed there, so every ticket completes once.
     */
    private void enqueue(Ticket ticket) {
        stepHook.at(BEFORE_QUEUE);
        queue.add(ticket);
        stepHook.at(AFTER_QUEUE);
        if (stopped && queue.remove(ticket)) {
            ticket.completeExceptionally(new SuspendRegistryException(SuspendConstants.MSG_WRITER_STOPPED));
        }
    }

    private void loop() {
        while (!stopped) {
            List<Ticket> batch;
            try {
                batch = take();
            } catch (InterruptedException e) {
                return;
            }
            batch.removeIf(Ticket::isCancelled);
            if (batch.isEmpty()) {
                continue;
            }
            boolean pause;
            try {
                pause = batch.size() == 1 ? runOne(batch.get(0)) : runShared(batch);
            } catch (RuntimeException e) {
                failOpen(batch, e);
                pause = true;
            }
            if (pause && !pause()) {
                return;
            }
        }
    }

    private List<Ticket> take() throws InterruptedException {
        List<Ticket> batch = new ArrayList<>();
        Ticket first = queue.take();
        batch.add(first);
        long bytes = first.bytes;
        while (batch.size() < SuspendConstants.WRITER_BATCH) {
            Ticket next = queue.peek();
            if (next == null || bytes + next.bytes > SuspendConstants.BATCH_BYTES) {
                break;
            }
            if (queue.remove(next)) {
                batch.add(next);
                bytes += next.bytes;
            }
        }
        return batch;
    }

    private boolean runShared(List<Ticket> batch) {
        CallbackTable.Transaction tx;
        try {
            tx = table.begin();
        } catch (SuspendRegistryException e) {
            fail(batch, e);
            return true;
        }
        List<Ticket> ordered = new ArrayList<>(batch.size());
        List<TriggerRecord> records = new ArrayList<>();
        List<Ticket> deletes = new ArrayList<>();
        for (Ticket ticket : batch) {
            if (ticket.record != null) {
                ordered.add(ticket);
                records.add(ticket.record);
            } else {
                deletes.add(ticket);
            }
        }
        deletes.sort(Comparator.comparingLong(ticket -> ticket.id));
        ordered.addAll(deletes);

        SuspendRegistryException failure = null;
        boolean confirmed;
        try {
            if (!records.isEmpty()) {
                tx.insertAll(records);
            }
            int[] counts = deleteCounts(tx, deletes);
            try {
                tx.commit();
            } catch (SuspendRegistryException e) {
                fail(ordered, e);
                return false;
            }
            for (int i = 0; i < ordered.size(); i++) {
                Ticket ticket = ordered.get(i);
                ticket.complete(ticket.record != null ? 1 : counts[i - records.size()]);
            }
            return false;
        } catch (SuspendRegistryException e) {
            failure = e;
        } finally {
            confirmed = end(tx);
        }
        if (!confirmed) {
            fail(ordered, failure);
            return false;
        }
        log.warn(String.format(SuspendConstants.LOG_WRITER_RERUN, ordered.size(), failure.getMessage()));
        return rerun(ordered);
    }

    private int[] deleteCounts(CallbackTable.Transaction tx, List<Ticket> deletes)
            throws SuspendRegistryException {
        if (deletes.size() > 1 && batchForm) {
            List<Long> ids = new ArrayList<>(deletes.size());
            for (Ticket ticket : deletes) {
                ids.add(ticket.id);
            }
            int[] counts = tx.deleteAll(ids);
            if (counts.length != ids.size()) {
                throw batchOff(counts.length);
            }
            for (int count : counts) {
                if (count != 0 && count != 1) {
                    throw batchOff(count);
                }
            }
            return counts;
        }
        int[] counts = new int[deletes.size()];
        for (int i = 0; i < counts.length; i++) {
            counts[i] = tx.delete(deletes.get(i).id);
        }
        return counts;
    }

    private SuspendRegistryException batchOff(int value) {
        batchForm = false;
        String message = String.format(SuspendConstants.LOG_WRITER_BATCH_OFF, value);
        log.warn(message);
        return new SuspendRegistryException(message);
    }

    private boolean rerun(List<Ticket> ordered) {
        for (int i = 0; i < ordered.size(); i++) {
            CallbackTable.Transaction tx;
            try {
                tx = table.begin();
            } catch (SuspendRegistryException e) {
                fail(ordered.subList(i, ordered.size()), e);
                return true;
            }
            runAlone(ordered.get(i), tx);
        }
        return false;
    }

    private boolean runOne(Ticket ticket) {
        CallbackTable.Transaction tx;
        try {
            tx = table.begin();
        } catch (SuspendRegistryException e) {
            fail(Collections.singletonList(ticket), e);
            return true;
        }
        runAlone(ticket, tx);
        return false;
    }

    private void runAlone(Ticket ticket, CallbackTable.Transaction tx) {
        SuspendRegistryException failure = null;
        boolean confirmed;
        try {
            int count;
            if (ticket.record != null) {
                tx.insertAll(Collections.singletonList(ticket.record));
                count = 1;
            } else {
                count = tx.delete(ticket.id);
            }
            try {
                tx.commit();
            } catch (SuspendRegistryException e) {
                fail(Collections.singletonList(ticket), e);
                return;
            }
            ticket.complete(count);
            return;
        } catch (SuspendRegistryException e) {
            failure = e;
        } finally {
            confirmed = end(tx);
        }
        if (!confirmed) {
            log.warn(String.format(SuspendConstants.LOG_WRITER_FAILED, 1, failure.getMessage()));
        }
        ticket.completeExceptionally(failure);
    }

    // An unchecked exception from end counts as a rollback that is not confirmed.
    private static boolean end(CallbackTable.Transaction tx) {
        try {
            return tx.end();
        } catch (RuntimeException e) {
            return false;
        }
    }

    private void fail(List<Ticket> tickets, SuspendRegistryException error) {
        for (Ticket ticket : tickets) {
            ticket.completeExceptionally(error);
        }
        log.warn(String.format(SuspendConstants.LOG_WRITER_FAILED, tickets.size(), error.getMessage()));
    }

    private void failOpen(List<Ticket> batch, RuntimeException e) {
        List<Ticket> open = new ArrayList<>();
        for (Ticket ticket : batch) {
            if (!ticket.isDone()) {
                open.add(ticket);
            }
        }
        String message = e.getMessage() != null ? e.getMessage() : e.getClass().getName();
        fail(open, new SuspendRegistryException(message, e));
    }

    private boolean pause() {
        try {
            Thread.sleep(SuspendConstants.WRITER_PAUSE_MILLIS);
            return true;
        } catch (InterruptedException e) {
            return false;
        }
    }

    private static long sizeOf(TriggerRecord record) {
        long size = record.payload().getBytes(StandardCharsets.UTF_8).length;
        for (Map.Entry<String, String> header : record.headers().entrySet()) {
            size += header.getKey().getBytes(StandardCharsets.UTF_8).length;
            size += header.getValue().getBytes(StandardCharsets.UTF_8).length;
        }
        return size;
    }

    private final class Ticket extends CompletableFuture<Integer> {

        private final TriggerRecord record;
        private final long id;
        private final long bytes;

        private Ticket(TriggerRecord record, long id, long bytes) {
            this.record = record;
            this.id = id;
            this.bytes = bytes;
        }

        // A cancel also takes the ticket out of the queue. After the writer took it, nothing is removed
        // and it is still written.
        @Override
        public boolean cancel(boolean mayInterruptIfRunning) {
            boolean cancelled = super.cancel(mayInterruptIfRunning);
            queue.remove(this);
            return cancelled;
        }
    }
}
