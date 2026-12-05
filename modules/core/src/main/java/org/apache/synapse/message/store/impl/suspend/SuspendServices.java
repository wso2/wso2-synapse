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
import org.apache.synapse.core.SynapseEnvironment;

import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.ThreadPoolExecutor;

public final class SuspendServices {

    private static final Log log = LogFactory.getLog(SuspendServices.class);

    public static final class Services {

        private final CallbackTable table;
        private final CallbackWriter writer;
        private final String groupId;

        public Services(CallbackTable table, CallbackWriter writer, String groupId) {
            this.table = table;
            this.writer = writer;
            this.groupId = groupId;
        }

        public CallbackTable table() {
            return table;
        }

        public CallbackWriter writer() {
            return writer;
        }

        public String groupId() {
            return groupId;
        }
    }

    private static final class Config {

        private final long pollIntervalMillis;
        private final long writeWaitMillis;
        private final long maxTriggerBytes;
        private final long drainTimeoutMillis;

        private Config(long pollIntervalMillis, long writeWaitMillis, long maxTriggerBytes, long drainTimeoutMillis) {
            this.pollIntervalMillis = pollIntervalMillis;
            this.writeWaitMillis = writeWaitMillis;
            this.maxTriggerBytes = maxTriggerBytes;
            this.drainTimeoutMillis = drainTimeoutMillis;
        }
    }

    private static final ConcurrentHashMap<String, SuspendMessageStore> STORES = new ConcurrentHashMap<>();

    private static volatile Services current;
    private static volatile String unavailableCause = "no datasource is configured for suspending stores";
    private static volatile Config config = new Config(SuspendConstants.DEFAULT_POLL_INTERVAL_MILLIS,
            SuspendConstants.DEFAULT_WRITE_WAIT_MILLIS, SuspendConstants.DEFAULT_MAX_TRIGGER_BYTES,
            SuspendConstants.DEFAULT_DRAIN_TIMEOUT_MILLIS);
    private static Dispatcher dispatcher;
    private static SuspendScheduler scheduler;

    private SuspendServices() {
    }

    public static void publish(Services services) {
        current = services;
    }

    public static void withdraw() {
        current = null;
    }

    public static Services snapshot() {
        return current;
    }

    public static void setUnavailableCause(String cause) {
        unavailableCause = cause;
    }

    public static String unavailableCause() {
        return unavailableCause;
    }

    public static void configure(long pollIntervalMillis, long writeWaitMillis, long maxTriggerBytes,
                                 long drainTimeoutMillis) {
        config = new Config(pollIntervalMillis, writeWaitMillis, maxTriggerBytes, drainTimeoutMillis);
    }

    public static long pollIntervalMillis() {
        return config.pollIntervalMillis;
    }

    public static long writeWaitMillis() {
        return config.writeWaitMillis;
    }

    public static long maxTriggerBytes() {
        return config.maxTriggerBytes;
    }

    public static long drainTimeoutMillis() {
        return config.drainTimeoutMillis;
    }

    static void registerStore(String name, SuspendMessageStore store) {
        STORES.put(name, store);
    }

    static void unregisterStore(String name, SuspendMessageStore store) {
        STORES.remove(name, store);
    }

    static SuspendMessageStore store(String name) {
        return STORES.get(name);
    }

    static void runOrphanFor(TriggerRecord record, String reason) {
        SuspendMessageStore store = store(record.storeName());
        if (store != null) {
            store.runOrphan(record.correlationKey(), record.toTrigger(), reason);
            return;
        }
        log.warn(String.format(SuspendConstants.LOG_ENTRY_STORE_MISSING, record.storeName(), record.correlationKey()));
    }

    static synchronized Dispatcher dispatcher(SynapseEnvironment env) {
        if (dispatcher == null) {
            ExecutorService executor = env.getExecutorService();
            int permits = executor instanceof ThreadPoolExecutor
                    ? ((ThreadPoolExecutor) executor).getMaximumPoolSize()
                    : SuspendConstants.DEFAULT_DISPATCH_PERMITS;
            dispatcher = new Dispatcher(executor, permits);
        }
        return dispatcher;
    }

    static synchronized SuspendScheduler scheduler() {
        if (scheduler == null) {
            scheduler = new SuspendScheduler();
        }
        return scheduler;
    }

    static synchronized void releaseScheduler() {
        if (STORES.isEmpty() && scheduler != null) {
            scheduler.release();
            scheduler = null;
        }
    }

    public static void startDrain() {
        for (SuspendMessageStore store : STORES.values()) {
            store.startDraining();
        }
    }

    public static int activeCount() {
        int count = 0;
        for (SuspendMessageStore store : STORES.values()) {
            count += store.activeCount();
        }
        return count;
    }

    public static void finalizeAll() {
        for (SuspendMessageStore store : STORES.values()) {
            try {
                store.settleAndFinish();
                log.info(String.format(SuspendConstants.LOG_STORE_DRAINED, store.getName()));
            } catch (Exception e) {
                log.error(String.format(SuspendConstants.LOG_OUTCOME_FAILED, store.getName(),
                        store.destroySequenceName(), "none"), e);
            }
        }
    }
}
