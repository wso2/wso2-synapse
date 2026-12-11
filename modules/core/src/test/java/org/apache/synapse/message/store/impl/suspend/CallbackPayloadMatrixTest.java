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

import org.apache.axiom.om.OMElement;
import org.apache.axiom.om.util.AXIOMUtil;
import org.apache.synapse.Mediator;
import org.apache.synapse.MessageContext;
import org.apache.synapse.SynapseException;
import org.apache.synapse.message.store.impl.suspend.PayloadMatrix.Expected;
import org.apache.synapse.message.store.impl.suspend.PayloadMatrix.Family;
import org.apache.synapse.message.store.impl.suspend.PayloadMatrix.Flow;
import org.apache.synapse.message.store.impl.suspend.PayloadMatrix.Report;
import org.apache.synapse.message.store.impl.suspend.PayloadMatrix.Result;
import org.apache.synapse.message.store.impl.suspend.PayloadMatrix.Seen;
import org.apache.synapse.mediators.AbstractMediator;
import org.junit.After;
import org.junit.AfterClass;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.junit.runners.Parameterized;

import java.io.UnsupportedEncodingException;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import javax.xml.stream.XMLStreamException;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

/**
 * The callback side of the payload matrix. A callback reaches the resume action of the store with a content
 * type, a charset and a body state. The cells are the cross of these, built from the tables below, and the
 * way the callback reaches the parked flow: on the same node, or through the callback table. The parked
 * flow is the same in every cell, a JSON request parked with nothing before the store.
 */
@RunWith(Parameterized.class)
public class CallbackPayloadMatrixTest {

    private static final Report REPORT = new Report("callback");

    enum Path { LOCAL, TABLE }

    private final String name;
    private final Form form;
    private final Path path;

    private Flow flow;
    private RecordingTable table;
    private CallbackWriter writer;

    public CallbackPayloadMatrixTest(String name, Form form, Path path) {
        this.name = name;
        this.form = form;
        this.path = path;
    }

    @Parameterized.Parameters(name = "{0}")
    public static Collection<Object[]> cells() {
        List<Object[]> cells = new ArrayList<>();
        for (Form form : Form.all()) {
            cells.add(new Object[]{form.name() + " | local", form, Path.LOCAL});
        }
        List<String> tableTypes = new ArrayList<>(Form.JSON_TYPES);
        tableTypes.addAll(Form.XML_TYPES);
        for (String type : tableTypes) {
            for (String charset : Arrays.asList(null, "UTF-16")) {
                Form form = new Form(type, charset, State.AS_ARRIVED);
                cells.add(new Object[]{form.name() + " | table", form, Path.TABLE});
            }
        }
        return cells;
    }

    @Before
    public void needsUtf8Default() {
        PayloadMatrix.assumeUtf8Default();
    }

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

    @AfterClass
    public static void writeReport() throws Exception {
        REPORT.write();
    }

