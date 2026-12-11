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

import org.apache.axis2.AxisFault;
import org.apache.commons.logging.Log;
import org.apache.commons.logging.LogFactory;
import org.apache.synapse.MessageContext;
import org.apache.synapse.SynapseConstants;
import org.apache.synapse.SynapseException;
import org.apache.synapse.continuation.ContinuationStackManager;
import org.apache.synapse.core.SynapseEnvironment;
import org.apache.synapse.core.axis2.Axis2MessageContext;
import org.apache.synapse.mediators.builtin.CallMediator;
import org.apache.synapse.mediators.eip.EIPConstants;
import org.apache.synapse.message.MessageConsumer;
import org.apache.synapse.message.MessageProducer;
import org.apache.synapse.message.store.AbstractMessageStore;
import org.apache.synapse.message.store.Constants;
import org.apache.synapse.transport.passthru.PassThroughConstants;
import org.apache.synapse.util.MessageHelper;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.ReentrantLock;

public class SuspendMessageStore extends AbstractMessageStore {

    private static final Log log = LogFactory.getLog(SuspendMessageStore.class);

    static final String AFTER_DRAIN_CHECK = "AFTER_DRAIN_CHECK";
    static final String AFTER_PUT = "AFTER_PUT";
    static final String AFTER_DRAIN_CLAIM = "AFTER_DRAIN_CLAIM";
    static final String BEFORE_SUBMIT = "BEFORE_SUBMIT";
    static final String BEFORE_REVERT = "BEFORE_REVERT";
    static final String BEFORE_EARLY_PUT = "BEFORE_EARLY_PUT";
    static final String SETTLE_PASS = "SETTLE_PASS";
    static final String SETTLE_FINAL = "SETTLE_FINAL";

    String correlationProperty;
    long timeoutMillis;
    String onTimeoutSequence;
    String onNotFoundSequence;
    String onDestroySequence;
    int maxEntries;
    long graceMillis;
    String headersMode;
    String registryMode;

    final ConcurrentHashMap<String, ParkedEntry> entries = new ConcurrentHashMap<>();
    final ConcurrentHashMap<String, EarlyEvent> earlyEvents = new ConcurrentHashMap<>();
    final AtomicInteger reservedEarlyEvents = new AtomicInteger(0);
    final ReentrantLock[] stripes = new ReentrantLock[SuspendConstants.STRIPES];
    final AtomicInteger reservedEntries = new AtomicInteger(0);
    final AtomicInteger activeJobs = new AtomicInteger(0);
    final AtomicInteger rejectedClaims = new AtomicInteger(0);
    volatile boolean draining;
    final Object handOffLock = new Object();
    boolean destroyed;
    volatile boolean earlyClosed;
    final ConcurrentLinkedQueue<ParkedEntry> destroyQueue = new ConcurrentLinkedQueue<>();
    ScheduledFuture<?> sweep;
    boolean countIncremented;
    Dispatcher dispatcher;
    StepHook stepHook = step -> { };

    public SuspendMessageStore() {
        for (int i = 0; i < stripes.length; i++) {
            stripes[i] = new ReentrantLock();
        }
    }

    @Override
    public MessageProducer getProducer() throws SynapseException {
        String message = String.format(SuspendConstants.MSG_PROCESSORS_UNSUPPORTED, getName());
        log.error(message);
        throw new SynapseException(message);
    }

    @Override
    public MessageConsumer getConsumer() throws SynapseException {
        String message = String.format(SuspendConstants.MSG_PROCESSORS_UNSUPPORTED, getName());
        log.error(message);
        throw new SynapseException(message);
    }

    @Override
    public MessageContext remove() throws NoSuchElementException {
        throw new UnsupportedOperationException(String.format(SuspendConstants.MSG_ADMIN_OPERATION_UNSUPPORTED,
                getName(), "remove"));
    }

    @Override
    public MessageContext remove(String messageID) {
        throw new UnsupportedOperationException(String.format(SuspendConstants.MSG_ADMIN_OPERATION_UNSUPPORTED,
                getName(), "remove"));
    }

