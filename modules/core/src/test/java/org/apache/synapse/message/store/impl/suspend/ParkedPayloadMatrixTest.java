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

import org.apache.synapse.Mediator;
import org.apache.synapse.MessageContext;
import org.apache.synapse.SynapseConstants;
import org.apache.synapse.SynapseException;
import org.apache.synapse.mediators.builtin.CallMediator;
import org.apache.synapse.message.store.impl.suspend.PayloadMatrix.Answer;
import org.apache.synapse.message.store.impl.suspend.PayloadMatrix.Backend;
import org.apache.synapse.message.store.impl.suspend.PayloadMatrix.Expected;
import org.apache.synapse.message.store.impl.suspend.PayloadMatrix.Flow;
import org.apache.synapse.message.store.impl.suspend.PayloadMatrix.Report;
import org.apache.synapse.message.store.impl.suspend.PayloadMatrix.Result;
import org.apache.synapse.message.store.impl.suspend.PayloadMatrix.Seen;
import org.junit.After;
import org.junit.AfterClass;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.junit.runners.Parameterized;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

import static org.junit.Assert.assertTrue;

/**
 * The parked side of the payload matrix. A message reaches the store with no action after one of the
 * mediators that can run before it. The cells are the cross of what ran before, the parked message, the
 * headers mode and the callback payload. Whatever ran before, the resumed flow must continue with the
 * callback payload.
 */
@RunWith(Parameterized.class)
public class ParkedPayloadMatrixTest {

    private static final Report REPORT = new Report("parked");

    private final String name;
    private final Before before;
    private final Parked parked;
    private final String headersMode;
    private final Callback callback;

    private Flow flow;

    public ParkedPayloadMatrixTest(String name, Before before, Parked parked, String headersMode,
                                   Callback callback) {
        this.name = name;
        this.before = before;
        this.parked = parked;
        this.headersMode = headersMode;
        this.callback = callback;
    }

    @Parameterized.Parameters(name = "{0}")
    public static Collection<Object[]> cells() {
        List<Object[]> cells = new ArrayList<>();
        for (Before before : Before.values()) {
            for (Parked parked : before.parkedForms()) {
                for (String headersMode : Arrays.asList(SuspendConstants.HEADERS_KEEP,
                        SuspendConstants.HEADERS_REPLACE)) {
                    for (Callback callback : Arrays.asList(Callback.JSON, Callback.XML)) {
                        cells.add(cell(before, parked, headersMode, callback));
                    }
                }
            }
        }
        for (Callback callback : Callback.values()) {
            cells.add(cell(Before.NOTHING, Parked.SOAP12_REQUEST, SuspendConstants.HEADERS_KEEP, callback));
        }
        for (Parked parked : Arrays.asList(Parked.LATIN1_REQUEST, Parked.UTF16_REQUEST)) {
            for (Callback callback : Arrays.asList(Callback.JSON, Callback.XML)) {
                cells.add(cell(Before.NOTHING, parked, SuspendConstants.HEADERS_KEEP, callback));
            }
        }
        return cells;
    }

    private static Object[] cell(Before before, Parked parked, String headersMode, Callback callback) {
        String name = label(before) + " | parked " + label(parked) + " | headers " + headersMode + " | callback "
                + label(callback);
        return new Object[]{name, before, parked, headersMode, callback};
    }

    static String label(Enum<?> value) {
        return value.name().toLowerCase().replace('_', ' ');
    }

    // Qualified, the enum Before of the parked matrix has the same simple name.
    @org.junit.Before
    public void needsUtf8Default() {
        PayloadMatrix.assumeUtf8Default();
    }

    @After
    public void cleanUp() {
        if (flow != null) {
            flow.destroy();
        }
    }

    @AfterClass
    public static void writeReport() throws Exception {
        REPORT.write();
    }

