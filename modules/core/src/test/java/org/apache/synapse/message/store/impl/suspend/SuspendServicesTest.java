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
import org.apache.synapse.message.store.Constants;
import org.junit.After;
import org.junit.Test;

import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

public class SuspendServicesTest {

    @After
    public void withdraw() {
        SuspendServices.withdraw();
    }

    @Test
    public void snapshotIsOneObject() {
        assertNull(SuspendServices.snapshot());
        RecordingTable table = new RecordingTable();
        CallbackWriter writer = new CallbackWriter(table);
        SuspendServices.Services services = new SuspendServices.Services(table, writer, "default");

        SuspendServices.publish(services);

        SuspendServices.Services snapshot = SuspendServices.snapshot();
        assertSame(services, snapshot);
        assertSame(snapshot, SuspendServices.snapshot());
        assertEquals("default", snapshot.groupId());
        assertSame(table, snapshot.table());
        assertSame(writer, snapshot.writer());
    }

    @Test
    public void withdrawLeavesCapturedSnapshotUsable() throws Exception {
        RecordingTable table = new RecordingTable();
        long id = table.seed("S", "k1");
        SuspendServices.publish(new SuspendServices.Services(table, new CallbackWriter(table), "default"));
        SuspendServices.Services captured = SuspendServices.snapshot();

        SuspendServices.withdraw();

        assertNull(SuspendServices.snapshot());
        List<OpenEntry> open = captured.table().readOpen(0);
        assertEquals(1, open.size());
        assertEquals(id, open.get(0).id());
        assertEquals("S", open.get(0).storeName());
        assertEquals("k1", open.get(0).correlationKey());
        assertEquals(1, table.calls().size());
        assertEquals("readOpen 0", table.calls().get(0));
    }

    @Test
    public void overridesRefuseAdministration() {
        SuspendMessageStore store = new SuspendMessageStore();
        store.setName("S");
        ParkedEntry entry = new ParkedEntry("k1", null, 0);
        store.entries.put(entry.key(), entry);
        String producerMessage = String.format(SuspendConstants.MSG_PROCESSORS_UNSUPPORTED, "S");

        try {
            store.getProducer();
            fail("getProducer must throw");
        } catch (SynapseException e) {
            assertEquals(producerMessage, e.getMessage());
        }
        assertSame(entry, store.entries.get("k1"));

        try {
            store.getConsumer();
            fail("getConsumer must throw");
        } catch (SynapseException e) {
            assertEquals(producerMessage, e.getMessage());
        }
        assertSame(entry, store.entries.get("k1"));

        try {
            store.remove();
            fail("remove must throw");
        } catch (UnsupportedOperationException e) {
            assertEquals(administrative("remove"), e.getMessage());
        }
        assertSame(entry, store.entries.get("k1"));

        try {
            store.remove("k1");
            fail("remove by id must throw");
        } catch (UnsupportedOperationException e) {
            assertEquals(administrative("remove"), e.getMessage());
        }
        assertSame(entry, store.entries.get("k1"));

        try {
            store.clear();
            fail("clear must throw");
        } catch (UnsupportedOperationException e) {
            assertEquals(administrative("clear"), e.getMessage());
        }
        assertSame(entry, store.entries.get("k1"));

        assertNull(store.get(0));
        assertSame(entry, store.entries.get("k1"));

        assertNull(store.get("k1"));
        assertSame(entry, store.entries.get("k1"));

        assertTrue(store.getAll().isEmpty());
        assertSame(entry, store.entries.get("k1"));

        assertEquals(1, store.size());
        assertSame(entry, store.entries.get("k1"));

        assertEquals(Constants.SUSPEND_MS, store.getType());
        assertEquals(5, store.getType());
        assertSame(entry, store.entries.get("k1"));
    }

    private static String administrative(String operation) {
        return String.format(SuspendConstants.MSG_ADMIN_OPERATION_UNSUPPORTED, "S", operation);
    }
}