    @Override
    public void clear() {
        throw new UnsupportedOperationException(String.format(SuspendConstants.MSG_ADMIN_OPERATION_UNSUPPORTED,
                getName(), "clear"));
    }

    @Override
    public MessageContext get(int index) {
        return null;
    }

    @Override
    public MessageContext get(String messageId) {
        return null;
    }

    @Override
    public List<MessageContext> getAll() {
        return Collections.emptyList();
    }

    @Override
    public int size() {
        return entries.size();
    }

    @Override
    public int getType() {
        return Constants.SUSPEND_MS;
    }

    @Override
    public void init(SynapseEnvironment se) {
        super.init(se);
        correlationProperty = requiredText(SuspendConstants.PARAM_CORRELATION_PROPERTY);
        timeoutMillis = number(SuspendConstants.PARAM_TIMEOUT, 1, Long.MAX_VALUE,
                SuspendConstants.MSG_POSITIVE_PARAMETER);
        onTimeoutSequence = requiredText(SuspendConstants.PARAM_ON_TIMEOUT);
        onNotFoundSequence = requiredText(SuspendConstants.PARAM_ON_NOT_FOUND);
        onDestroySequence = parameter(SuspendConstants.PARAM_ON_DESTROY);
        maxEntries = (int) number(SuspendConstants.PARAM_MAX_ENTRIES, 1, Integer.MAX_VALUE,
                SuspendConstants.MSG_POSITIVE_PARAMETER);
        graceMillis = number(SuspendConstants.PARAM_GRACE, 0, Long.MAX_VALUE,
                SuspendConstants.MSG_NONNEGATIVE_PARAMETER);
        headersMode = oneOf(SuspendConstants.PARAM_HEADERS, SuspendConstants.HEADERS_KEEP,
                SuspendConstants.HEADERS_REPLACE);
        registryMode = oneOf(SuspendConstants.PARAM_REGISTRY, SuspendConstants.REGISTRY_DATABASE,
                SuspendConstants.REGISTRY_NONE);
        forbid("store.producer.guaranteed.delivery.enable");
        forbid("store.failover.message.store.name");
        if (!SuspendConstants.IDENTIFIER_PATTERN.matcher(getName()).matches()) {
            throw new SynapseException(String.format(SuspendConstants.MSG_INVALID_STORE_IDENTIFIER, getName(),
                    "store name", getName()));
        }

        dispatcher = SuspendServices.dispatcher(se);
        SuspendServices.registerStore(getName(), this);
        sweep = SuspendServices.scheduler().schedule(this::sweep, sweepIntervalMillis());
        se.updateCallMediatorCount(true);
        countIncremented = true;
        log.info(String.format(SuspendConstants.LOG_STORE_INITIALISED, getName(), registryMode, timeoutMillis));
    }

    @Override
    public void destroy() {
        if (sweep != null) {
            sweep.cancel(false);
        }
        settleAndFinish();
        List<ParkedEntry> polled = new ArrayList<>();
        synchronized (handOffLock) {
            ParkedEntry entry;
            while ((entry = destroyQueue.poll()) != null) {
                polled.add(entry);
            }
            destroyed = true;
        }
        for (ParkedEntry entry : polled) {
            finish(entry);
        }
        earlyClosed = true;
        for (ReentrantLock stripe : stripes) {
            stripe.lock();
            stripe.unlock();
        }
        for (String key : earlyEvents.keySet()) {
            EarlyEvent event = takeEarly(key, null);
            if (event != null) {
                runOrphan(key, event.trigger(), SuspendConstants.REASON_STORE_GONE);
            }
        }
        SuspendServices.unregisterStore(getName(), this);
        SuspendServices.releaseScheduler();
        if (countIncremented) {
            synapseEnvironment.updateCallMediatorCount(false);
        }
        super.destroy();
    }

    String parameter(String name) {
        Object value = parameters.get(name);
        return value == null ? null : value.toString();
    }

