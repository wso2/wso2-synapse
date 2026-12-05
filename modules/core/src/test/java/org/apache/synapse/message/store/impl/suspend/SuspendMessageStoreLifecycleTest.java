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

import org.apache.synapse.SynapseException;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

public class SuspendMessageStoreLifecycleTest {

    private static final String STORE = "S";

    private CountingEnvironment environment;
    private final List<SuspendMessageStore> stores = new ArrayList<>();

    @Before
    public void createEnvironment() throws Exception {
        environment = CountingEnvironment.create(TestExecutors.direct());
    }

    @After
    public void destroyStores() {
        for (SuspendMessageStore store : stores) {
            if (!store.destroyed) {
                store.destroy();
            }
        }
        SuspendServices.withdraw();
    }

    @Test
    public void initIncrementsCountOnceAndDestroyDecrements() {
        SuspendMessageStore store = store(STORE, parameters());

        store.init(environment);

        assertEquals(1, environment.count.get());
        assertTrue(store.countIncremented);

        store.destroy();

        assertEquals(0, environment.count.get());
    }

    @Test
    public void initRegistersStoreAndSchedulesSweep() {
        SuspendMessageStore store = store(STORE, parameters());

        store.init(environment);

        assertSame(store, SuspendServices.store(STORE));
        assertNotNull(store.dispatcher);
        assertNotNull(store.sweep);
        assertFalse(store.sweep.isDone());
        assertEquals(800, store.sweepIntervalMillis());

        store.destroy();

        assertNull(SuspendServices.store(STORE));
        assertTrue(store.sweep.isCancelled());
        assertTrue(store.draining);
        assertTrue(store.destroyed);
        assertTrue(store.earlyClosed);
    }

    @Test
    public void sweepIntervalIsClamped() {
        SuspendMessageStore store = store(STORE, parameters());

        store.timeoutMillis = 100;
        assertEquals(SuspendConstants.SWEEP_FLOOR_MILLIS, store.sweepIntervalMillis());
        store.timeoutMillis = 30000;
        assertEquals(3000, store.sweepIntervalMillis());
        store.timeoutMillis = 600000;
        assertEquals(SuspendConstants.SWEEP_CEILING_MILLIS, store.sweepIntervalMillis());
    }

    @Test
    public void missingParameterFailsBeforeCount() {
        assertInitFails(without(SuspendConstants.PARAM_CORRELATION_PROPERTY),
                missing(SuspendConstants.PARAM_CORRELATION_PROPERTY));
        assertInitFails(with(SuspendConstants.PARAM_CORRELATION_PROPERTY, "  "),
                missing(SuspendConstants.PARAM_CORRELATION_PROPERTY));
        assertInitFails(without(SuspendConstants.PARAM_TIMEOUT),
                positive(SuspendConstants.PARAM_TIMEOUT, null));
        assertInitFails(without(SuspendConstants.PARAM_ON_TIMEOUT), missing(SuspendConstants.PARAM_ON_TIMEOUT));
        assertInitFails(without(SuspendConstants.PARAM_ON_NOT_FOUND),
                missing(SuspendConstants.PARAM_ON_NOT_FOUND));
        assertInitFails(without(SuspendConstants.PARAM_MAX_ENTRIES),
                positive(SuspendConstants.PARAM_MAX_ENTRIES, null));
        assertInitFails(without(SuspendConstants.PARAM_GRACE), zeroOrPositive(SuspendConstants.PARAM_GRACE, null));
        assertInitFails(without(SuspendConstants.PARAM_HEADERS),
                "Suspending store [S] parameter [headers] must be one of keep or replace, got [null]");
        assertInitFails(without(SuspendConstants.PARAM_REGISTRY),
                "Suspending store [S] parameter [registry] must be one of database or none, got [null]");
    }

    @Test
    public void badHeadersFails() {
        assertInitFails(with(SuspendConstants.PARAM_HEADERS, "both"),
                "Suspending store [S] parameter [headers] must be one of keep or replace, got [both]");
    }

    @Test
    public void badRegistryFails() {
        assertInitFails(with(SuspendConstants.PARAM_REGISTRY, "coordination"),
                "Suspending store [S] parameter [registry] must be one of database or none, got [coordination]");
    }

    @Test
    public void storeNameOutsideAlphabetFails() {
        SuspendMessageStore store = store("My Store", parameters());
        try {
            store.init(environment);
            fail("init must throw");
        } catch (SynapseException e) {
            assertEquals("Suspending store [My Store] identifier [store name] with value [My Store] is outside "
                    + "the allowed alphabet", e.getMessage());
        }
        assertEquals(0, environment.count.get());
        assertFalse(store.countIncremented);
        assertNull(SuspendServices.store("My Store"));
        assertNull(store.sweep);
    }

    @Test
    public void numberOutsideItsRuleFails() {
        assertInitFails(with(SuspendConstants.PARAM_TIMEOUT, "0"), positive(SuspendConstants.PARAM_TIMEOUT, "0"));
        assertInitFails(with(SuspendConstants.PARAM_TIMEOUT, "8s"), positive(SuspendConstants.PARAM_TIMEOUT, "8s"));
        assertInitFails(with(SuspendConstants.PARAM_MAX_ENTRIES, "0"),
                positive(SuspendConstants.PARAM_MAX_ENTRIES, "0"));
        assertInitFails(with(SuspendConstants.PARAM_MAX_ENTRIES, "2147483648"),
                positive(SuspendConstants.PARAM_MAX_ENTRIES, "2147483648"));
    }

    @Test
    public void negativeGraceFails() {
        assertInitFails(with(SuspendConstants.PARAM_GRACE, "-1"), zeroOrPositive(SuspendConstants.PARAM_GRACE, "-1"));
    }

