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

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * A callback table in memory. It records every call, counts the transactions, and can be told to fail a begin,
 * a statement of a given id or key, a commit or a rollback, to throw an unchecked exception from a begin, a
 * statement, a commit, an end or a read, to answer a batch of deletes with a given array, and to block at a
 * named step. A test can also put a row under a given id, remove rows, and run an action at each open read.
 */
final class RecordingTable implements CallbackTable {

    static final String GROUP = "group1";

    private final TreeMap<Long, TriggerRecord> rows = new TreeMap<>();
    private final List<String> calls = new ArrayList<>();
    private final List<Long> beginNanos = new ArrayList<>();
    private final Set<Integer> failingBegins = new HashSet<>();
    private final Set<Integer> failingCommits = new HashSet<>();
    private final Set<Integer> failingRollbacks = new HashSet<>();
    private final Set<Long> failingIds = new HashSet<>();
    private final Set<String> failingKeys = new HashSet<>();
    private final Map<Integer, RuntimeException> uncheckedBegins = new HashMap<>();
    private final Map<Integer, RuntimeException> uncheckedCommits = new HashMap<>();
    private final Map<Integer, RuntimeException> uncheckedEnds = new HashMap<>();
    private final Map<Long, RuntimeException> uncheckedIds = new HashMap<>();
    private final Map<String, RuntimeException> uncheckedKeys = new HashMap<>();
    private final Map<Integer, RuntimeException> uncheckedReadOpens = new HashMap<>();
    private final Map<Integer, RuntimeException> uncheckedReadContents = new HashMap<>();
    private final Map<String, Gate> gates = new ConcurrentHashMap<>();
    private long nextId = 1;
    private int begins;
    private int transactions;
    private int commitCalls;
    private int commits;
    private int rollbacks;
    private int ends;
    private int readOpens;
    private int readContents;
    private Runnable onReadOpen = () -> { };
    private int[] deleteAllAnswer;
    private boolean failNextDeleteAll;

    synchronized long seed(String storeName, String key) {
        long id = nextId++;
        rows.put(id, record(id, GROUP, storeName, key, SuspendConstants.JSON_SELECTOR, new TreeMap<>(), "{}", 0));
        return id;
    }

    synchronized long seed(String storeName, String key, String contentType, String payload) {
        long id = nextId++;
        rows.put(id, record(id, GROUP, storeName, key, contentType, new TreeMap<>(), payload, 0));
        return id;
    }

    synchronized void seedAt(long id, String storeName, String key) {
        rows.put(id, record(id, GROUP, storeName, key, SuspendConstants.JSON_SELECTOR, new TreeMap<>(), "{}", 0));
        nextId = Math.max(nextId, id + 1);
    }

    // An id that a slow transaction holds. Its row is put later with seedAt.
    synchronized long reserveId() {
        return nextId++;
    }

    synchronized void remove(long id) {
        rows.remove(id);
    }

    synchronized void removeAll() {
        rows.clear();
    }

    synchronized int size() {
        return rows.size();
    }

    synchronized void throwInReadOpen(int number, RuntimeException e) {
        uncheckedReadOpens.put(number, e);
    }

    synchronized void throwInReadContent(int number, RuntimeException e) {
        uncheckedReadContents.put(number, e);
    }

    // The action runs inside the open read, after the page was read.
    synchronized void onReadOpen(Runnable action) {
        onReadOpen = action;
    }

    synchronized void failBegin(int... numbers) {
        for (int number : numbers) {
            failingBegins.add(number);
        }
    }

    synchronized void failCommit(int... numbers) {
        for (int number : numbers) {
            failingCommits.add(number);
        }
    }

    synchronized void failRollback(int... numbers) {
        for (int number : numbers) {
            failingRollbacks.add(number);
        }
    }

    synchronized void failDeleteOf(long id) {
        failingIds.add(id);
    }

    synchronized void failInsertOfKey(String key) {
        failingKeys.add(key);
    }