    @Test
    public void callbackPayloadReachesTheResumedFlow() throws Exception {
        String registry = SuspendConstants.REGISTRY_NONE;
        if (path == Path.TABLE) {
            table = new RecordingTable();
            writer = new CallbackWriter(table);
            writer.start();
            SuspendServices.publish(new SuspendServices.Services(table, writer, PayloadMatrix.GROUP));
            registry = SuspendConstants.REGISTRY_DATABASE;
        }
        flow = new Flow(Collections.<Mediator>emptyList(), SuspendConstants.HEADERS_KEEP, registry, 60000, 2000);
        if (path == Path.LOCAL) {
            park(flow);
        }

        MessageContext callback = flow.message(PayloadMatrix.KEY);
        String unbuilt = form.build(callback);
        if (unbuilt != null) {
            REPORT.add(name, "N/A", true, "not reached", PayloadMatrix.ENGINE_CAN_NOT_BUILD, unbuilt);
            return;
        }
        Throwable refusal = null;
        try {
            Flow.storeMediator(SuspendConstants.ACTION_RESUME).mediate(callback);
        } catch (SynapseException e) {
            refusal = e;
        }
        if (path == Path.TABLE && refusal == null) {
            park(flow);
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

        Expected expected = form.expected(name, callback, REPORT);
        // An accepted callback resumes the flow once, a refused one resumes nothing.
        int runs = refusal == null ? 1 : 0;
        if (flow.resumed.size() != runs) {
            REPORT.add(name, "ERROR", false, "the resumed flow ran " + flow.resumed.size() + " times",
                    expected.describe(), "");
            assertTrue(name + ": the resumed flow ran " + flow.resumed.size() + " times, expected " + runs, false);
            return;
        }
        Seen seen = flow.resumed.isEmpty() ? null : flow.resumed.get(0);
        Result result = PayloadMatrix.grade(expected, refusal, seen, SuspendConstants.HEADERS_KEEP,
                flow.atStore.isEmpty() ? Collections.<String, String>emptyMap() : flow.atStore.get(0).headers,
                Seen.of(callback).headers);
        REPORT.add(name, result, expected, null);
        assertTrue(name + ": " + result.grade + ", " + result.did + ", " + result.detail + ", expected "
                + expected.describe(), result.matches);
    }

    static void park(Flow flow) {
        MessageContext request = flow.message(PayloadMatrix.KEY);
        Map<String, String> parkedHeaders = new HashMap<>();
        parkedHeaders.put(PayloadMatrix.PARKED_HEADER, "p1");
        try {
            PayloadMatrix.arrive(PayloadMatrix.axis2(request), "application/json",
                    "{\"req\":\"original\"}".getBytes(StandardCharsets.UTF_8), parkedHeaders);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
        flow.request(request);
        assertNotNull("the request is parked", flow.store.entries.get(PayloadMatrix.KEY));
    }

    enum State {
        AS_ARRIVED, ARRAY_AT_TOP, PRIMITIVE_AT_TOP, BUILT, ENRICH_XPATH_TARGET, PAYLOAD_FACTORY_JSON,
        PAYLOAD_FACTORY_XML, ENRICH_FROM_PROPERTY, ENRICH_JSON_TARGET, ENRICH_JSON_TARGET_THEN_JSON_TYPE,
        ENRICH_ASCII_FROM_PROPERTY, BODY_REPLACED_STREAM_LEFT, CONTENT_TYPE_ONLY_CHANGED, BOTH_TYPES_CHANGED,
        EMPTY, TWO_TOP_ELEMENTS, AT_SIZE_LIMIT, ONE_BYTE_OVER, GET_WITHOUT_BODY, WITHOUT_SOAP_ACTION,
        XML_MESSAGE_TYPE, SOAP_FAULT, SOAP_FAULT_JSON_TYPE, FAULT_IN_OTHER_NAMESPACE, FAULT_INSIDE_PAYLOAD
    }

    /**
     * One form of a callback message as it reaches the store: content type, charset and body state.
     */
    static final class Form {

        static final List<String> JSON_TYPES = Arrays.asList("application/json", "application/problem+json");
        static final List<String> XML_TYPES =
                Arrays.asList("application/xml", "text/xml", "application/soap+xml", "application/atom+xml");
        static final List<String> REFUSED_TYPES = Arrays.asList("text/plain", "application/octet-stream",
                "text/json", "text/javascript", "application/json/badgerfish");
        static final List<String> CHARSETS = Arrays.asList(null, "UTF-8", "UTF-16", "ISO-8859-1");
        // A mediator that writes a new JSON stream writes UTF 8, also under a content type that names
        // another charset. UTF 32 is added there to see a charset in which ASCII bytes are not valid.
        static final List<String> MEDIATOR_CHARSETS = Arrays.asList(null, "UTF-8", "UTF-16", "UTF-32",
                "ISO-8859-1");
        static final String ASCII_TEXT = "plain!";
        // The text of the element that replaces the body and leaves the stream. It is ASCII, so it reads the
        // same in every charset, and it differs from the text of the stream that is left.
        static final String REPLACED_TEXT = "replaced by a script";

        private static final List<State> JSON_CHARSET_STATES = Arrays.asList(State.AS_ARRIVED,
                State.ARRAY_AT_TOP, State.PRIMITIVE_AT_TOP, State.BUILT, State.ENRICH_XPATH_TARGET,
                State.CONTENT_TYPE_ONLY_CHANGED, State.BOTH_TYPES_CHANGED);
        private static final List<State> JSON_MEDIATOR_STATES = Arrays.asList(State.PAYLOAD_FACTORY_JSON,
                State.PAYLOAD_FACTORY_XML, State.ENRICH_FROM_PROPERTY, State.ENRICH_JSON_TARGET,
                State.ENRICH_JSON_TARGET_THEN_JSON_TYPE, State.ENRICH_ASCII_FROM_PROPERTY,
                State.BODY_REPLACED_STREAM_LEFT);
        private static final List<State> JSON_PLAIN_STATES = Collections.singletonList(State.EMPTY);
        private static final List<State> XML_CHARSET_STATES = Arrays.asList(State.AS_ARRIVED, State.BUILT,
                State.CONTENT_TYPE_ONLY_CHANGED, State.BOTH_TYPES_CHANGED);
        private static final List<State> XML_MEDIATOR_STATES = Arrays.asList(State.PAYLOAD_FACTORY_XML,
                State.PAYLOAD_FACTORY_JSON, State.ENRICH_FROM_PROPERTY);
        private static final List<State> XML_PLAIN_STATES = Arrays.asList(State.EMPTY, State.TWO_TOP_ELEMENTS);

        final String type;
        final String charset;
        final State state;

        Form(String type, String charset, State state) {
            this.type = type;
            this.charset = charset;
            this.state = state;
        }

        static List<Form> all() {
            List<Form> forms = new ArrayList<>();
            for (String type : JSON_TYPES) {
                for (String charset : CHARSETS) {
                    for (State state : JSON_CHARSET_STATES) {
                        forms.add(new Form(type, charset, state));
                    }
                }
                for (String charset : MEDIATOR_CHARSETS) {
                    for (State state : JSON_MEDIATOR_STATES) {
                        forms.add(new Form(type, charset, state));
                    }
                }
                for (State state : JSON_PLAIN_STATES) {
                    forms.add(new Form(type, null, state));
                }
            }
            forms.add(new Form("APPLICATION/JSON", null, State.AS_ARRIVED));
            forms.add(new Form("APPLICATION/JSON", "UTF-8", State.AS_ARRIVED));
            for (String type : XML_TYPES) {
                for (String charset : CHARSETS) {
                    for (State state : XML_CHARSET_STATES) {
                        forms.add(new Form(type, charset, state));
                    }
                }
                for (String charset : CHARSETS) {
                    for (State state : XML_MEDIATOR_STATES) {
                        forms.add(new Form(type, charset, state));
                    }
                }
                for (State state : XML_PLAIN_STATES) {
                    forms.add(new Form(type, null, state));
                }
            }
            for (String type : REFUSED_TYPES) {
                forms.add(new Form(type, null, State.AS_ARRIVED));
            }
            // With no Content-Type the transport gives a POST the content type application/octet-stream and
            // a GET application/x-www-form-urlencoded, both with the message type application/xml.
            forms.add(new Form(null, null, State.AS_ARRIVED));
            forms.add(new Form(null, null, State.PAYLOAD_FACTORY_XML));
            forms.add(new Form(null, null, State.PAYLOAD_FACTORY_JSON));
            forms.add(new Form(null, null, State.GET_WITHOUT_BODY));
            // The messageType property sets application/json on a body the engine kept as bytes.
            forms.add(new Form(null, null, State.BOTH_TYPES_CHANGED));
            // A form post: the build sets the message type of a form. With the messageType property for XML
            // after the build, the fields go on in their XML form.
            forms.add(new Form(PayloadMatrix.FORM, null, State.AS_ARRIVED));
            forms.add(new Form(PayloadMatrix.FORM, null, State.XML_MESSAGE_TYPE));
            // A text/xml post with no SOAPAction header is built as plain XML. The other text/xml forms
            // carry the header, as a SOAP client sends it.
            for (String charset : CHARSETS) {
                forms.add(new Form("text/xml", charset, State.WITHOUT_SOAP_ACTION));
            }
            // A SOAP fault as the body, also as plain XML and with the JSON message type. An element named
            // Fault in another namespace, and a fault inside another body element, are normal payloads. A
            // text/xml post with no SOAPAction carries the whole envelope as its body element. The SOAP
            // builder of the engine takes every body element named Fault as a fault, so an element named Fault
            // in another namespace is sent as plain XML only.
            for (String type : Arrays.asList("text/xml", "application/soap+xml", "application/xml")) {
                for (String charset : CHARSETS) {
                    forms.add(new Form(type, charset, State.SOAP_FAULT));
                }
            }
            forms.add(new Form("text/xml", null, State.SOAP_FAULT_JSON_TYPE));
            forms.add(new Form("application/xml", null, State.FAULT_IN_OTHER_NAMESPACE));
            for (String type : Arrays.asList("text/xml", "application/xml")) {
                forms.add(new Form(type, null, State.FAULT_INSIDE_PAYLOAD));
            }
            for (String type : Arrays.asList("application/json", "application/xml")) {
                forms.add(new Form(type, null, State.AT_SIZE_LIMIT));
                forms.add(new Form(type, null, State.ONE_BYTE_OVER));
            }
            return forms;
        }

        String name() {
            return (type == null ? "no type" : type) + " | charset " + PayloadMatrix.charsetName(charset) + " | "
                    + state.name().toLowerCase().replace('_', ' ');
        }

        private Family family() {
            return PayloadMatrix.familyOfType(PayloadMatrix.mediaType(type));
        }

        /**
         * Builds the callback the way the transport and the mediators of the engine leave it at the store.
         * Returns the reason when the engine itself fails to build the body state, else null.
         */
        String build(MessageContext callback) throws Exception {
            String header = type == null ? null : PayloadMatrix.contentTypeHeader(type, charset);
            Map<String, String> callbackHeaders = new HashMap<>();
            callbackHeaders.put(PayloadMatrix.CALLBACK_HEADER, "c1");
            if ("text/xml".equals(PayloadMatrix.mediaType(type)) && state != State.WITHOUT_SOAP_ACTION
                    && state != State.FAULT_INSIDE_PAYLOAD) {
                callbackHeaders.put("SOAPAction", PayloadMatrix.SOAP_ACTION);
            }
            try {
                PayloadMatrix.arrive(PayloadMatrix.axis2(callback), state == State.GET_WITHOUT_BODY ? "GET" : "POST",
                        header, body(), callbackHeaders);
            } catch (Exception e) {
                return "the engine builder failed: " + e;
            }
            // A setup mediator that can not be built or that stops the flow fails the cell. Only an engine
            // failure while a mediator runs means the engine can not build the body state.
            List<Mediator> setup = mediators();
            try {
                for (Mediator mediator : setup) {
                    assertTrue(name() + ": the setup mediator continues", mediator.mediate(callback));
                }
            } catch (Exception e) {
                return "the engine failed to build the body state: " + e;
            }
            if (state == State.AT_SIZE_LIMIT || state == State.ONE_BYTE_OVER) {
                assertEquals("size cell setup", SuspendConstants.DEFAULT_MAX_TRIGGER_BYTES
                        + (state == State.ONE_BYTE_OVER ? 1 : 0), triggerSize(callback));
            }
            return null;
        }

        /**
         * The expected value for this form. An error in computing it fails the cell, a body that
         * the engine itself can not build is found by the build step and not here.
         */
        Expected expected(String cell, MessageContext callback, Report report) {
            Expected expected;
            try {
                expected = PayloadMatrix.expected(callback, PayloadMatrix.KEY,
                        SuspendConstants.DEFAULT_MAX_TRIGGER_BYTES);
            } catch (Exception e) {
                report.add(cell, "ERROR", false, "not graded", "the expected value failed: " + e, "");
                throw new AssertionError(cell + ": the expected value failed", e);
            }
            String kept = keptText();
            return kept == null ? expected : expected.keeping(kept);
        }

        /**
         * The text that a resumed payload must hold. The states that change only the form or the types of
         * the body keep the text the sender wrote. A mediator that writes a new body keeps its own text.
         */
        private String keptText() {
            switch (state) {
                case AS_ARRIVED:
                case WITHOUT_SOAP_ACTION:
                case XML_MESSAGE_TYPE:
                    return type == null ? null : PayloadMatrix.textFor(charset);
                case ARRAY_AT_TOP:
                case PRIMITIVE_AT_TOP:
                case BUILT:
                case ENRICH_XPATH_TARGET:
                case CONTENT_TYPE_ONLY_CHANGED:
                case BOTH_TYPES_CHANGED:
                    return PayloadMatrix.textFor(charset);
                case PAYLOAD_FACTORY_JSON:
                case PAYLOAD_FACTORY_XML:
                case ENRICH_FROM_PROPERTY:
                case ENRICH_JSON_TARGET:
                case ENRICH_JSON_TARGET_THEN_JSON_TYPE:
                    return PayloadMatrix.NON_ASCII;
                case ENRICH_ASCII_FROM_PROPERTY:
                    return ASCII_TEXT;
                case FAULT_IN_OTHER_NAMESPACE:
                case FAULT_INSIDE_PAYLOAD:
                    return PayloadMatrix.textFor(charset);
                case BODY_REPLACED_STREAM_LEFT:
                    return REPLACED_TEXT;
                default:
                    return null;
            }
        }

        private byte[] body() {
            String text = PayloadMatrix.textFor(charset);
            if (state == State.EMPTY) {
                return new byte[0];
            }
            if (state == State.AT_SIZE_LIMIT || state == State.ONE_BYTE_OVER) {
                return padded();
            }
            if (state == State.GET_WITHOUT_BODY) {
                return new byte[0];
            }
            if (type == null) {
                return PayloadMatrix.xmlBody("application/xml", null, xml(text));
            }
            String media = PayloadMatrix.mediaType(type);
            if (PayloadMatrix.FORM.equals(media)) {
                return ("name=" + encoded(text) + "&note=" + encoded(text)).getBytes(StandardCharsets.US_ASCII);
            }
            if ("text/plain".equals(media)) {
                return PayloadMatrix.bytes(text, charset);
            }
            if ("application/octet-stream".equals(media)) {
                return new byte[]{0, 1, 2, (byte) 0xe9, (byte) 0xff};
            }
            if (state == State.SOAP_FAULT || state == State.SOAP_FAULT_JSON_TYPE) {
                return PayloadMatrix.xmlBody(media, charset, fault(media, text));
            }
            if (state == State.FAULT_IN_OTHER_NAMESPACE) {
                return PayloadMatrix.xmlBody(media, charset,
                        "<Fault xmlns=\"urn:matrix\"><reason>" + text + "</reason></Fault>");
            }
            if (state == State.FAULT_INSIDE_PAYLOAD) {
                String fault = fault("text/xml", text);
                return PayloadMatrix.xmlBody(media, charset, "text/xml".equals(media) ? fault
                        : "<result xmlns=\"urn:matrix\">" + fault + "</result>");
            }
            if (family() == Family.XML) {
                return PayloadMatrix.xmlBody(media, charset, xml(text));
            }
            String json;
            if (state == State.ARRAY_AT_TOP) {
                json = "[{\"name\":\"" + text + "\"},\"" + text + "\",1]";
            } else if (state == State.PRIMITIVE_AT_TOP) {
                json = "\"" + text + "\"";
            } else {
                json = "{\"name\":\"" + text + "\",\"note\":\"" + text + "\",\"n\":1}";
            }
            return PayloadMatrix.bytes(json, charset);
        }

        private static String encoded(String text) {
            try {
                return URLEncoder.encode(text, "UTF-8");
            } catch (UnsupportedEncodingException e) {
                throw new IllegalStateException(e);
            }
        }

        /**
         * A SOAP fault with a code, the text as its reason and a detail, SOAP 1.2 for application/soap+xml and
         * SOAP 1.1 for the other types.
         */
        private static String fault(String media, String text) {
            if ("application/soap+xml".equals(media)) {
                return "<soapenv:Fault xmlns:soapenv=\"http://www.w3.org/2003/05/soap-envelope\"><soapenv:Code>"
                        + "<soapenv:Value>soapenv:Receiver</soapenv:Value></soapenv:Code><soapenv:Reason>"
                        + "<soapenv:Text xml:lang=\"en\">" + text + "</soapenv:Text></soapenv:Reason>"
                        + "<soapenv:Detail><e:info xmlns:e=\"urn:error\">" + text + "</e:info></soapenv:Detail>"
                        + "</soapenv:Fault>";
            }
            return "<soapenv:Fault xmlns:soapenv=\"http://schemas.xmlsoap.org/soap/envelope/\">"
                    + "<faultcode>soapenv:Server</faultcode><faultstring>" + text + "</faultstring>"
                    + "<detail><e:info xmlns:e=\"urn:error\">" + text + "</e:info></detail></soapenv:Fault>";
        }

        private static String xml(String text) {
            return "<order xmlns=\"urn:matrix\"><name>" + text + "</name><note>" + text + "</note></order>";
        }

        /**
         * A body that, with its headers, is at the size limit of a callback or one byte over it.
         */
        private byte[] padded() {
            long target = SuspendConstants.DEFAULT_MAX_TRIGGER_BYTES + (state == State.ONE_BYTE_OVER ? 1 : 0);
            boolean json = family() == Family.JSON;
            String open = json ? "{\"pad\":\"" : "<pad>";
            String close = json ? "\"}" : "</pad>";
            int fill = (int) target;
            while (fill > 0) {
                String payload = open + repeat(fill) + close;
                byte[] body = json ? payload.getBytes(StandardCharsets.UTF_8)
                        : PayloadMatrix.xmlBody(type, null, payload);
                long size = payload.length() + "Content-Type".length() + type.length()
                        + "Content-Length".length() + String.valueOf(body.length).length()
                        + PayloadMatrix.CALLBACK_HEADER.length() + "c1".length();
                if (size == target) {
                    return body;
                }
                fill -= (int) Math.max(1, size - target);
            }
            throw new IllegalStateException("no padding fits the size limit");
        }

        private static String repeat(int count) {
            char[] chars = new char[count];
            Arrays.fill(chars, 'x');
            return new String(chars);
        }

        /**
         * The size the store counts for a callback: the payload bytes and the header names and values.
         */
        private static long triggerSize(MessageContext callback) {
            long size = Trigger.from(callback, PayloadMatrix.KEY, Long.MAX_VALUE).payload()
                    .getBytes(StandardCharsets.UTF_8).length;
            Object headers = PayloadMatrix.axis2(callback)
                    .getProperty(org.apache.axis2.context.MessageContext.TRANSPORT_HEADERS);
            for (Map.Entry<?, ?> header : ((Map<?, ?>) headers).entrySet()) {
                size += header.getKey().toString().getBytes(StandardCharsets.UTF_8).length;
                size += header.getValue().toString().getBytes(StandardCharsets.UTF_8).length;
            }
            return size;
        }

        private List<Mediator> mediators() throws Exception {
            String other = family() == Family.JSON ? "application/xml" : "application/json";
            List<Mediator> mediators = new ArrayList<>();
            switch (state) {
                case BUILT:
                    mediators.add(PayloadMatrix.mediator("<property name=\"seen\" expression=\"count(//*)\"/>"));
                    break;
                case ENRICH_XPATH_TARGET:
                    mediators.add(PayloadMatrix.mediator("<enrich><source type=\"inline\" clone=\"true\">changed "
                            + PayloadMatrix.NON_ASCII + "</source><target xpath=\"//name\"/></enrich>"));
                    break;
                case PAYLOAD_FACTORY_JSON:
                    mediators.add(PayloadMatrix.mediator("<payloadFactory media-type=\"json\"><format>{\"pf\":\""
                            + PayloadMatrix.NON_ASCII + "\"}</format><args/></payloadFactory>"));
                    break;
                case PAYLOAD_FACTORY_XML:
                    mediators.add(PayloadMatrix.mediator("<payloadFactory media-type=\"xml\"><format>"
                            + "<pf xmlns=\"\">" + PayloadMatrix.NON_ASCII + "</pf></format><args/></payloadFactory>"));
                    break;
                case ENRICH_FROM_PROPERTY:
                    if (family() == Family.JSON) {
                        mediators.add(PayloadMatrix.mediator("<property name=\"saved\" value='{\"saved\":\""
                                + PayloadMatrix.NON_ASCII + "\"}'/>"));
                    } else {
                        mediators.add(PayloadMatrix.mediator("<property name=\"saved\" type=\"OM\">"
                                + "<saved xmlns=\"\">" + PayloadMatrix.NON_ASCII + "</saved></property>"));
                    }
                    mediators.add(PayloadMatrix.mediator("<enrich><source type=\"property\" property=\"saved\"/>"
                            + "<target type=\"body\"/></enrich>"));
                    break;
                case ENRICH_JSON_TARGET:
                    // The enrich writes a new JSON stream and leaves the content type as it is.
                    mediators.add(PayloadMatrix.mediator("<enrich><source type=\"inline\" clone=\"true\">"
                            + "{\"enriched\":\"" + PayloadMatrix.NON_ASCII + "\"}</source>"
                            + "<target xpath=\"json-eval($.name)\"/></enrich>"));
                    break;
                case ENRICH_JSON_TARGET_THEN_JSON_TYPE:
                    // The enrich reads the stream as UTF 8, then the messageType property removes the charset
                    // from the content type.
                    mediators.add(PayloadMatrix.mediator("<enrich><source type=\"inline\" clone=\"true\">"
                            + "{\"enriched\":\"" + PayloadMatrix.NON_ASCII + "\"}</source>"
                            + "<target xpath=\"json-eval($.name)\"/></enrich>"));
                    mediators.add(PayloadMatrix.mediator("<property name=\"messageType\" "
                            + "value=\"application/json\" scope=\"axis2\"/>"));
                    break;
                case ENRICH_ASCII_FROM_PROPERTY:
                    // A new JSON stream that is only ASCII, of an even length of bytes.
                    mediators.add(PayloadMatrix.mediator("<property name=\"saved\" value='{\"saved\":\""
                            + ASCII_TEXT + "\"}'/>"));
                    mediators.add(PayloadMatrix.mediator("<enrich><source type=\"property\" property=\"saved\"/>"
                            + "<target type=\"body\"/></enrich>"));
                    break;
                case BODY_REPLACED_STREAM_LEFT:
                    mediators.add(new ReplaceBodyLeaveStream("<jsonObject><script>" + REPLACED_TEXT
                            + "</script></jsonObject>"));
                    break;
                case CONTENT_TYPE_ONLY_CHANGED:
                    // This property does not build the body. On a node it runs before the build unless a
                    // mediator before it built the body. The state is that second flow, the body is built.
                    mediators.add(PayloadMatrix.mediator("<property name=\"ContentType\" value=\"" + other
                            + "\" scope=\"axis2\"/>"));
                    break;
                case XML_MESSAGE_TYPE:
                    mediators.add(PayloadMatrix.mediator("<property name=\"messageType\" value=\"application/xml\" "
                            + "scope=\"axis2\"/>"));
                    break;
                case SOAP_FAULT_JSON_TYPE:
                    mediators.add(PayloadMatrix.mediator("<property name=\"messageType\" "
                            + "value=\"application/json\" scope=\"axis2\"/>"));
                    break;
                case BOTH_TYPES_CHANGED:
                    // The messageType property sets the content type and the Content-Type header too.
                    mediators.add(PayloadMatrix.mediator("<property name=\"messageType\" value=\"" + other
                            + "\" scope=\"axis2\"/>"));
                    break;
                case TWO_TOP_ELEMENTS:
                    mediators.add(PayloadMatrix.mediator("<enrich><source type=\"inline\" clone=\"true\">"
                            + "<second xmlns=\"\">two</second></source><target type=\"body\" action=\"sibling\"/>"
                            + "</enrich>"));
                    break;
                default:
                    break;
            }
            return mediators;
        }
    }

    /**
     * Replaces the first element of the body the way a script mediator does with setPayloadXML: the new
     * element is a plain element built from the text, and the JSON stream stays on the message. The element
     * is built here, so a text that does not parse fails the cell and is not taken for an engine failure.
     */
    static final class ReplaceBodyLeaveStream extends AbstractMediator {

        private final OMElement element;

        ReplaceBodyLeaveStream(String xml) throws XMLStreamException {
            this.element = AXIOMUtil.stringToOM(xml, true);
        }

        @Override
        public boolean mediate(MessageContext context) {
            OMElement first = context.getEnvelope().getBody().getFirstElement();
            if (first == null) {
                context.getEnvelope().getBody().addChild(element);
            } else {
                first.insertSiblingAfter(element);
                first.detach();
            }
            return true;
        }
    }
}
