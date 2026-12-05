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

import java.util.Collections;
import java.util.List;
import java.util.concurrent.AbstractExecutorService;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;

final class TestExecutors {

    private TestExecutors() {
    }

    static ExecutorService direct() {
        return new CallerExecutor() {
            @Override
            public void execute(Runnable command) {
                command.run();
            }
        };
    }

    static ExecutorService gated(CountDownLatch latch) {
        ExecutorService single = Executors.newSingleThreadExecutor();
        return new CallerExecutor() {
            @Override
            public void execute(Runnable command) {
                single.execute(() -> {
                    try {
                        latch.await();
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        return;
                    }
                    command.run();
                });
            }

            @Override
            public void shutdown() {
                single.shutdown();
            }

            @Override
            public List<Runnable> shutdownNow() {
                return single.shutdownNow();
            }

            @Override
            public boolean awaitTermination(long timeout, TimeUnit unit) throws InterruptedException {
                return single.awaitTermination(timeout, unit);
            }
        };
    }

    static ExecutorService rejecting() {
        return new CallerExecutor() {
            @Override
            public void execute(Runnable command) {
                throw new RejectedExecutionException("rejected by the test executor");
            }
        };
    }

    private abstract static class CallerExecutor extends AbstractExecutorService {

        @Override
        public void shutdown() {
        }

        @Override
        public List<Runnable> shutdownNow() {
            return Collections.emptyList();
        }

        @Override
        public boolean isShutdown() {
            return false;
        }

        @Override
        public boolean isTerminated() {
            return false;
        }

        @Override
        public boolean awaitTermination(long timeout, TimeUnit unit) throws InterruptedException {
            return true;
        }
    }
}
