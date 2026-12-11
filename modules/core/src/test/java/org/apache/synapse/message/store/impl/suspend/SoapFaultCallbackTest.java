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

import org.apache.axiom.soap.SOAP11Constants;
import org.apache.axiom.soap.SOAP12Constants;
import org.apache.synapse.Mediator;
import org.apache.synapse.MessageContext;
import org.apache.synapse.SynapseException;
import org.apache.synapse.message.store.impl.suspend.PayloadMatrix.Flow;
import org.junit.After;
import org.junit.Test;

import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.HashMap;
import java.util.Map;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

/**
 * A callback whose body is a SOAP fault, built by the SOAP builder of the engine, is refused. The refusal
 * leaves the parked flow as it was and writes nothing to the table.
 */
public class SoapFaultCallbackTest {

    private static final String SOAP11_FAULT = "<soapenv:Envelope xmlns:soapenv=\""
            + SOAP11Constants.SOAP_ENVELOPE_NAMESPACE_URI + "\"><soapenv:Body><soapenv:Fault>"
            + "<faultcode>soapenv:Server</faultcode><faultstring>down</faultstring></soapenv:Fault>"
            + "</soapenv:Body></soapenv:Envelope>";
    private static final String SOAP12_FAULT = "<soapenv:Envelope xmlns:soapenv=\""
            + SOAP12Constants.SOAP_ENVELOPE_NAMESPACE_URI + "\"><soapenv:Body><soapenv:Fault><soapenv:Code>"
            + "<soapenv:Value>soapenv:Receiver</soapenv:Value></soapenv:Code><soapenv:Reason>"
            + "<soapenv:Text xml:lang=\"en\">down</soapenv:Text></soapenv:Reason></soapenv:Fault></soapenv:Body>"
            + "</soapenv:Envelope>";

    private Flow flow;
    private CallbackWriter writer;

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
    public void soap11FaultLeavesTheParkedFlowToItsTimeout() throws Exception {
        refusedAndParkedFlowTimesOut("text/xml; charset=UTF-8", SOAP11_FAULT);
    }

    @Test
    public void soap12FaultLeavesTheParkedFlowToItsTimeout() throws Exception {
        refusedAndParkedFlowTimesOut("application/soap+xml; charset=UTF-8", SOAP12_FAULT);
    }

    @Test
    public void soap11FaultIsNotWrittenToTheTable() throws Exception {
        refusedWithNothingWritten("text/xml; charset=UTF-8", SOAP11_FAULT);
    }

    @Test
    public void soap12FaultIsNotWrittenToTheTable() throws Exception {
        refusedWithNothingWritten("application/soap+xml; charset=UTF-8", SOAP12_FAULT);
    }

    private void refusedAndParkedFlowTimesOut(String contentType, String envelope) throws Exception {
        flow = new Flow(Collections.<Mediator>emptyList(), SuspendConstants.HEADERS_KEEP,
                SuspendConstants.REGISTRY_NONE, 300, 2000);
        CallbackPayloadMatrixTest.park(flow);
        ParkedEntry entry = flow.store.entries.get(PayloadMatrix.KEY);

        assertRefused(callback(contentType, envelope));

        assertTrue(flow.resumed.isEmpty());
        assertTrue("the entry is still parked", entry == flow.store.entries.get(PayloadMatrix.KEY));
        Thread.sleep(400);
        flow.store.sweep();
        assertEquals("the parked flow ends by its timeout", 1, flow.timedOut.size());
        assertTrue(flow.resumed.isEmpty());
    }

    private void refusedWithNothingWritten(String contentType, String envelope) throws Exception {
        RecordingTable table = new RecordingTable();
        writer = new CallbackWriter(table);
        writer.start();
        SuspendServices.publish(new SuspendServices.Services(table, writer, PayloadMatrix.GROUP));
        flow = new Flow(Collections.<Mediator>emptyList(), SuspendConstants.HEADERS_KEEP,
                SuspendConstants.REGISTRY_DATABASE, 60000, 2000);

        assertRefused(callback(contentType, envelope));

        assertTrue("nothing is written to the table", table.readOpen(0).isEmpty());
    }

    private MessageContext callback(String contentType, String envelope) throws Exception {
        MessageContext callback = flow.message(PayloadMatrix.KEY);
        Map<String, String> headers = new HashMap<>();
        if (contentType.startsWith("text/xml")) {
            headers.put("SOAPAction", PayloadMatrix.SOAP_ACTION);
        }
        PayloadMatrix.arrive(PayloadMatrix.axis2(callback), contentType, envelope.getBytes(StandardCharsets.UTF_8),
                headers);
        assertNotNull("the SOAP builder builds the fault", callback.getEnvelope().getBody().getFault());
        return callback;
    }

    private static void assertRefused(MessageContext callback) {
        try {
            Flow.storeMediator(SuspendConstants.ACTION_RESUME).mediate(callback);
            fail("a SOAP fault must be refused");
        } catch (SynapseException e) {
            assertEquals(String.format(SuspendConstants.MSG_TRIGGER_SOAP_FAULT, PayloadMatrix.KEY), e.getMessage());
        }
    }
}