    @Test
    public void resumedFlowContinuesWithTheCallbackPayload() throws Exception {
        Backend backend = new Backend(parked.answer());
        flow = new Flow(before.mediators(backend), headersMode, SuspendConstants.REGISTRY_NONE, 60000, 2000);
        String notParked = park(flow, before, parked, backend);
        if (notParked != null) {
            REPORT.add(name, notParked.startsWith("N/A") ? "N/A" : "ERROR", notParked.startsWith("N/A"),
                    "not parked", "the request is parked", notParked);
            assertTrue(name + ": " + notParked, notParked.startsWith("N/A"));
            return;
        }

        MessageContext message = flow.message(PayloadMatrix.KEY);
        Map<String, String> callbackHeaders = new HashMap<>();
        callbackHeaders.put(PayloadMatrix.CALLBACK_HEADER, "c1");
        if (callback == Callback.TEXT_XML) {
            callbackHeaders.put("SOAPAction", PayloadMatrix.SOAP_ACTION);
        }
        PayloadMatrix.arrive(PayloadMatrix.axis2(message), callback.header, callback.body(), callbackHeaders);
        // The headers of the callback as it arrived, taken before the store runs, are the expected value of
        // the replace mode.
        Map<String, String> arrivedHeaders = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
        for (Map.Entry<?, ?> header : ((Map<?, ?>) PayloadMatrix.axis2(message)
                .getProperty(org.apache.axis2.context.MessageContext.TRANSPORT_HEADERS)).entrySet()) {
            arrivedHeaders.put(String.valueOf(header.getKey()), String.valueOf(header.getValue()));
        }
        Throwable refusal = null;
        try {
            Flow.storeMediator(SuspendConstants.ACTION_RESUME).mediate(message);
        } catch (SynapseException e) {
            refusal = e;
        }
        Expected expected = PayloadMatrix.expected(message, PayloadMatrix.KEY,
                SuspendConstants.DEFAULT_MAX_TRIGGER_BYTES);
        // An accepted callback resumes the flow once, a refused one resumes nothing.
        int runs = refusal == null ? 1 : 0;
        if (flow.resumed.size() != runs) {
            REPORT.add(name, "ERROR", false, "the resumed flow ran " + flow.resumed.size() + " times",
                    expected.describe(), "");
            assertTrue(name + ": the resumed flow ran " + flow.resumed.size() + " times, expected " + runs, false);
            return;
        }
        Seen seen = flow.resumed.isEmpty() ? null : flow.resumed.get(0);
        Result result = PayloadMatrix.grade(expected, refusal, seen, headersMode, flow.atStore.get(0).headers,
                arrivedHeaders);
        Seen atStore = flow.atStore.get(0);
        String extra = "at store: IS_SOURCE_AVAILABLE=" + atStore.sourceFlag + " IS_TARGET_AVAILABLE="
                + atStore.targetFlag + (seen == null ? "" : ", resumed sent header " + seen.sentHeader);
        REPORT.add(name, result, expected, extra);
        assertTrue(name + ": " + result.grade + ", " + result.did + ", " + result.detail + ", expected "
                + expected.describe(), result.matches);
    }

    /**
     * Runs the request through the parked sequence, answers a non blocking call, and checks the store
     * parked the message. Returns null when it is parked, else the reason.
     */
    static String park(Flow flow, Before before, Parked parked, Backend backend) throws Exception {
        MessageContext request = flow.message(PayloadMatrix.KEY);
        Map<String, String> parkedHeaders = new HashMap<>();
        parkedHeaders.put(PayloadMatrix.PARKED_HEADER, "p1");
        PayloadMatrix.arrive(PayloadMatrix.axis2(request), parked.requestHeader(before), parked.requestBody(before),
                parkedHeaders);
        try {
            flow.request(request);
            if (before.nonBlocking()) {
                if (backend.sent.size() != 1) {
                    return "the call did not send the request";
                }
                backend.answer(backend.sent.get(0));
            }
        } catch (SynapseException e) {
            if (flow.atStore.isEmpty()) {
                return "the engine failed before the store: " + e;
            }
            String withoutStore = failureWithoutStore(flow, parked, before);
            if (withoutStore != null && e.getMessage() != null && withoutStore.contains(e.getMessage())) {
                return "N/A, the engine can not build the body, it fails the same way with no store: " + withoutStore;
            }
            return "the store refused to park: " + e.getMessage() + ", with no store: " + withoutStore;
        }
        if (flow.store.entries.get(PayloadMatrix.KEY) == null) {
            return flow.atStore.isEmpty() ? "the flow did not reach the store" : "the store did not park";
        }
        return null;
    }

