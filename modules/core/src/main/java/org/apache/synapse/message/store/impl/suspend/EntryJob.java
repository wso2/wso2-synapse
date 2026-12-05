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

abstract class EntryJob implements Runnable {

    private static final Log log = LogFactory.getLog(EntryJob.class);

    private final SuspendMessageStore store;
    private final ParkedEntry entry;

    EntryJob(SuspendMessageStore store, ParkedEntry entry) {
        this.store = store;
        this.entry = entry;
    }

    SuspendMessageStore store() {
        return store;
    }

    ParkedEntry entry() {
        return entry;
    }

    public final void run() {
        // A destroy that won the start of the entry while this job waited runs the destroy sequence on it.
        // Then this job runs nothing on the message.
        if (!entry.startOnce()) {
            store.activeJobs.decrementAndGet();
            return;
        }
        store.detach(entry);
        try {
            body();
        } catch (Throwable failure) {
            onFailure(failure);
        } finally {
            store.activeJobs.decrementAndGet();
        }
    }

    abstract void body() throws Exception;

    void onFailure(Throwable failure) {
        log.error(String.format(SuspendConstants.LOG_OUTCOME_FAILED, store.getName(), store.onTimeoutSequence,
                entry.key()), failure);
    }
}
