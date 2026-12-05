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

import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public class ParkedEntryTest {

    @Test
    public void transitionsFromRegistering() {
        ParkedEntry entry = new ParkedEntry("k1", null, 1000);
        assertEquals(State.REGISTERING, entry.state());
        assertEquals("k1", entry.key());
        assertEquals(1000, entry.expiresAtNanos());

        assertTrue(entry.toReady());
        assertFalse(entry.toReady());
        assertEquals(State.READY, entry.state());

        assertFalse(entry.toClaimedFromRegistering());

        assertTrue(entry.toClaimed());
        assertFalse(entry.toClaimed());
        assertEquals(State.CLAIMED, entry.state());

        assertTrue(entry.backToReady());
        assertFalse(entry.backToReady());
        assertTrue(entry.toClaimed());

        assertFalse(entry.isExpired(999));
        assertFalse(entry.isExpired(1000));
        assertTrue(entry.isExpired(1001));

        assertTrue(entry.releaseSlotOnce());
        assertFalse(entry.releaseSlotOnce());
        assertTrue(entry.detachOnce());
        assertFalse(entry.detachOnce());
    }

    @Test
    public void startOnceGivesTrueOnlyOnTheFirstCall() {
        ParkedEntry entry = new ParkedEntry("k1", null, 1000);

        assertTrue(entry.startOnce());
        for (int i = 0; i < 5; i++) {
            assertFalse(entry.startOnce());
        }
    }
}