    /**
     * Runs the same request through a mediator that has no store and reads the body with an XPath, so the
     * engine reads the XML form of the body as the store does when it copies the message. Returns the
     * failure, or null when the engine reads the request.
     */
    static String failureWithoutStore(Flow flow, Parked parked, Before before) throws Exception {
        MessageContext request = flow.message(PayloadMatrix.KEY);
        PayloadMatrix.arrive(PayloadMatrix.axis2(request), parked.requestHeader(before), parked.requestBody(before),
                new HashMap<String, String>());
        try {
            PayloadMatrix.mediator("<property name=\"elements\" expression=\"count($body//*)\"/>").mediate(request);
            return null;
        } catch (Exception e) {
            return e.getMessage();
        }
    }

    /**
     * What ran before the store.
     */
    enum Before {
        NOTHING(null),
        NON_BLOCKING_CALL("<call/>"),
        NON_BLOCKING_CALL_PROPERTY_TARGET("<call><target type=\"property\">resp</target></call>"),
        CALL_WITH_SOURCE("<call><source type=\"property\">outbound</source></call>"),
        BLOCKING_CALL("<call blocking=\"true\"%s/>"),
        BLOCKING_CALL_PROPERTY_TARGET("<call blocking=\"true\"%s><target type=\"property\">resp</target></call>"),
        BLOCKING_CALL_VARIABLE_TARGET("<call blocking=\"true\"%s><target type=\"variable\">resp</target></call>"),
        BLOCKING_CALL_SOURCE_AND_PROPERTY_TARGET("<call blocking=\"true\"%s><source type=\"property\">outbound"
                + "</source><target type=\"property\">resp</target></call>"),
        // A proxy service sets this property when the blocking call must not switch threads.
        BLOCKING_CALL_WITHOUT_THREAD_SWITCH("<property name=\"" + SynapseConstants.SYNAPSE_AVOID_BLOCKING_THREAD_SWITCH
                + "\" value=\"true\"/>", "<call blocking=\"true\"%s/>"),
        ENRICH_BODY_TO_PROPERTY("<enrich><source type=\"body\" clone=\"true\"/>"
                + "<target type=\"property\" property=\"savedBody\"/></enrich>");

        // A call with a source sends the value of this property in place of the body.
        private static final String OUTBOUND = "<property name=\"outbound\" value='{\"outbound\":\"call source\"}'/>";

        // A mediator that runs before the call, or null.
        private final String setup;
        private final String configuration;

        Before(String configuration) {
            this(null, configuration);
        }

        Before(String setup, String configuration) {
            this.setup = setup;
            this.configuration = configuration;
        }

        boolean call() {
            return configuration != null && configuration.startsWith("<call");
        }

        boolean blocking() {
            return configuration != null && configuration.contains("blocking=\"true\"");
        }

        boolean nonBlocking() {
            return call() && !blocking();
        }

        List<Parked> parkedForms() {
            if (nonBlocking()) {
                return Arrays.asList(Parked.JSON, Parked.XML, Parked.TEXT, Parked.EMPTY_202, Parked.STATUS_500);
            }
            return Arrays.asList(Parked.JSON, Parked.XML, Parked.TEXT);
        }

