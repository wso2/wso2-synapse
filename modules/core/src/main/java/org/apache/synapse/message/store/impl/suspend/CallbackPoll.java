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

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.LongSupplier;

/**
 * One tick of the poll is one pass over the open entries of the group. The pass takes the entries of the
 * flows this node holds, and removes the entries that nobody took within the grace period of their store.
 * The poll never runs a flow itself, it hands each one to the executor.
 */
public final class CallbackPoll {

    private static final Log log = LogFactory.getLog(CallbackPoll.class);

    private enum Kind { RESUME, EXPIRE, FOREIGN }

    private final CallbackTable table;
    private final CallbackWriter writer;
    private final LongSupplier nanoClock;
    private final Map<Long, Long> firstSeen = new HashMap<>();
    private int foreignTakes;
    private int leftForPermit;

    public CallbackPoll(CallbackTable table, CallbackWriter writer) {
        this(table, writer, System::nanoTime);
    }

    CallbackPoll(CallbackTable table, CallbackWriter writer, LongSupplier nanoClock) {
        this.table = table;
        this.writer = writer;
        this.nanoClock = nanoClock;
    }

    public void tick() {
        try {
            pass();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (RuntimeException e) {
            if (Thread.currentThread().isInterrupted()) {
                return;
            }
            String cause = e.getMessage() != null ? e.getMessage() : e.getClass().getName();
            log.warn(String.format(SuspendConstants.LOG_POLL_FAILED, cause));
            try {
                Thread.sleep(SuspendConstants.POLL_PAUSE_MILLIS);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            }
        }
    }

    private void pass() throws InterruptedException {
        foreignTakes = 0;
        leftForPermit = 0;
        long highestId = table.highestId();
        Set<Long> read = new HashSet<>();
        long afterId = 0;
        while (true) {
            List<OpenEntry> page = table.readOpen(afterId);
            settlePage(page, read);
            if (page.size() < SuspendConstants.POLL_PAGE) {
                break;
            }
            long lastId = page.get(page.size() - 1).id();
            if (lastId >= highestId) {
                break;
            }
            afterId = lastId;
        }
        // Only a complete pass gets here. A pass that failed keeps every first seen time.
        firstSeen.keySet().retainAll(read);
        if (leftForPermit > 0) {
            log.warn(String.format(SuspendConstants.LOG_POLL_NO_PERMIT, leftForPermit));
        }
    }

    private void settlePage(List<OpenEntry> page, Set<Long> read) throws InterruptedException {
        long now = nanoClock.getAsLong();
        List<Take> candidates = new ArrayList<>();
        for (OpenEntry open : page) {
            read.add(open.id());
            Long first = firstSeen.putIfAbsent(open.id(), now);
            Take candidate = pick(open, first != null, first == null ? 0 : now - first);
            if (candidate != null) {
                candidates.add(candidate);
            }
        }
        int size = groupSize();
        for (int from = 0; from < candidates.size(); from += size) {
            settleGroup(candidates.subList(from, Math.min(from + size, candidates.size())));
        }
    }

    private Take pick(OpenEntry open, boolean seenBefore, long seenFor) {
        SuspendMessageStore store = SuspendServices.store(open.storeName());
        if (store == null || !store.usesDatabase()) {
            if (seenFor >= TimeUnit.MILLISECONDS.toNanos(SuspendConstants.FOREIGN_ENTRY_KEEP_MILLIS)
                    && foreignTakes < SuspendConstants.FOREIGN_TAKES_PER_PASS) {
                foreignTakes++;
                return new Take(open, Kind.FOREIGN, null);
            }
            return null;
        }
        // A holder takes the entry however old it is.
        ParkedEntry parked = store.entries.get(open.correlationKey());
        if (parked != null && parked.state() == State.READY) {
            return new Take(open, Kind.RESUME, store);
        }
        // An entry is never removed in the tick that sees it first, also with a grace period of 0.
        if (seenBefore && seenFor >= store.graceNanos()) {
            return new Take(open, Kind.EXPIRE, store);
        }
        return null;
    }

    private static int groupSize() {
        long size = SuspendConstants.BATCH_BYTES / SuspendServices.maxTriggerBytes();
        return (int) Math.max(1, Math.min(SuspendConstants.CONTENT_CHUNK, size));
    }

    private void settleGroup(List<Take> group) throws InterruptedException {
        List<Take> takes = new ArrayList<>();
        try {
            for (Take candidate : group) {
                if (candidate.kind == Kind.FOREIGN) {
                    takes.add(candidate);
                } else if (candidate.store.dispatcher.tryReserve()) {
                    candidate.permit = true;
                    takes.add(candidate);
                } else {
                    leftForPermit++;
                }
            }
            readContent(takes);
            long deadline = nanoClock.getAsLong() + TimeUnit.MILLISECONDS.toNanos(SuspendConstants.CLAIM_WAIT_MILLIS);
            for (Iterator<Take> it = takes.iterator(); it.hasNext(); ) {
                Take take = it.next();
                if (take.kind == Kind.RESUME) {
                    take.claim = take.store.claimForPoll(take.open.correlationKey());
                    if (take.claim == null) {
                        take.giveBack();
                        it.remove();
                    }
                }
            }
            for (Take take : takes) {
                take.ticket = writer.delete(take.open.id());
            }
            for (Take take : takes) {
                await(take, deadline);
            }
            for (Take take : takes) {
                settle(take);
            }
        } finally {
            for (Take take : takes) {
                if (take.ticket != null && !take.ticket.isDone()) {
                    take.ticket.cancel(false);
                }
            }
            for (Take take : takes) {
                take.giveBack();
            }
        }
    }

    private void readContent(List<Take> takes) {
        List<Long> ids = new ArrayList<>();
        for (Take take : takes) {
            if (take.kind != Kind.FOREIGN) {
                ids.add(take.open.id());
            }
        }
        if (ids.isEmpty()) {
            return;
        }
        Map<Long, TriggerRecord> content = new HashMap<>();
        for (TriggerRecord record : table.readContent(ids)) {
            content.put(record.id(), record);
        }
        for (Iterator<Take> it = takes.iterator(); it.hasNext(); ) {
            Take take = it.next();
            if (take.kind != Kind.FOREIGN) {
                take.record = content.get(take.open.id());
                if (take.record == null) {
                    take.giveBack();
                    it.remove();
                }
            }
        }
    }

    private void await(Take take, long deadline) throws InterruptedException {
        try {
            take.count = take.ticket.get(Math.max(0, deadline - nanoClock.getAsLong()), TimeUnit.NANOSECONDS);
        } catch (TimeoutException e) {
            take.ticket.cancel(false);
            take.error = String.format(SuspendConstants.MSG_CLAIM_WAIT_PASSED, SuspendConstants.CLAIM_WAIT_MILLIS);
        } catch (ExecutionException e) {
            take.error = e.getCause().getMessage();
        }
    }

    private void settle(Take take) {
        String storeName = take.open.storeName();
        String key = take.open.correlationKey();
        boolean taken = take.error == null && take.count == 1;
        switch (take.kind) {
            case RESUME:
                if (taken) {
                    Trigger trigger = take.record.toTrigger();
                    ParkedEntry entry = take.claim;
                    take.claim = null;
                    take.permit = false;
                    take.store.resumeClaimed(entry, trigger);
                } else if (take.error == null) {
                    log.warn(String.format(SuspendConstants.LOG_ENTRY_ALREADY_TAKEN, storeName, key));
                    take.giveBack();
                } else {
                    log.warn(String.format(SuspendConstants.LOG_CLAIM_UNKNOWN, storeName, key, take.error));
                    take.giveBack();
                }
                break;
            case EXPIRE:
                if (taken) {
                    take.permit = false;
                    take.store.expire(take.record);
                } else {
                    take.giveBack();
                }
                break;
            default:
                if (taken) {
                    log.warn(String.format(SuspendConstants.LOG_ENTRY_STORE_MISSING, storeName, key));
                }
                break;
        }
    }

    /**
     * An entry the pass picked, and once admitted a take. A take knows what it holds, a permit or not
     * and a claim or not, and gives each back once.
     */
    private static final class Take {

        private final OpenEntry open;
        private final Kind kind;
        private final SuspendMessageStore store;
        private boolean permit;
        private ParkedEntry claim;
        private TriggerRecord record;
        private CompletableFuture<Integer> ticket;
        private int count;
        private String error;

        private Take(OpenEntry open, Kind kind, SuspendMessageStore store) {
            this.open = open;
            this.kind = kind;
            this.store = store;
        }

        private void giveBack() {
            if (claim != null) {
                ParkedEntry entry = claim;
                claim = null;
                store.revertOrHandOff(entry, false);
            }
            if (permit) {
                permit = false;
                store.dispatcher.release();
            }
        }
    }
}