    synchronized void throwInBegin(int number, RuntimeException e) {
        uncheckedBegins.put(number, e);
    }

    synchronized void throwInCommit(int number, RuntimeException e) {
        uncheckedCommits.put(number, e);
    }

    synchronized void throwInEnd(int number, RuntimeException e) {
        uncheckedEnds.put(number, e);
    }

    synchronized void throwInDeleteOf(long id, RuntimeException e) {
        uncheckedIds.put(id, e);
    }

    synchronized void throwInInsertOfKey(String key, RuntimeException e) {
        uncheckedKeys.put(key, e);
    }

    synchronized void answerNextDeleteAll(int[] counts) {
        deleteAllAnswer = counts;
    }

    synchronized void failNextDeleteAll() {
        failNextDeleteAll = true;
    }

    Gate blockAt(String step) {
        Gate gate = new Gate();
        gates.put(step, gate);
        return gate;
    }

    synchronized List<String> calls() {
        return new ArrayList<>(calls);
    }

    synchronized List<Long> beginNanos() {
        return new ArrayList<>(beginNanos);
    }

    synchronized int begins() {
        return begins;
    }

    synchronized int transactions() {
        return transactions;
    }

    synchronized int commitCalls() {
        return commitCalls;
    }

    synchronized int commits() {
        return commits;
    }

    synchronized int rollbacks() {
        return rollbacks;
    }

    synchronized boolean holds(long id) {
        return rows.containsKey(id);
    }

    synchronized List<String> keys() {
        List<String> keys = new ArrayList<>();
        for (TriggerRecord row : rows.values()) {
            keys.add(row.correlationKey());
        }
        return keys;
    }

    @Override
    public Transaction begin() throws SuspendRegistryException {
        block("begin");
        synchronized (this) {
            begins++;
            beginNanos.add(System.nanoTime());
            calls.add("begin");
            if (failingBegins.contains(begins)) {
                throw new SuspendRegistryException("begin " + begins + " failed");
            }
            throwIfSet(uncheckedBegins.get(begins));
            transactions++;
            return new RecordingTransaction();
        }
    }

    @Override
    public long highestId() throws SuspendRegistryException {
        block("highestId");
        synchronized (this) {
            calls.add("highestId");
            return rows.isEmpty() ? 0 : rows.lastKey();
        }
    }

    @Override
    public List<OpenEntry> readOpen(long afterId) throws SuspendRegistryException {
        block("readOpen");
        synchronized (this) {
            readOpens++;
            calls.add("readOpen " + afterId);
            throwIfSet(uncheckedReadOpens.get(readOpens));
            List<OpenEntry> open = new ArrayList<>();
            for (TriggerRecord row : rows.tailMap(afterId, false).values()) {
                if (open.size() == SuspendConstants.POLL_PAGE) {
                    break;
                }
                open.add(new OpenEntry(row.id(), row.storeName(), row.correlationKey()));
            }
            onReadOpen.run();
            return open;
        }
    }

    @Override
    public List<TriggerRecord> readContent(List<Long> ids) throws SuspendRegistryException {
        block("readContent");
        synchronized (this) {
            readContents++;
            calls.add("readContent " + ids);
            throwIfSet(uncheckedReadContents.get(readContents));
            List<TriggerRecord> content = new ArrayList<>();
            for (Long id : ids) {
                TriggerRecord row = rows.get(id);
                if (row != null) {
                    content.add(row);
                }
            }
            return content;
        }
    }

    private void block(String step) throws SuspendRegistryException {
        Gate gate = gates.remove(step);
        if (gate == null) {
            return;
        }
        gate.arrived.countDown();
        try {
            gate.released.await();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new SuspendRegistryException("interrupted at " + step);
        }
    }

    private static void throwIfSet(RuntimeException unchecked) {
        if (unchecked != null) {
            throw unchecked;
        }
    }

    private static TriggerRecord record(long id, String groupId, String storeName, String key, String contentType,
                                        Map<String, String> headers, String payload, long createdAtMillis) {
        return new TriggerRecord(id, groupId, storeName, key, contentType, headers, payload, createdAtMillis);
    }