        List<Mediator> mediators(Backend backend) throws Exception {
            List<Mediator> mediators = new ArrayList<>();
            if (configuration == null) {
                return mediators;
            }
            if (setup != null) {
                mediators.add(PayloadMatrix.mediator(setup));
            }
            if (configuration.contains("<source")) {
                mediators.add(PayloadMatrix.mediator(OUTBOUND));
            }
            Mediator mediator = PayloadMatrix.mediator(blocking()
                    ? String.format(configuration, PayloadMatrix.blockingAttributes()) : configuration);
            if (mediator instanceof CallMediator) {
                ((CallMediator) mediator).setEndpoint(backend);
            }
            mediators.add(mediator);
            return mediators;
        }
    }

    /**
     * The parked message. With nothing or an enrich before the store it is the request. After a call it is
     * the answer of the backend, the request is then JSON. The last three are requests added for the SOAP
     * version and the charset of the parked message.
     */
    enum Parked {
        JSON, XML, TEXT, EMPTY_202, STATUS_500, SOAP12_REQUEST, LATIN1_REQUEST, UTF16_REQUEST;

        String requestHeader(Before before) {
            if (before.call()) {
                return "application/json";
            }
            switch (this) {
                case XML:
                    return "application/xml";
                case TEXT:
                    return "text/plain";
                case SOAP12_REQUEST:
                    return "application/soap+xml";
                case LATIN1_REQUEST:
                    return "application/json; charset=ISO-8859-1";
                case UTF16_REQUEST:
                    return "application/json; charset=UTF-16";
                default:
                    return "application/json";
            }
        }

        byte[] requestBody(Before before) {
            if (before.call()) {
                return ("{\"req\":\"" + PayloadMatrix.NON_ASCII + "\"}").getBytes(StandardCharsets.UTF_8);
            }
            switch (this) {
                case XML:
                    return PayloadMatrix.xmlBody("application/xml", null, "<req xmlns=\"\">original</req>");
                case TEXT:
                    return "original text".getBytes(StandardCharsets.UTF_8);
                case SOAP12_REQUEST:
                    return PayloadMatrix.xmlBody("application/soap+xml", null, "<req xmlns=\"\">original</req>");
                case LATIN1_REQUEST:
                    return PayloadMatrix.bytes("{\"req\":\"" + PayloadMatrix.LATIN + "\"}", "ISO-8859-1");
                case UTF16_REQUEST:
                    return PayloadMatrix.bytes("{\"req\":\"" + PayloadMatrix.NON_ASCII + "\"}", "UTF-16");
                default:
                    return ("{\"req\":\"" + PayloadMatrix.NON_ASCII + "\"}").getBytes(StandardCharsets.UTF_8);
            }
        }

        Answer answer() {
            switch (this) {
                case XML:
                    return new Answer("xml", 200, "application/xml",
                            PayloadMatrix.xmlBody("application/xml", null, "<resp xmlns=\"\">backend</resp>"));
                case TEXT:
                    return new Answer("text", 200, "text/plain", "backend text".getBytes(StandardCharsets.UTF_8));
                case EMPTY_202:
                    return new Answer("empty 202", 202, null, new byte[0]);
                case STATUS_500:
                    return new Answer("status 500", 500, "application/json",
                            "{\"error\":\"backend failed\"}".getBytes(StandardCharsets.UTF_8));
                default:
                    return new Answer("json", 200, "application/json",
                            ("{\"resp\":\"backend " + PayloadMatrix.NON_ASCII + "\"}").getBytes(StandardCharsets.UTF_8));
            }
        }
    }

    /**
     * The callback that resumes the parked flow.
     */
    enum Callback {
        JSON("application/json"), XML("application/xml"), TEXT_XML("text/xml");

        final String header;

        Callback(String header) {
            this.header = header;
        }

        byte[] body() {
            if (this == JSON) {
                return ("{\"cb\":\"" + PayloadMatrix.NON_ASCII + "\"}").getBytes(StandardCharsets.UTF_8);
            }
            return PayloadMatrix.xmlBody(header, null, "<cb xmlns=\"urn:cb\">" + PayloadMatrix.NON_ASCII + "</cb>");
        }
    }
}
