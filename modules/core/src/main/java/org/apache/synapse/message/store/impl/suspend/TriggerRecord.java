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

import java.util.Map;

public final class TriggerRecord {

    private final long id;
    private final String groupId;
    private final String storeName;
    private final String correlationKey;
    private final String contentType;
    private final Map<String, String> headers;
    private final String payload;
    private final long createdAtMillis;

    public TriggerRecord(long id, String groupId, String storeName, String correlationKey, String contentType,
                         Map<String, String> headers, String payload, long createdAtMillis) {
        this.id = id;
        this.groupId = groupId;
        this.storeName = storeName;
        this.correlationKey = correlationKey;
        this.contentType = contentType;
        this.headers = headers;
        this.payload = payload;
        this.createdAtMillis = createdAtMillis;
    }

    public static TriggerRecord of(Trigger t, String groupId, String storeName, String key, long nowMillis) {
        return new TriggerRecord(0, groupId, storeName, key, t.contentType(), t.headers(), t.payload(), nowMillis);
    }

    public Trigger toTrigger() {
        return Trigger.of(payload, contentType, headers);
    }

    public long id() {
        return id;
    }

    public String groupId() {
        return groupId;
    }

    public String storeName() {
        return storeName;
    }

    public String correlationKey() {
        return correlationKey;
    }

    public String contentType() {
        return contentType;
    }

    public Map<String, String> headers() {
        return headers;
    }

    public String payload() {
        return payload;
    }

    public long createdAtMillis() {
        return createdAtMillis;
    }
}