    static final class Gate {

        private final CountDownLatch arrived = new CountDownLatch(1);
        private final CountDownLatch released = new CountDownLatch(1);

        boolean awaitArrival() throws InterruptedException {
            return arrived.await(5, TimeUnit.SECONDS);
        }

        void release() {
            released.countDown();
        }
    }

    private final class RecordingTransaction implements Transaction {

        private final Map<Long, TriggerRecord> inserted = new LinkedHashMap<>();
        private final Set<Long> deleted = new HashSet<>();
        private boolean committed;

        @Override
        public void insertAll(List<TriggerRecord> records) throws SuspendRegistryException {
            block("insertAll");
            synchronized (RecordingTable.this) {
                List<String> keys = new ArrayList<>();
                for (TriggerRecord record : records) {
                    keys.add(record.correlationKey());
                }
                calls.add("insertAll " + keys);
                for (String key : keys) {
                    if (failingKeys.contains(key)) {
                        throw new SuspendRegistryException("insert of key " + key + " failed");
                    }
                    throwIfSet(uncheckedKeys.get(key));
                }
                for (TriggerRecord record : records) {
                    long id = nextId++;
                    inserted.put(id, record(id, record.groupId(), record.storeName(), record.correlationKey(),
                            record.contentType(), record.headers(), record.payload(), record.createdAtMillis()));
                }
            }
        }

        @Override
        public int delete(long id) throws SuspendRegistryException {
            block("delete");
            synchronized (RecordingTable.this) {
                calls.add("delete " + id);
                if (failingIds.contains(id)) {
                    throw new SuspendRegistryException("delete of id " + id + " failed");
                }
                throwIfSet(uncheckedIds.get(id));
                return deleteOne(id);
            }
        }

        @Override
        public int[] deleteAll(List<Long> ids) throws SuspendRegistryException {
            block("deleteAll");
            synchronized (RecordingTable.this) {
                calls.add("deleteAll " + ids);
                if (failNextDeleteAll) {
                    failNextDeleteAll = false;
                    throw new SuspendRegistryException("batch of deletes failed");
                }
                for (Long id : ids) {
                    if (failingIds.contains(id)) {
                        throw new SuspendRegistryException("delete of id " + id + " failed");
                    }
                    throwIfSet(uncheckedIds.get(id));
                }
                int[] counts = new int[ids.size()];
                for (int i = 0; i < counts.length; i++) {
                    counts[i] = deleteOne(ids.get(i));
                }
                if (deleteAllAnswer != null) {
                    int[] answer = deleteAllAnswer;
                    deleteAllAnswer = null;
                    return Arrays.copyOf(answer, answer.length);
                }
                return counts;
            }
        }

        @Override
        public void commit() throws SuspendRegistryException {
            block("commit");
            synchronized (RecordingTable.this) {
                commitCalls++;
                calls.add("commit");
                if (failingCommits.contains(commitCalls)) {
                    throw new SuspendRegistryException("commit " + commitCalls + " failed");
                }
                throwIfSet(uncheckedCommits.get(commitCalls));
                rows.putAll(inserted);
                rows.keySet().removeAll(deleted);
                committed = true;
                commits++;
            }
        }

        @Override
        public boolean end() {
            try {
                block("end");
            } catch (SuspendRegistryException e) {
                // The gate was interrupted. The end goes on, it never throws.
            }
            synchronized (RecordingTable.this) {
                ends++;
                calls.add("end");
                throwIfSet(uncheckedEnds.get(ends));
                if (committed) {
                    return true;
                }
                rollbacks++;
                return !failingRollbacks.contains(rollbacks);
            }
        }

        private int deleteOne(long id) {
            boolean present = (rows.containsKey(id) || inserted.containsKey(id)) && !deleted.contains(id);
            if (!present) {
                return 0;
            }
            deleted.add(id);
            return 1;
        }
    }
}
