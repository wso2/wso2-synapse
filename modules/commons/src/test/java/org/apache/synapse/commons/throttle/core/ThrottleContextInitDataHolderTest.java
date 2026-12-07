/*
 * Copyright (c) 2026, WSO2 LLC. (http://www.wso2.com).
 *
 * WSO2 LLC. licenses this file to you under the Apache License,
 * Version 2.0 (the "License"); you may not use this file except
 * in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing,
 * software distributed under the License is distributed on an
 * "AS IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY
 * KIND, either express or implied. See the License for the
 * specific language governing permissions and limitations
 * under the License.
 */
package org.apache.synapse.commons.throttle.core;

import junit.framework.TestCase;
import org.apache.axis2.context.ConfigurationContext;
import org.apache.axis2.engine.AxisConfiguration;
import org.apache.synapse.commons.throttle.core.impl.rolebase.RoleBaseThrottleConfiguration;
import org.apache.synapse.commons.throttle.core.impl.rolebase.RoleBaseThrottleContext;
import org.apache.synapse.commons.throttle.core.internal.ThrottleServiceDataHolder;

import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

/**
 * Tests that every {@link ThrottleContext} attached to a configuration context shares the
 * {@link ThrottleDataHolder} published there, including when the contexts are initialised concurrently.
 */
public class ThrottleContextInitDataHolderTest extends TestCase {

    private static final int THREADS = 16;
    private static final int ITERATIONS = 200;

    @Override
    protected void setUp() throws Exception {
        super.setUp();
        if (ThrottleServiceDataHolder.getInstance().getThrottleProperties() == null) {
            ThrottleServiceDataHolder.getInstance().setThrottleProperties(new ThrottleProperties());
        }
    }

    public void testConcurrentInitialisationSharesPublishedHolder() throws Exception {
        ExecutorService executor = Executors.newFixedThreadPool(THREADS);
        try {
            for (int iteration = 0; iteration < ITERATIONS; iteration++) {
                final ConfigurationContext configurationContext = newConfigurationContext();
                final CyclicBarrier barrier = new CyclicBarrier(THREADS);
                List<ThrottleContext> contexts = new ArrayList<ThrottleContext>();
                List<Future<?>> futures = new ArrayList<Future<?>>();
                for (int i = 0; i < THREADS; i++) {
                    final ThrottleContext context = newThrottleContext();
                    contexts.add(context);
                    futures.add(executor.submit(new java.util.concurrent.Callable<Void>() {
                        public Void call() throws Exception {
                            barrier.await(10, TimeUnit.SECONDS);
                            context.setConfigurationContext(configurationContext);
                            return null;
                        }
                    }));
                }
                for (Future<?> future : futures) {
                    future.get(30, TimeUnit.SECONDS);
                }

                Object published = configurationContext.getPropertyNonReplicable(ThrottleConstants.THROTTLE_INFO_KEY);
                assertNotNull("No ThrottleDataHolder was published in iteration " + iteration, published);
                for (ThrottleContext context : contexts) {
                    assertSame("A context holds a ThrottleDataHolder that is not the published one in iteration "
                            + iteration, published, getDataHolder(context));
                }
            }
        } finally {
            executor.shutdownNow();
        }
    }

    public void testExistingHolderIsAdopted() throws Exception {
        ConfigurationContext configurationContext = newConfigurationContext();
        ThrottleDataHolder existing = new ThrottleDataHolder();
        configurationContext.setNonReplicableProperty(ThrottleConstants.THROTTLE_INFO_KEY, existing);

        ThrottleContext context = newThrottleContext();
        context.setConfigurationContext(configurationContext);

        assertSame(existing, getDataHolder(context));
        assertSame(existing, configurationContext.getPropertyNonReplicable(ThrottleConstants.THROTTLE_INFO_KEY));
    }

    public void testRepeatedSetConfigurationContextKeepsHolder() throws Exception {
        ConfigurationContext configurationContext = newConfigurationContext();
        ThrottleContext context = newThrottleContext();
        context.setConfigurationContext(configurationContext);
        Object first = getDataHolder(context);

        context.setConfigurationContext(configurationContext);

        assertNotNull(first);
        assertSame(first, getDataHolder(context));
        assertSame(first, configurationContext.getPropertyNonReplicable(ThrottleConstants.THROTTLE_INFO_KEY));
    }

    public void testNullConfigurationContextLeavesHolderUnset() throws Exception {
        ThrottleContext context = newThrottleContext();
        context.setConfigurationContext(null);

        assertNull(getDataHolder(context));
    }

    private static ConfigurationContext newConfigurationContext() {
        return new ConfigurationContext(new AxisConfiguration());
    }

    private static ThrottleContext newThrottleContext() {
        return new RoleBaseThrottleContext(new RoleBaseThrottleConfiguration(), null);
    }

    private static Object getDataHolder(ThrottleContext context) throws Exception {
        Field field = ThrottleContext.class.getDeclaredField("dataHolder");
        field.setAccessible(true);
        return field.get(context);
    }
}
