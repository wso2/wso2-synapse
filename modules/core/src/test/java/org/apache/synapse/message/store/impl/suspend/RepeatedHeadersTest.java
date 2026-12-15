/*
 * Copyright (c) 2026, Choreo Labs LLC. (https://choreolabs.com).
 *
 * Choreo Labs licenses this file to you under the Apache License,
 * Version 2.0 (the "License"); you may not use this file except
 * in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing,
 * software distributed under the License is distributed on an
 * "AS IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY
 * KIND, either express or implied.  See the License for the
 * specific language governing permissions and limitations
 * under the License.
 */

package org.apache.synapse.message.store.impl.suspend;

import org.apache.commons.collections.map.MultiValueMap;
import org.apache.synapse.Mediator;
import org.apache.synapse.MessageContext;
import org.apache.synapse.message.store.impl.suspend.PayloadMatrix.Flow;
import org.apache.synapse.message.store.impl.suspend.PayloadMatrix.Seen;
import org.apache.synapse.transport.nhttp.NhttpConstants;
import org.junit.After;
import org.junit.Test;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

/**
 * The transport keeps the first value of a header in the transport headers and every later value of the
 * same header in a map of its own, and it sends both maps. The parked request here has a header three times
 * and the callback has another header twice. Only the first value of a repeated callback header is carried.
 */
public class RepeatedHeadersTest {

    private Flow flow;
    private CallbackWriter writer;
    private RecordingTable table;

    @After
    public void cleanUp() {
        if (flow != null) {
            flow.destroy();
        }
        if (writer != null) {
            writer.stop();
        }
        SuspendServices.withdraw();
    }

    @Test
    public void replaceOnTheLocalPathSendsNothingOfTheParkedHeaders() throws Exception {
        assertOnlyCallbackHeaders(resume(SuspendConstants.HEADERS_REPLACE, false));
    }

    @Test
    public void replaceThroughTheTableSendsNothingOfTheParkedHeaders() throws Exception {
        assertOnlyCallbackHeaders(resume(SuspendConstants.HEADERS_REPLACE, true));
    }

    @Test
    public void keepOnTheLocalPathLeavesBothMapsOfTheParkedMessage() throws Exception {
        assertParkedHeaders(resume(SuspendConstants.HEADERS_KEEP, false));
    }

    @Test
    public void keepThroughTheTableLeavesBothMapsOfTheParkedMessage() throws Exception {
        assertParkedHeaders(resume(SuspendConstants.HEADERS_KEEP, true));
    }

    @Test
    public void keepOnTheLocalPathDropsARepeatedConnectionAndKeepsOtherRepeatedValues() throws Exception {
        assertReservedNamesDropped(false);
    }

    @Test
    public void keepThroughTheTableDropsARepeatedConnectionAndKeepsOtherRepeatedValues() throws Exception {
        assertReservedNamesDropped(true);
    }

    @Test
    public void notFoundMessageHasNoMapOfRepeatedValues() throws Exception {
        flow = new Flow(Collections.<Mediator>emptyList(), SuspendConstants.HEADERS_REPLACE,
                SuspendConstants.REGISTRY_NONE, 60000, 0);
        Flow.storeMediator(SuspendConstants.ACTION_RESUME).mediate(callback());
        Thread.sleep(5);
        flow.store.sweep();

        assertEquals(1, flow.notFound.size());
        Seen seen = flow.notFound.get(0);
        assertEquals("callback-a", seen.headers.get("X-Two"));
        assertNull("no map of repeated values", seen.excessHeaders);
    }

    private static void assertOnlyCallbackHeaders(Seen seen) {
        assertEquals("callback-a", seen.headers.get("X-Two"));
        assertFalse(seen.headers.containsKey("X-Multi"));
        assertFalse(seen.headers.containsKey(PayloadMatrix.PARKED_HEADER));
        assertNull("the repeated values of the parked message are gone", seen.excessHeaders);
        assertFalse("only the first value of a repeated callback header is carried",
                seen.headers.containsValue("callback-b"));
    }

    private static void assertParkedHeaders(Seen seen) {
        assertEquals("parked-a", seen.headers.get("X-Multi"));
        assertEquals("p1", seen.headers.get(PayloadMatrix.PARKED_HEADER));
        assertFalse(seen.headers.containsKey("X-Two"));
        Map<String, List<String>> excess = new HashMap<>();
        excess.put("X-Multi", Arrays.asList("parked-b", "parked-c"));
        assertEquals(excess, seen.excessHeaders);
    }

