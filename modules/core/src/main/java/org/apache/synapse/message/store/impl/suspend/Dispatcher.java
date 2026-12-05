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

import java.util.concurrent.ExecutorService;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.Semaphore;

final class Dispatcher {

    enum Result { SUBMITTED, REVERTED, HANDED_OFF }

    private final ExecutorService executor;
    final Semaphore permits;

    Dispatcher(ExecutorService executor, int permits) {
        this.executor = executor;
        this.permits = new Semaphore(permits);
    }

    boolean trySubmit(Runnable job) {
        if (!tryReserve()) {
            return false;
        }
        return runReserved(job);
    }

    boolean tryReserve() {
        return permits.tryAcquire();
    }

    void release() {
        permits.release();
    }

    boolean runReserved(Runnable job) {
        try {
            executor.execute(() -> {
                try {
                    job.run();
                } finally {
                    release();
                }
            });
        } catch (RejectedExecutionException e) {
            release();
            return false;
        }
        return true;
    }

    void submitOrInline(Runnable job, Runnable beforeInline) {
        if (!trySubmit(job)) {
            beforeInline.run();
            job.run();
        }
    }
}
