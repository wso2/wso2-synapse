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

import org.apache.axis2.context.ConfigurationContext;
import org.apache.synapse.MessageContext;
import org.apache.synapse.config.SynapseConfiguration;
import org.apache.synapse.core.axis2.Axis2SynapseEnvironment;
import org.apache.synapse.mediators.TestUtils;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;

final class CountingEnvironment extends Axis2SynapseEnvironment {

    final AtomicInteger count = new AtomicInteger(0);
    final List<MessageContext> injected = new CopyOnWriteArrayList<>();
    private final ExecutorService executor;
    volatile Consumer<MessageContext> onInject = context -> { };

    private CountingEnvironment(ConfigurationContext configurationContext, SynapseConfiguration configuration,
                                ExecutorService executor) {
        super(configurationContext, configuration);
        this.executor = executor;
    }

    static CountingEnvironment create(ExecutorService executor) throws Exception {
        MessageContext context = TestUtils.getTestContext("<a/>");
        return new CountingEnvironment(
                ((Axis2SynapseEnvironment) context.getEnvironment()).getAxis2ConfigurationContext(),
                context.getConfiguration(), executor);
    }

    @Override
    public synchronized void updateCallMediatorCount(boolean isIncrement) {
        if (isIncrement) {
            count.incrementAndGet();
        } else {
            count.decrementAndGet();
        }
    }

    @Override
    public ExecutorService getExecutorService() {
        return executor;
    }

    @Override
    public boolean injectMessage(MessageContext synCtx) {
        injected.add(synCtx);
        onInject.accept(synCtx);
        return true;
    }
}
