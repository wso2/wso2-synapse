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

import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

public final class ParkedEntry {

    private final String key;
    private final MessageContext context;
    private final long expiresAtNanos;
    private final AtomicReference<State> state = new AtomicReference<>(State.REGISTERING);
    private final AtomicBoolean slotReleased = new AtomicBoolean(false);
    private final AtomicBoolean detached = new AtomicBoolean(false);
    private final AtomicBoolean started = new AtomicBoolean(false);

    ParkedEntry(String key, MessageContext context, long expiresAtNanos) {
        this.key = key;
        this.context = context;
        this.expiresAtNanos = expiresAtNanos;
    }

    public String key() {
        return key;
    }

    public MessageContext context() {
        return context;
    }

    public long expiresAtNanos() {
        return expiresAtNanos;
    }

    public State state() {
        return state.get();
    }

    boolean toReady() {
        return state.compareAndSet(State.REGISTERING, State.READY);
    }

    boolean toClaimed() {
        return state.compareAndSet(State.READY, State.CLAIMED);
    }

    boolean toClaimedFromRegistering() {
        return state.compareAndSet(State.REGISTERING, State.CLAIMED);
    }

    boolean backToReady() {
        return state.compareAndSet(State.CLAIMED, State.READY);
    }

    boolean isExpired(long nowNanos) {
        return nowNanos - expiresAtNanos > 0;
    }

    boolean releaseSlotOnce() {
        return slotReleased.compareAndSet(false, true);
    }

    boolean detachOnce() {
        return detached.compareAndSet(false, true);
    }

    // A claim can be put back, the start of a run cannot. A resume, a timeout, a destroy and the refusal of a
    // suspend that meets the drain each begin here, and only the one that gets true goes on.
    boolean startOnce() {
        return started.compareAndSet(false, true);
    }
}