    /**
     * The parked request has Connection twice, Content-Type twice (the second in lower case) and X-Multi three
     * times. With keep, the names the store sets or removes in the main map are gone from both maps, every other
     * repeated value is kept, and the map of the parked request is not changed.
     */
    private void assertReservedNamesDropped(boolean throughTable) throws Exception {
        String registry = SuspendConstants.REGISTRY_NONE;
        if (throughTable) {
            table = new RecordingTable();
            writer = new CallbackWriter(table);
            writer.start();
            SuspendServices.publish(new SuspendServices.Services(table, writer, PayloadMatrix.GROUP));
            registry = SuspendConstants.REGISTRY_DATABASE;
        }
        flow = new Flow(Collections.<Mediator>emptyList(), SuspendConstants.HEADERS_KEEP, registry, 60000, 2000);
        Map<?, ?> parkedRepeated = repeated("X-Multi", "parked-b", "parked-c");
        ((MultiValueMap) parkedRepeated).put("Connection", "close");
        ((MultiValueMap) parkedRepeated).put("content-type", "text/plain");
        if (!throughTable) {
            parkWithConnection(parkedRepeated);
        }
        Flow.storeMediator(SuspendConstants.ACTION_RESUME).mediate(callback());
        if (throughTable) {
            parkWithConnection(parkedRepeated);
            List<Long> ids = new ArrayList<>();
            for (OpenEntry open : table.readOpen(0)) {
                ids.add(open.id());
            }
            List<TriggerRecord> records = table.readContent(ids);
            assertEquals("one callback row", 1, records.size());
            assertTrue(flow.store.dispatcher.tryReserve());
            ParkedEntry entry = flow.store.claimForPoll(PayloadMatrix.KEY);
            assertNotNull("the poll claims the parked entry", entry);
            flow.store.resumeClaimed(entry, records.get(0).toTrigger());
        }
        assertEquals(1, flow.resumed.size());
        Seen seen = flow.resumed.get(0);

        assertFalse(seen.headers.containsKey("Connection"));
        assertEquals("application/json", seen.headers.get("Content-Type"));
        Map<String, List<String>> excess = new HashMap<>();
        excess.put("X-Multi", Arrays.asList("parked-b", "parked-c"));
        assertEquals("no Connection and no second Content-Type go out", excess, seen.excessHeaders);
        assertEquals("parked-a", seen.headers.get("X-Multi"));
        assertEquals(Arrays.asList("close"), new ArrayList<Object>((Collection<?>) parkedRepeated.get("Connection")));
        assertEquals("the map of the parked request is not changed", 3, parkedRepeated.size());
    }

    /**
     * A request with X-Multi three times, Connection twice and Content-Type twice, as the transport holds it.
     */
    private void parkWithConnection(Map<?, ?> repeated) throws Exception {
        MessageContext request = flow.message(PayloadMatrix.KEY);
        Map<String, String> headers = new HashMap<>();
        headers.put("X-Multi", "parked-a");
        headers.put("Connection", "keep-alive");
        PayloadMatrix.arrive(PayloadMatrix.axis2(request), "application/json",
                "{\"req\":\"original\"}".getBytes(StandardCharsets.UTF_8), headers);
        PayloadMatrix.axis2(request).setProperty(NhttpConstants.EXCESS_TRANSPORT_HEADERS, repeated);
        flow.request(request);
        assertNotNull("the request is parked", flow.store.entries.get(PayloadMatrix.KEY));
    }

    private Seen resume(String headersMode, boolean throughTable) throws Exception {
        String registry = SuspendConstants.REGISTRY_NONE;
        if (throughTable) {
            table = new RecordingTable();
            writer = new CallbackWriter(table);
            writer.start();
            SuspendServices.publish(new SuspendServices.Services(table, writer, PayloadMatrix.GROUP));
            registry = SuspendConstants.REGISTRY_DATABASE;
        }
        flow = new Flow(Collections.<Mediator>emptyList(), headersMode, registry, 60000, 2000);
        if (!throughTable) {
            park();
        }
        Flow.storeMediator(SuspendConstants.ACTION_RESUME).mediate(callback());
        if (throughTable) {
            park();
            List<Long> ids = new ArrayList<>();
            for (OpenEntry open : table.readOpen(0)) {
                ids.add(open.id());
            }
            List<TriggerRecord> records = table.readContent(ids);
            assertEquals("one callback row", 1, records.size());
            assertTrue(flow.store.dispatcher.tryReserve());
            ParkedEntry entry = flow.store.claimForPoll(PayloadMatrix.KEY);
            assertNotNull("the poll claims the parked entry", entry);
            flow.store.resumeClaimed(entry, records.get(0).toTrigger());
        }
        assertEquals(1, flow.resumed.size());
        return flow.resumed.get(0);
    }

    /**
     * A request with the header X-Multi three times, as the transport holds it.
     */
    private void park() throws Exception {
        MessageContext request = flow.message(PayloadMatrix.KEY);
        Map<String, String> headers = new HashMap<>();
        headers.put("X-Multi", "parked-a");
        headers.put(PayloadMatrix.PARKED_HEADER, "p1");
        PayloadMatrix.arrive(PayloadMatrix.axis2(request), "application/json",
                "{\"req\":\"original\"}".getBytes(StandardCharsets.UTF_8), headers);
        PayloadMatrix.axis2(request).setProperty(NhttpConstants.EXCESS_TRANSPORT_HEADERS,
                repeated("X-Multi", "parked-b", "parked-c"));
        flow.request(request);
        assertNotNull("the request is parked", flow.store.entries.get(PayloadMatrix.KEY));
    }

    /**
     * A callback with the header X-Two twice, as the transport holds it.
     */
    private MessageContext callback() throws Exception {
        MessageContext callback = flow.message(PayloadMatrix.KEY);
        Map<String, String> headers = new HashMap<>();
        headers.put("X-Two", "callback-a");
        PayloadMatrix.arrive(PayloadMatrix.axis2(callback), "application/json",
                "{\"status\":\"done\"}".getBytes(StandardCharsets.UTF_8), headers);
        PayloadMatrix.axis2(callback).setProperty(NhttpConstants.EXCESS_TRANSPORT_HEADERS,
                repeated("X-Two", "callback-b"));
        return callback;
    }

    private static Map<?, ?> repeated(String name, String... values) {
        MultiValueMap map = new MultiValueMap();
        for (String value : values) {
            map.put(name, value);
        }
        return map;
    }
}