    @Test
    public void zeroGraceAndNoDestroySequencePass() {
        Map<String, Object> parameters = with(SuspendConstants.PARAM_GRACE, "0");
        parameters.remove(SuspendConstants.PARAM_ON_DESTROY);
        SuspendMessageStore store = store(STORE, parameters);

        store.init(environment);

        assertEquals(0, store.graceMillis);
        assertNull(store.onDestroySequence);
        assertEquals(1, environment.count.get());
    }

    @Test
    public void forbiddenOptionFails() {
        assertInitFails(with("store.producer.guaranteed.delivery.enable", "true"),
                notSupported("store.producer.guaranteed.delivery.enable"));
        assertInitFails(with("store.failover.message.store.name", "Failover"),
                notSupported("store.failover.message.store.name"));
    }

    @Test
    public void initReadsNoSnapshot() {
        assertNull(SuspendServices.snapshot());
        SuspendMessageStore store = store(STORE, parameters());

        store.init(environment);

        assertEquals(SuspendConstants.REGISTRY_DATABASE, store.registryMode);
        assertEquals("CORRELATION_ID", store.correlationProperty);
        assertEquals(8000, store.timeoutMillis);
        assertEquals("PendingTimeoutSeq", store.onTimeoutSequence);
        assertEquals("CallbackOrphanSeq", store.onNotFoundSequence);
        assertEquals("PendingDestroySeq", store.onDestroySequence);
        assertEquals(3000, store.maxEntries);
        assertEquals(2000, store.graceMillis);
        assertEquals(SuspendConstants.HEADERS_KEEP, store.headersMode);
        assertEquals(1, environment.count.get());
        assertSame(store, SuspendServices.store(STORE));
    }

    @Test
    public void destroyOfUninitialisedStoreDoesNotDecrement() {
        SuspendMessageStore never = store(STORE, parameters());

        never.destroy();

        assertEquals(0, environment.count.get());

        SuspendMessageStore failed = store(STORE, without(SuspendConstants.PARAM_ON_TIMEOUT));
        try {
            failed.init(environment);
            fail("init must throw");
        } catch (SynapseException e) {
            assertEquals(missing(SuspendConstants.PARAM_ON_TIMEOUT), e.getMessage());
        }

        failed.destroy();

        assertEquals(0, environment.count.get());
        assertFalse(failed.countIncremented);
    }

    @Test
    public void unregisterKeepsNewerInstance() {
        SuspendMessageStore older = store(STORE, parameters());
        SuspendMessageStore newer = store(STORE, parameters());
        older.init(environment);
        newer.init(environment);
        assertSame(newer, SuspendServices.store(STORE));

        older.destroy();

        assertSame(newer, SuspendServices.store(STORE));
        assertFalse(newer.sweep.isDone());
        assertEquals(1, environment.count.get());

        newer.destroy();

        assertNull(SuspendServices.store(STORE));
        assertEquals(0, environment.count.get());
    }

    private void assertInitFails(Map<String, Object> parameters, String message) {
        SuspendMessageStore store = store(STORE, parameters);
        try {
            store.init(environment);
            fail("init must throw, expected: " + message);
        } catch (SynapseException e) {
            assertEquals(message, e.getMessage());
        }
        assertEquals(0, environment.count.get());
        assertFalse(store.countIncremented);
        assertNull(SuspendServices.store(STORE));
        assertNull(store.sweep);
    }

    private SuspendMessageStore store(String name, Map<String, Object> parameters) {
        SuspendMessageStore store = new SuspendMessageStore();
        store.setName(name);
        store.setParameters(parameters);
        stores.add(store);
        return store;
    }

    private static Map<String, Object> parameters() {
        Map<String, Object> parameters = new HashMap<>();
        parameters.put(SuspendConstants.PARAM_CORRELATION_PROPERTY, Contexts.CORRELATION_PROPERTY);
        parameters.put(SuspendConstants.PARAM_TIMEOUT, "8000");
        parameters.put(SuspendConstants.PARAM_ON_TIMEOUT, "PendingTimeoutSeq");
        parameters.put(SuspendConstants.PARAM_ON_NOT_FOUND, "CallbackOrphanSeq");
        parameters.put(SuspendConstants.PARAM_ON_DESTROY, "PendingDestroySeq");
        parameters.put(SuspendConstants.PARAM_MAX_ENTRIES, "3000");
        parameters.put(SuspendConstants.PARAM_GRACE, "2000");
        parameters.put(SuspendConstants.PARAM_HEADERS, SuspendConstants.HEADERS_KEEP);
        parameters.put(SuspendConstants.PARAM_REGISTRY, SuspendConstants.REGISTRY_DATABASE);
        return parameters;
    }

    private static Map<String, Object> without(String name) {
        Map<String, Object> parameters = parameters();
        parameters.remove(name);
        return parameters;
    }

    private static Map<String, Object> with(String name, String value) {
        Map<String, Object> parameters = parameters();
        parameters.put(name, value);
        return parameters;
    }

    private static String missing(String name) {
        return String.format(SuspendConstants.MSG_REQUIRED_PARAMETER, STORE, name);
    }

    private static String positive(String name, String value) {
        return String.format(SuspendConstants.MSG_POSITIVE_PARAMETER, STORE, name, value);
    }

    private static String zeroOrPositive(String name, String value) {
        return String.format(SuspendConstants.MSG_NONNEGATIVE_PARAMETER, STORE, name, value);
    }

    private static String notSupported(String name) {
        return String.format(SuspendConstants.MSG_UNSUPPORTED_PARAMETER, STORE, name);
    }
}