    String requiredText(String name) {
        String value = parameter(name);
        if (value == null || value.trim().isEmpty()) {
            throw new SynapseException(String.format(SuspendConstants.MSG_REQUIRED_PARAMETER, getName(), name));
        }
        return value;
    }

    long number(String name, long minimum, long maximum, String message) {
        String value = parameter(name);
        try {
            long number = Long.parseLong(value);
            if (number >= minimum && number <= maximum) {
                return number;
            }
        } catch (NumberFormatException e) {
            // falls to the message below
        }
        throw new SynapseException(String.format(message, getName(), name, value));
    }

    String oneOf(String name, String first, String second) {
        String value = parameter(name);
        if (!first.equals(value) && !second.equals(value)) {
            throw new SynapseException(String.format(SuspendConstants.MSG_INVALID_PARAMETER_VALUE, getName(), name,
                    first + " or " + second, value));
        }
        return value;
    }

    void forbid(String name) {
        if (parameters.get(name) != null) {
            throw new SynapseException(String.format(SuspendConstants.MSG_UNSUPPORTED_PARAMETER, getName(), name));
        }
    }

    public boolean suspend(MessageContext synCtx, int mediatorPosition) {
        String key = readKey(synCtx);
        checkStack(synCtx);
        if (draining) {
            refuse(synCtx, key, "store draining", String.format(SuspendConstants.MSG_STORE_DRAINING, getName()), 503);
        }
        stepHook.at(AFTER_DRAIN_CHECK);
        if (usesDatabase() && SuspendServices.snapshot() == null) {
            refuse(synCtx, key, "registry failure", String.format(SuspendConstants.MSG_REGISTRY_UNAVAILABLE,
                    getName(), SuspendServices.unavailableCause()), 503);
        }
        if (reservedEntries.incrementAndGet() > maxEntries) {
            reservedEntries.decrementAndGet();
            refuse(synCtx, key, "capacity reached", String.format(SuspendConstants.MSG_STORE_FULL, getName(),
                    maxEntries), 503);
        }
        ParkedEntry entry;
        try {
            synCtx.getEnvelope().buildWithAttachments();
            synCtx.setProperty(SynapseConstants.CONTINUATION_CALL, true);
            ContinuationStackManager.updateSeqContinuationState(synCtx, mediatorPosition);
            org.apache.axis2.context.MessageContext axis2 = ((Axis2MessageContext) synCtx).getAxis2MessageContext();
            if (axis2 != null && axis2.getOperationContext() != null) {
                axis2.getOperationContext().setProperty(
                        org.apache.axis2.Constants.RESPONSE_WRITTEN, "SKIP");
            }
            entry = new ParkedEntry(key, copyForParking(synCtx),
                    System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMillis));
        } catch (Exception e) {
            reservedEntries.decrementAndGet();
            clearAccepted(synCtx);
            synCtx.setProperty(SynapseConstants.ERROR_MESSAGE, e.getMessage());
            throw new SynapseException(e.getMessage(), e);
        }
        if (entries.putIfAbsent(key, entry) != null) {
            reservedEntries.decrementAndGet();
            refuse(synCtx, key, "duplicate key", String.format(SuspendConstants.MSG_DUPLICATE_KEY, getName(), key),
                    null);
        }
        stepHook.at(AFTER_PUT);
        if (draining) {
            if (entry.toClaimedFromRegistering()) {
                stepHook.at(AFTER_DRAIN_CLAIM);
                // A destroy can take this entry at its bound. Then the destroy answers the client.
                if (entry.startOnce()) {
                    detach(entry);
                    refuse(synCtx, key, "store draining", String.format(SuspendConstants.MSG_STORE_DRAINING,
                            getName()), 503);
                }
            }
            return false;
        }
        if (usesDatabase()) {
            if (entry.toReady() && log.isDebugEnabled()) {
                log.debug("Suspending store [" + getName() + "] parked key [" + key + "]");
            }
        } else {
            readyLocal(entry);
        }
        return false;
    }

    /**
     * The thread that parks a message is not done with it when the store returns. The engine and the
     * transport still finish their work on it. A callback can come in that time and continue the flow
     * on another thread. So the store parks a copy that only the resumed flow uses, and the request
     * message is left to the thread that brought it. The copy keeps the message id and the
     * correlation id of the request. The clone helper leaves out the From address, the FaultTo address
     * and the RelatesTo values, so the store sets these three on the copy from the request. A blocking call
     * leaves its source and target flags on the message, and the resume would apply that call again over
     * the callback, so the copy carries no such flag.
     */
    private MessageContext copyForParking(MessageContext synCtx) throws AxisFault {
        MessageContext copy = MessageHelper.cloneMessageContext(synCtx, true, true, true, false);
        if (synCtx.getProperty(EIPConstants.AGGREGATE_CORRELATION) == null) {
            copy.getPropertyKeySet().remove(EIPConstants.AGGREGATE_CORRELATION);
        }
        copy.getPropertyKeySet().remove(CallMediator.IS_SOURCE_AVAILABLE);
        copy.getPropertyKeySet().remove(CallMediator.IS_TARGET_AVAILABLE);
        org.apache.axis2.context.MessageContext request = ((Axis2MessageContext) synCtx).getAxis2MessageContext();
        ((Axis2MessageContext) copy).getAxis2MessageContext().setMessageID(request.getMessageID());
        copy.setFrom(synCtx.getFrom());
        copy.setFaultTo(synCtx.getFaultTo());
        copy.setRelatesTo(request.getRelationships());
        return copy;
    }

    public void resume(MessageContext triggering) {
        String key = readKey(triggering);
        SuspendServices.Services services = null;
        if (usesDatabase()) {
            services = SuspendServices.snapshot();
            if (services == null) {
                refuse(triggering, key, "registry failure", String.format(SuspendConstants.MSG_REGISTRY_UNAVAILABLE,
                        getName(), SuspendServices.unavailableCause()), null);
            }
        }
        Trigger trigger;
        try {
            trigger = Trigger.from(triggering, key, SuspendServices.maxTriggerBytes());
        } catch (RuntimeException e) {
            clearAccepted(triggering);
            throw e;
        }
        if (SuspendConstants.REGISTRY_NONE.equals(registryMode)) {
            claimLocalNone(key, trigger);
            return;
        }
        ParkedEntry entry = entries.get(key);
        if (entry != null && entry.toClaimed()) {
            if (log.isDebugEnabled()) {
                log.debug("Suspending store [" + getName() + "] resumed key [" + key + "] locally");
            }
            dispatchClaimed(entry, trigger);
            return;
        }
        // Every callback that did not claim a READY flow here is written, also when this node holds the key
        // in a claimed entry. That claim can still be put back, and then the next tick takes the entry.
        TriggerRecord record = TriggerRecord.of(trigger, services.groupId(), getName(), key,
                System.currentTimeMillis());
        try {
            services.writer().insert(record, SuspendServices.writeWaitMillis());
        } catch (SuspendRegistryException e) {
            refuse(triggering, key, "registry failure", String.format(SuspendConstants.MSG_CALLBACK_NOT_KEPT,
                    getName(), key, e.getMessage()), null);
        }
    }

    public void startDraining() {
        synchronized (handOffLock) {
            draining = true;
        }
        log.info(String.format(SuspendConstants.LOG_STORE_DRAINING, getName(), activeCount()));
    }

    public int activeCount() {
        return entries.size() + activeJobs.get();
    }

    public void settleAndFinish() {
        synchronized (handOffLock) {
            draining = true;
        }
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(
                (usesDatabase() ? SuspendConstants.CLAIM_WAIT_MILLIS : 0) + SuspendConstants.SETTLE_MARGIN_MILLIS);
        ParkedEntry handed;
        while (true) {
            for (ParkedEntry entry : entries.values()) {
                if (entry.toClaimed()) {
                    finish(entry);
                }
            }
            while ((handed = destroyQueue.poll()) != null) {
                finish(handed);
            }
            stepHook.at(SETTLE_PASS);
            if (entries.isEmpty() || System.nanoTime() - deadline > 0) {
                break;
            }
            try {
                Thread.sleep(SuspendConstants.SETTLE_POLL_MILLIS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            }
        }
        stepHook.at(SETTLE_FINAL);
        // At the bound the destroy takes every entry that is left. finish wins the start of an entry whose
        // run has not started, so a job that still waits in the executor runs nothing.
        for (ParkedEntry entry : entries.values()) {
            finish(entry);
        }
        while ((handed = destroyQueue.poll()) != null) {
            finish(handed);
        }
    }

    long sweepIntervalMillis() {
        long interval = timeoutMillis / SuspendConstants.SWEEP_DIVISOR;
        return Math.max(SuspendConstants.SWEEP_FLOOR_MILLIS,
                Math.min(SuspendConstants.SWEEP_CEILING_MILLIS, interval));
    }

    String readKey(MessageContext synCtx) {
        Object value = synCtx.getProperty(correlationProperty);
        String key = value == null ? null : value.toString();
        if (key == null || key.trim().isEmpty()) {
            refuse(synCtx, key, "key missing", String.format(SuspendConstants.MSG_INVALID_CORRELATION_KEY,
                    getName(), correlationProperty), null);
        }
        if (!SuspendConstants.IDENTIFIER_PATTERN.matcher(key).matches()) {
            refuse(synCtx, key, "key invalid", String.format(SuspendConstants.MSG_INVALID_CORRELATION_KEY,
                    getName(), correlationProperty), null);
        }
        return key;
    }

    void checkStack(MessageContext synCtx) {
        if (synCtx.getContinuationStateStack().isEmpty()) {
            String key = readKey(synCtx);
            refuse(synCtx, key, "empty continuation stack", String.format(SuspendConstants.MSG_CONTINUATION_REQUIRED,
                    getName(), key), null);
        }
    }

    void refuse(MessageContext synCtx, String key, String reason, String message, Integer status) {
        synCtx.setProperty(SynapseConstants.ERROR_MESSAGE, message);
        clearAccepted(synCtx);
        if (status != null) {
            ((Axis2MessageContext) synCtx).getAxis2MessageContext().setProperty(SynapseConstants.HTTP_SC, status);
        }
        if ("registry failure".equals(reason)) {
            log.error(message);
        }
        log.warn(String.format(SuspendConstants.LOG_SUSPEND_REFUSED, getName(), key, reason));
        throw new SynapseException(message);
    }

    /**
     * A backend call that answered 202 leaves the accepted flag on the message. The transport then
     * answers 202 whatever status a fault handler sets. A message the store did not take must not
     * be answered as accepted.
     */
    private void clearAccepted(MessageContext synCtx) {
        ((Axis2MessageContext) synCtx).getAxis2MessageContext().setProperty(PassThroughConstants.SC_ACCEPTED, false);
    }

    void readyLocal(ParkedEntry entry) {
        String key = entry.key();
        EarlyEvent event;
        boolean won;
        stripe(key).lock();
        try {
            event = takeEarly(key, null);
            if (event == null) {
                if (entry.toReady() && log.isDebugEnabled()) {
                    log.debug("Suspending store [" + getName() + "] parked key [" + key + "]");
                }
                return;
            }
            won = entry.toClaimedFromRegistering();
        } finally {
            stripe(key).unlock();
        }
        if (won) {
            if (log.isDebugEnabled()) {
                log.debug("Suspending store [" + getName() + "] claimed an early callback for key [" + key
                        + "] from memory");
            }
            dispatchClaimed(entry, event.trigger());
        } else {
            runOrphan(key, event.trigger(), SuspendConstants.REASON_STORE_GONE);
        }
    }

    EarlyEvent takeEarly(String key, EarlyEvent expected) {
        stripe(key).lock();
        try {
            EarlyEvent removed = expected == null ? earlyEvents.remove(key)
                    : (earlyEvents.remove(key, expected) ? expected : null);
            if (removed != null) {
                reservedEarlyEvents.decrementAndGet();
            }
            return removed;
        } finally {
            stripe(key).unlock();
        }
    }

    SynapseEnvironment environment() {
        return synapseEnvironment;
    }

    ReentrantLock stripe(String key) {
        return stripes[(key.hashCode() & Integer.MAX_VALUE) % stripes.length];
    }

    void detach(ParkedEntry entry) {
        if (entry.detachOnce()) {
            entries.remove(entry.key(), entry);
            releaseSlot(entry);
        }
    }

    void releaseSlot(ParkedEntry entry) {
        if (entry.releaseSlotOnce()) {
            reservedEntries.decrementAndGet();
        }
    }

    Dispatcher.Result dispatchClaimed(ParkedEntry entry, Trigger trigger) {
        activeJobs.incrementAndGet();
        ResumeJob job = new ResumeJob(this, entry, trigger);
        stepHook.at(BEFORE_SUBMIT);
        dispatcher.submitOrInline(job, () -> log.warn(String.format(SuspendConstants.LOG_DISPATCH_INLINE,
                getName(), entry.key())));
        return Dispatcher.Result.SUBMITTED;
    }

    Dispatcher.Result revertOrHandOff(ParkedEntry entry, boolean noPermit) {
        stepHook.at(BEFORE_REVERT);
        synchronized (handOffLock) {
            if (!destroyed) {
                if (draining) {
                    destroyQueue.add(entry);
                    log.info(String.format(SuspendConstants.LOG_DESTROY_HANDOFF, getName(), entry.key()));
                    return Dispatcher.Result.HANDED_OFF;
                }
                entry.backToReady();
                if (noPermit) {
                    rejectedClaims.incrementAndGet();
                    if (log.isDebugEnabled()) {
                        log.debug(String.format(SuspendConstants.LOG_DISPATCH_RETRY, getName(), entry.key()));
                    }
                }
                return Dispatcher.Result.REVERTED;
            }
        }
        detach(entry);
        log.error(String.format(SuspendConstants.LOG_LATE_DESTROY_HANDOFF, getName(), entry.key()));
        return Dispatcher.Result.HANDED_OFF;
    }

    void claimLocalNone(String key, Trigger trigger) {
        ParkedEntry claimed = null;
        String orphanReason = null;
        stripe(key).lock();
        try {
            ParkedEntry entry = entries.get(key);
            if (entry != null && entry.toClaimed()) {
                claimed = entry;
            } else if (entry != null && entry.state() == State.CLAIMED) {
                orphanReason = SuspendConstants.REASON_DUPLICATE;
            } else {
                if (earlyClosed) {
                    orphanReason = SuspendConstants.REASON_STORE_GONE;
                } else if (earlyEvents.containsKey(key)) {
                    orphanReason = SuspendConstants.REASON_DUPLICATE;
                } else if (reservedEarlyEvents.incrementAndGet() > maxEntries) {
                    reservedEarlyEvents.decrementAndGet();
                    orphanReason = SuspendConstants.REASON_NOT_FOUND;
                } else {
                    stepHook.at(BEFORE_EARLY_PUT);
                    earlyEvents.put(key, new EarlyEvent(trigger,
                            System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(graceMillis)));
                    if (log.isDebugEnabled()) {
                        log.debug("Suspending store [" + getName() + "] kept an early callback for key [" + key
                                + "] in memory");
                    }
                }
            }
        } finally {
            stripe(key).unlock();
        }
        if (claimed != null) {
            if (log.isDebugEnabled()) {
                log.debug("Suspending store [" + getName() + "] resumed key [" + key + "] locally");
            }
            dispatchClaimed(claimed, trigger);
        } else if (orphanReason != null) {
            runOrphan(key, trigger, orphanReason);
        }
    }

    void runOrphan(String key, Trigger trigger, String reason) {
        try {
            MessageContext context = OrphanContextFactory.create(synapseEnvironment, trigger, getName(), key,
                    correlationProperty, reason);
            OutcomeRunner.run(OutcomeRunner.Mode.ORPHAN, context, this, key);
        } catch (Exception e) {
            log.error(String.format(SuspendConstants.LOG_OUTCOME_FAILED, getName(), onNotFoundSequence, key), e);
        }
    }

    void sweep() {
        try {
            long nowNanos = System.nanoTime();
            for (ParkedEntry entry : entries.values()) {
                if (entry.state() == State.READY && entry.isExpired(nowNanos) && entry.toClaimed()) {
                    activeJobs.incrementAndGet();
                    if (!dispatcher.trySubmit(new OutcomeJob(this, entry))) {
                        activeJobs.decrementAndGet();
                        revertOrHandOff(entry, true);
                    }
                }
            }
            int count = rejectedClaims.getAndSet(0);
            if (count > 0) {
                log.warn(String.format(SuspendConstants.LOG_DISPATCH_RETRY_COUNT, getName(), count));
            }
            if (SuspendConstants.REGISTRY_NONE.equals(registryMode)) {
                for (Map.Entry<String, EarlyEvent> waiting : earlyEvents.entrySet()) {
                    EarlyEvent event = waiting.getValue();
                    if (event.expiresAtNanos() < nowNanos) {
                        dispatcher.trySubmit(new EarlyExpiryJob(this, waiting.getKey(), event));
                    }
                }
            }
        } catch (Exception e) {
            if (Thread.currentThread().isInterrupted()) {
                return;
            }
            log.warn(String.format(SuspendConstants.LOG_SWEEP_FAILED, getName(), e.getMessage()));
        }
    }

    boolean usesDatabase() {
        return SuspendConstants.REGISTRY_DATABASE.equals(registryMode);
    }

    ParkedEntry claimForPoll(String key) {
        ParkedEntry entry = entries.get(key);
        return entry != null && entry.toClaimed() ? entry : null;
    }

    /**
     * Called by the poll with a reserved permit after the entry was deleted with the count 1. The poll
     * never runs a flow itself. When the executor refuses the job the callback is lost.
     */
    void resumeClaimed(ParkedEntry entry, Trigger trigger) {
        boolean gone;
        synchronized (handOffLock) {
            gone = destroyed;
        }
        if (gone) {
            detach(entry);
            dispatcher.release();
            log.error(String.format(SuspendConstants.LOG_LATE_DESTROY_HANDOFF, getName(), entry.key()));
            return;
        }
        activeJobs.incrementAndGet();
        if (!dispatcher.runReserved(new ResumeJob(this, entry, trigger))) {
            activeJobs.decrementAndGet();
            log.fatal(String.format(SuspendConstants.LOG_CALLBACK_LOST, getName(), entry.key()));
            revertOrHandOff(entry, false);
        }
    }

    void expire(TriggerRecord record) {
        if (!dispatcher.runReserved(new OrphanJob(record, SuspendConstants.REASON_EXPIRED_EVENT))) {
            log.fatal(String.format(SuspendConstants.LOG_CALLBACK_LOST, getName(), record.correlationKey()));
        }
    }

    long graceNanos() {
        return TimeUnit.MILLISECONDS.toNanos(graceMillis);
    }

    void finish(ParkedEntry entry) {
        if (!entry.startOnce()) {
            return;
        }
        detach(entry);
        try {
            OutcomeRunner.run(OutcomeRunner.Mode.DESTROY, entry.context(), this, entry.key());
        } catch (Exception e) {
            log.error(String.format(SuspendConstants.LOG_OUTCOME_FAILED, getName(), destroySequenceName(),
                    entry.key()), e);
        }
    }

    String destroySequenceName() {
        if (onDestroySequence != null && !onDestroySequence.trim().isEmpty()) {
            return onDestroySequence;
        }
        return onTimeoutSequence;
    }
}
