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
import org.apache.axiom.om.OMOutputFormat;
import org.apache.axiom.om.impl.llom.OMSourcedElementImpl;
import org.apache.axiom.om.util.AXIOMUtil;
import org.apache.axiom.soap.SOAP11Constants;
import org.apache.axiom.soap.SOAP12Constants;
import org.apache.axis2.Constants;
import org.apache.synapse.MessageContext;
import org.apache.synapse.SynapseException;
import org.apache.synapse.commons.json.JsonStreamFormatter;
import org.apache.synapse.commons.json.JsonUtil;
import org.apache.synapse.config.Entry;
import org.apache.synapse.config.xml.XMLConfigConstants;
import org.apache.synapse.core.axis2.Axis2MessageContext;
import org.apache.synapse.mediators.TestUtils;
import org.apache.synapse.mediators.builtin.PropertyMediator;
import org.junit.Test;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Map;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

public class TriggerTest {

    private static final String KEY = "urn:uuid:trigger-key-1";
    private static final long LIMIT = 1048576;

    @Test
    public void jsonAccepted() throws Exception {
        MessageContext context = Contexts.json("{\"result\":\"ok\"}");
        contentType(context, "application/json; charset=UTF-8");
        Map<String, Object> headers = new HashMap<>();
        headers.put("X-Custom", "one");
        headers.put("X-Number", 5);
        transportHeaders(context, headers);

        Trigger trigger = Trigger.from(context, KEY, LIMIT);

        assertTrue(trigger.json());
        assertEquals("application/json", trigger.contentType());
        assertEquals("{\"result\":\"ok\"}", trigger.payload());
        assertEquals(1, trigger.headers().size());
        assertEquals("one", trigger.headers().get("x-custom"));
    }

    @Test
    public void problemJsonAcceptedAndTypeKept() throws Exception {
        MessageContext context = Contexts.json("{\"title\":\"failed\"}");
        contentType(context, "Application/Problem+JSON");

        Trigger trigger = Trigger.from(context, KEY, LIMIT);

        assertTrue(trigger.json());
        assertEquals("application/problem+json", trigger.contentType());
        assertEquals("{\"title\":\"failed\"}", trigger.payload());
    }

    @Test
    public void xmlAccepted() throws Exception {
        MessageContext context = Contexts.xml("<result>ok</result>");
        contentType(context, "text/xml");

        Trigger trigger = Trigger.from(context, KEY, LIMIT);

        assertFalse(trigger.json());
        assertEquals("text/xml", trigger.contentType());
        assertEquals("<result>ok</result>", trigger.payload());
        assertTrue(trigger.headers().isEmpty());
    }

    @Test
    public void otherTypeRefusedWithKey() throws Exception {
        MessageContext context = Contexts.xml("<result>ok</result>");
        contentType(context, "text/plain");

        assertRefused(context, LIMIT, String.format(SuspendConstants.MSG_TRIGGER_CONTENT_TYPE, KEY, "text/plain"));
    }

    @Test
    public void missingTypeRefused() throws Exception {
        MessageContext context = Contexts.xml("<result>ok</result>");

        assertRefused(context, LIMIT, String.format(SuspendConstants.MSG_TRIGGER_CONTENT_TYPE, KEY, "none"));

        contentType(context, "  ");
        assertRefused(context, LIMIT, String.format(SuspendConstants.MSG_TRIGGER_CONTENT_TYPE, KEY, "none"));
    }

    @Test
    public void jsonWithoutItsStreamIsWrittenFromTheXmlForm() throws Exception {
        MessageContext context = Contexts.xml("<result>ok</result>");
        contentType(context, "application/json");

        Trigger trigger = Trigger.from(context, KEY, LIMIT);

        assertTrue(trigger.json());
        assertEquals("{\"result\":\"ok\"}", trigger.payload());
    }

    @Test
    public void emptyJsonRefused() throws Exception {
        MessageContext context = Contexts.xml("<result>ok</result>");
        context.getEnvelope().getBody().getFirstElement().detach();
        contentType(context, "application/json");

        assertRefused(context, LIMIT, String.format(SuspendConstants.MSG_TRIGGER_BODY_EMPTY, KEY));
    }

    @Test
    public void twoElementsRefused() throws Exception {
        MessageContext context = Contexts.xml("<first/>");
        OMElement second = TestUtils.createOMElement("<second/>");
        context.getEnvelope().getBody().addChild(second);
        contentType(context, "application/xml");

        assertRefused(context, LIMIT, String.format(SuspendConstants.MSG_TRIGGER_MULTIPLE_ELEMENTS, KEY));
    }

    @Test
    public void multibyteCountedInBytes() throws Exception {
        StringBuilder text = new StringBuilder();
        for (int i = 0; i < 40; i++) {
            text.append('é');
        }
        String body = "{\"a\":\"" + text + "\"}";
        long limit = 60;
        assertTrue(body.length() < limit);
        int bytes = body.getBytes(StandardCharsets.UTF_8).length;
        assertTrue(bytes > limit);
        MessageContext context = Contexts.xml("<a/>");
        JsonUtil.getNewJsonPayload(((Axis2MessageContext) context).getAxis2MessageContext(),
                new ByteArrayInputStream(body.getBytes(StandardCharsets.UTF_8)), true, true);
        contentType(context, "application/json");

        assertRefused(context, limit, String.format(SuspendConstants.MSG_TRIGGER_TOO_LARGE, KEY, (long) bytes, limit));
    }

    @Test
    public void sizeAtLimitPassesAndOneOverFails() throws Exception {
        String body = "{\"result\":\"ok\"}";
        Map<String, Object> headers = new HashMap<>();
        headers.put("X-Custom", "one");
        long size = body.getBytes(StandardCharsets.UTF_8).length + "X-Custom".length() + "one".length();
        MessageContext context = Contexts.json(body);
        contentType(context, "application/json");
        transportHeaders(context, headers);

        Trigger trigger = Trigger.from(context, KEY, size);
        assertEquals(body, trigger.payload());

        assertRefused(context, size - 1, String.format(SuspendConstants.MSG_TRIGGER_TOO_LARGE, KEY, size, size - 1));
    }

    @Test
    public void latin1CallbackRewrittenByPayloadFactoryIsReadAsUtf8() throws Exception {
        PayloadMatrix.assumeUtf8Default();
        MessageContext context = Contexts.xml("<a/>");
        PayloadMatrix.arrive(axis2(context), "application/json; charset=ISO-8859-1",
                "{\"name\":\"José\"}".getBytes(StandardCharsets.ISO_8859_1), new HashMap<String, String>());
        PayloadMatrix.mediator("<payloadFactory media-type=\"json\"><format>{\"who\":\"José\"}</format>"
                + "<args/></payloadFactory>").mediate(context);
        // The transport value of the arrival stays on the message, the stream is now UTF 8.
        assertEquals("ISO-8859-1", axis2(context).getProperty(Constants.Configuration.CHARACTER_SET_ENCODING));

        Trigger json = Trigger.from(context, KEY, LIMIT);

        assertTrue(json.json());
        assertEquals("{\"who\":\"José\"}", json.payload());

        PayloadMatrix.mediator("<property name=\"messageType\" value=\"application/xml\" scope=\"axis2\"/>")
                .mediate(context);
        Trigger xml = Trigger.from(context, KEY, LIMIT);

        assertFalse(xml.json());
        assertTrue(xml.payload(), xml.payload().contains("<who>José</who>"));
        MessageContext parked = Contexts.xml("<parked/>");
        OutcomeRunner.installPayload(parked, xml, KEY);
        assertTrue(parked.getEnvelope().getBody().getFirstElement().toString().contains("<who>José</who>"));
    }

    @Test
    public void utf8StreamUnderAnotherNamedCharsetIsRefused() throws Exception {
        MessageContext context = jsonStream("{\"name\":\"José\"}".getBytes(StandardCharsets.UTF_8));
        contentType(context, "application/json; charset=ISO-8859-1");

        assertRefused(context, LIMIT, String.format(SuspendConstants.MSG_TRIGGER_CHARSET_AMBIGUOUS, KEY,
                "ISO-8859-1"));
    }

    @Test
    public void asciiStreamUnderAnAsciiCompatibleCharsetPasses() throws Exception {
        MessageContext context = jsonStream("{\"result\":\"ok\"}".getBytes(StandardCharsets.UTF_8));
        contentType(context, "application/json; charset=ISO-8859-1");

        assertEquals("{\"result\":\"ok\"}", Trigger.from(context, KEY, LIMIT).payload());
    }

    @Test
    public void latin1StreamUnderLatin1Passes() throws Exception {
        MessageContext context = jsonStream("{\"name\":\"José\"}".getBytes(StandardCharsets.ISO_8859_1));
        contentType(context, "application/json; charset=ISO-8859-1");

        assertEquals("{\"name\":\"José\"}", Trigger.from(context, KEY, LIMIT).payload());
    }

    @Test
    public void utf16StreamUnderUtf16Passes() throws Exception {
        MessageContext context = jsonStream("{\"name\":\"José\"}".getBytes(StandardCharsets.UTF_16));
        contentType(context, "application/json; charset=UTF-16");

        assertEquals("{\"name\":\"José\"}", Trigger.from(context, KEY, LIMIT).payload());
    }

    @Test
    public void asciiStreamThatIsNotJsonInUtf16IsRefused() throws Exception {
        // Read as UTF 16 an even number of ASCII bytes gives text with no error, but it is not JSON.
        byte[] even = "{\"saved\":\"plain!\"}".getBytes(StandardCharsets.UTF_8);
        assertEquals(0, even.length % 2);
        MessageContext context = jsonStream(even);
        contentType(context, "application/json; charset=UTF-16");

        assertRefused(context, LIMIT, String.format(SuspendConstants.MSG_TRIGGER_CHARSET_INVALID, KEY, "UTF-16"));

        context = jsonStream("{\"saved\":\"plain\"}".getBytes(StandardCharsets.UTF_8));
        contentType(context, "application/json; charset=UTF-16");

        assertRefused(context, LIMIT, String.format(SuspendConstants.MSG_TRIGGER_CHARSET_INVALID, KEY, "UTF-16"));
    }

    @Test
    public void usAsciiCountsAsUtf8() throws Exception {
        MessageContext context = jsonStream("{\"name\":\"José\"}".getBytes(StandardCharsets.UTF_8));
        contentType(context, "application/json; charset=US-ASCII");

        assertEquals("{\"name\":\"José\"}", Trigger.from(context, KEY, LIMIT).payload());

        MessageContext withoutStream = Contexts.xml("<result>José</result>");
        contentType(withoutStream, "application/json; charset=us-ascii");

        assertEquals("{\"result\":\"José\"}", Trigger.from(withoutStream, KEY, LIMIT).payload());
    }

    @Test
    public void xmlFormUnderAnotherCharsetIsReadByItsText() throws Exception {
        MessageContext lost = Contexts.xml("<result>Jos\uFFFD</result>");
        contentType(lost, "application/json; charset=ISO-8859-1");
        assertRefused(lost, LIMIT, String.format(SuspendConstants.MSG_TRIGGER_CHARSET_LOST, KEY, "ISO-8859-1"));

        MessageContext notTold = Contexts.xml("<result>José</result>");
        contentType(notTold, "application/json; charset=ISO-8859-1");
        assertRefused(notTold, LIMIT, String.format(SuspendConstants.MSG_TRIGGER_CHARSET_AMBIGUOUS, KEY,
                "ISO-8859-1"));

        MessageContext ascii = Contexts.xml("<result>ok</result>");
        contentType(ascii, "application/json; charset=ISO-8859-1");
        assertEquals("{\"result\":\"ok\"}", Trigger.from(ascii, KEY, LIMIT).payload());
    }

    @Test
    public void binaryWrapperRefusedWithItsContentType() throws Exception {
        MessageContext context = Contexts.xml("<a/>");
        Map<String, String> none = new HashMap<>();
        PayloadMatrix.arrive(axis2(context), null, new byte[]{1, 2, 3}, none);
        // The build of a post with no Content-Type sets the message type of the bytes.
        assertEquals("application/octet-stream",
                axis2(context).getProperty(Constants.Configuration.MESSAGE_TYPE));

        assertRefused(context, LIMIT, String.format(SuspendConstants.MSG_TRIGGER_CONTENT_TYPE, KEY,
                "application/octet-stream"));

        // A mediator that sets the XML message type keeps the body as bytes, the type of the bytes is named.
        PayloadMatrix.mediator("<property name=\"messageType\" value=\"application/xml\" scope=\"axis2\"/>")
                .mediate(context);
        assertRefused(context, LIMIT, String.format(SuspendConstants.MSG_TRIGGER_CONTENT_TYPE, KEY,
                "application/octet-stream"));

        axis2(context).removeProperty(Constants.Configuration.CONTENT_TYPE);
        assertRefused(context, LIMIT, String.format(SuspendConstants.MSG_TRIGGER_CONTENT_TYPE, KEY, "none"));
    }

    @Test
    public void binaryWrapperRefusedInTheJsonFamily() throws Exception {
        MessageContext context = Contexts.xml("<a/>");
        PayloadMatrix.arrive(axis2(context), null, "{\"a\":1}".getBytes(StandardCharsets.UTF_8),
                new HashMap<String, String>());
        // The messageType property sets the content type too, the body stays the bytes of the arrival.
        PayloadMatrix.mediator("<property name=\"messageType\" value=\"application/json\" scope=\"axis2\"/>")
                .mediate(context);
        assertEquals("application/json", axis2(context).getProperty(Constants.Configuration.CONTENT_TYPE));
        assertFalse(JsonUtil.hasAJsonPayload(axis2(context)));

        assertRefused(context, LIMIT, String.format(SuspendConstants.MSG_TRIGGER_CONTENT_TYPE, KEY,
                "application/octet-stream"));
    }

    @Test
    public void latin1TextLostByAJsonEnrichBeforeTheStoreIsRefused() throws Exception {
        PayloadMatrix.assumeUtf8Default();
        MessageContext context = enrichedThenJsonType("ISO-8859-1");

        assertRefused(context, LIMIT, String.format(SuspendConstants.MSG_TRIGGER_CHARSET_LOST, KEY, "ISO-8859-1"));

        Trigger utf8 = Trigger.from(enrichedThenJsonType("UTF-8"), KEY, LIMIT);
        assertTrue(utf8.json());
        assertEquals("{\"name\":{\"enriched\":\"ok\"},\"note\":\"José\"}", utf8.payload());
    }

    @Test
    public void latin1TextLostByAnXsltBeforeTheStoreIsRefused() throws Exception {
        assertRefused(transformedThenXmlType("ISO-8859-1"), LIMIT,
                String.format(SuspendConstants.MSG_TRIGGER_CHARSET_LOST, KEY, "ISO-8859-1"));

        Trigger utf8 = Trigger.from(transformedThenXmlType("UTF-8"), KEY, LIMIT);
        assertFalse(utf8.json());
        assertTrue(utf8.payload(), utf8.payload().contains("<name>José</name>"));
    }

    @Test
    public void recordedCharsetIsUsedOnlyForTheReplacementCharacter() throws Exception {
        String lost = "{\"name\":\"Jos\uFFFD\"}";
        // A UTF 8 or US ASCII record, an empty one and one that is not known are not checked.
        for (String record : new String[]{"UTF-8", "utf8", "US-ASCII", "", " ", "x-not-a-charset", null}) {
            MessageContext context = jsonStream(lost.getBytes(StandardCharsets.UTF_8));
            contentType(context, "application/json");
            recorded(context, record);
            assertEquals(String.valueOf(record), lost, Trigger.from(context, KEY, LIMIT).payload());
        }

        MessageContext context = jsonStream(lost.getBytes(StandardCharsets.UTF_8));
        contentType(context, "application/json");
        recorded(context, "latin1");
        assertRefused(context, LIMIT, String.format(SuspendConstants.MSG_TRIGGER_CHARSET_LOST, KEY, "ISO-8859-1"));

        MessageContext kept = jsonStream("{\"name\":\"José\"}".getBytes(StandardCharsets.UTF_8));
        contentType(kept, "application/json");
        recorded(kept, "ISO-8859-1");
        assertEquals("{\"name\":\"José\"}", Trigger.from(kept, KEY, LIMIT).payload());

        MessageContext xml = Contexts.xml("<name>Jos\uFFFD</name>");
        contentType(xml, "application/xml");
        recorded(xml, "UTF-16");
        assertRefused(xml, LIMIT, String.format(SuspendConstants.MSG_TRIGGER_CHARSET_LOST, KEY, "UTF-16"));
    }

    @Test
    public void sizeOfAUtf8StreamIsItsByteCount() throws Exception {
        byte[] bytes = "{\"a\":\"é € 😀\"}".getBytes(StandardCharsets.UTF_8);
        MessageContext context = jsonStream(bytes);
        contentType(context, "application/json; charset=UTF-8");

        assertEquals("{\"a\":\"é € 😀\"}", Trigger.from(context, KEY, bytes.length).payload());
        assertRefused(context, bytes.length - 1, String.format(SuspendConstants.MSG_TRIGGER_TOO_LARGE, KEY,
                (long) bytes.length, (long) bytes.length - 1));
    }

    @Test
    public void jsonBodyReplacedByAPlainElementIsReadFromTheElement() throws Exception {
        MessageContext context = replacedLeavingTheStream("{\"name\":\"old\"}".getBytes(StandardCharsets.UTF_8),
                "<jsonObject><name>new</name></jsonObject>");
        contentType(context, "application/json");

        assertEquals("{\"name\":\"new\"}", Trigger.from(context, KEY, LIMIT).payload());

        // The stream left under a named charset is not read: an ASCII element passes, other text in the
        // element is refused as it is for any element under that charset.
        byte[] latin1Stream = "{\"name\":\"Jos\u00e9\"}".getBytes(StandardCharsets.ISO_8859_1);
        MessageContext latin1 = replacedLeavingTheStream(latin1Stream, "<jsonObject><name>new</name></jsonObject>");
        contentType(latin1, "application/json; charset=ISO-8859-1");
        recorded(latin1, "ISO-8859-1");
        assertEquals("{\"name\":\"new\"}", Trigger.from(latin1, KEY, LIMIT).payload());

        MessageContext notTold = replacedLeavingTheStream("{\"name\":\"old\"}".getBytes(StandardCharsets.UTF_8),
                "<jsonObject><name>Jos\u00e9</name></jsonObject>");
        contentType(notTold, "application/json; charset=ISO-8859-1");
        assertRefused(notTold, LIMIT, String.format(SuspendConstants.MSG_TRIGGER_CHARSET_AMBIGUOUS, KEY,
                "ISO-8859-1"));
    }

    @Test
    public void xmlBodyReplacedByAPlainElementIsNotCheckedOnTheStreamLeft() throws Exception {
        // The stream left is not valid UTF 8, which refuses a body that is still the XML form of the stream.
        byte[] latin1 = "{\"name\":\"Jos\u00e9\"}".getBytes(StandardCharsets.ISO_8859_1);
        MessageContext stillTheForm = jsonStream(latin1);
        contentType(stillTheForm, "application/xml");
        assertRefused(stillTheForm, LIMIT, String.format(SuspendConstants.MSG_TRIGGER_CHARSET_INVALID, KEY,
                "UTF-8"));

        MessageContext context = replacedLeavingTheStream(latin1, "<jsonObject><name>new</name></jsonObject>");
        contentType(context, "application/xml");

        Trigger trigger = Trigger.from(context, KEY, LIMIT);
        assertFalse(trigger.json());
        assertEquals("<jsonObject><name>new</name></jsonObject>", trigger.payload());
    }

    @Test
    public void xmlCarriesTheNamespacesInScopeOnTheElement() throws Exception {
        MessageContext context = soap11("xmlns:t=\"urn:reasons\" xmlns:p=\"urn:outer\"", "xmlns:b=\"urn:body\"",
                "<reason xmlns:p=\"urn:inner\">t:Rejected b:Done p:Inner</reason>");

        OMElement captured = AXIOMUtil.stringToOM(Trigger.from(context, KEY, LIMIT).payload());
        assertEquals("urn:reasons", captured.findNamespaceURI("t").getNamespaceURI());
        assertEquals("urn:body", captured.findNamespaceURI("b").getNamespaceURI());
        assertEquals("the declaration on the element wins", "urn:inner",
                captured.findNamespaceURI("p").getNamespaceURI());
        assertNull("the SOAP envelope namespace is not copied", captured.findNamespaceURI("soapenv"));
        assertEquals("t:Rejected b:Done p:Inner", captured.getText());
    }

    @Test
    public void defaultNamespaceOfAnAncestorGoesOnlyToAnElementWithAPrefix() throws Exception {
        MessageContext prefixed = soap11("xmlns=\"urn:default\"", "",
                "<x:order xmlns:x=\"urn:x\"><item>1</item></x:order>");
        OMElement captured = AXIOMUtil.stringToOM(Trigger.from(prefixed, KEY, LIMIT).payload());
        assertEquals("urn:x", captured.getNamespace().getNamespaceURI());
        assertEquals("urn:default", captured.findNamespaceURI("").getNamespaceURI());
        assertEquals("urn:default", captured.getFirstElement().getNamespace().getNamespaceURI());

        // An element with no prefix takes its default namespace from its own name, here none.
        MessageContext none = soap11("xmlns=\"urn:default\"", "", "<plain xmlns=\"\"><leaf>x</leaf></plain>");
        String asItIs = none.getEnvelope().getBody().getFirstElement().toString();
        String payload = Trigger.from(none, KEY, LIMIT).payload();
        assertEquals(asItIs, payload);
        OMElement plain = AXIOMUtil.stringToOM(payload);
        assertTrue(plain.getNamespace() == null || plain.getNamespace().getNamespaceURI().isEmpty());
        assertTrue(plain.getFirstElement().getNamespace() == null
                || plain.getFirstElement().getNamespace().getNamespaceURI().isEmpty());
    }

    @Test
    public void xmlWithNothingInheritedIsCapturedAsItIs() throws Exception {
        MessageContext soap = soap11("", "", "<order xmlns=\"urn:matrix\"><a:n xmlns:a=\"urn:a\">1</a:n></order>");
        String asItIs = soap.getEnvelope().getBody().getFirstElement().toString();
        assertEquals(asItIs, Trigger.from(soap, KEY, LIMIT).payload());

        MessageContext plain = Contexts.xml("<a/>");
        PayloadMatrix.arrive(axis2(plain), "application/xml",
                "<order xmlns=\"urn:matrix\"><n>1</n></order>".getBytes(StandardCharsets.UTF_8),
                new HashMap<String, String>());
        asItIs = plain.getEnvelope().getBody().getFirstElement().toString();
        assertEquals(asItIs, Trigger.from(plain, KEY, LIMIT).payload());
    }

    @Test
    public void soapFaultIsRefusedInBothFamilies() throws Exception {
        String refused = String.format(SuspendConstants.MSG_TRIGGER_SOAP_FAULT, KEY);
        MessageContext soap11 = soap11("", "", "<soapenv:Fault><faultcode>soapenv:Server</faultcode>"
                + "<faultstring>down</faultstring></soapenv:Fault>");
        assertNotNull(soap11.getEnvelope().getBody().getFault());
        assertRefused(soap11, LIMIT, refused);
        axis2(soap11).setProperty(Constants.Configuration.MESSAGE_TYPE, "application/json");
        assertRefused(soap11, LIMIT, refused);

        MessageContext soap12 = soap12("<soapenv:Fault><soapenv:Code><soapenv:Value>soapenv:Receiver"
                + "</soapenv:Value></soapenv:Code><soapenv:Reason><soapenv:Text xml:lang=\"en\">down</soapenv:Text>"
                + "</soapenv:Reason></soapenv:Fault>");
        assertNotNull(soap12.getEnvelope().getBody().getFault());
        assertRefused(soap12, LIMIT, refused);

        // A plain XML body with the SOAP fault element at the top is refused too.
        MessageContext plain = Contexts.xml("<a/>");
        PayloadMatrix.arrive(axis2(plain), "application/xml", ("<f:Fault xmlns:f=\""
                + SOAP11Constants.SOAP_ENVELOPE_NAMESPACE_URI + "\"><faultcode>f:Client</faultcode></f:Fault>")
                .getBytes(StandardCharsets.UTF_8), new HashMap<String, String>());
        assertRefused(plain, LIMIT, refused);
    }

    @Test
    public void faultInAnotherNamespaceOrInsideThePayloadIsNotRefused() throws Exception {
        // Plain XML, the SOAP builder of the engine takes every body element named Fault as a fault.
        MessageContext other = Contexts.xml("<a/>");
        PayloadMatrix.arrive(axis2(other), "application/xml",
                "<Fault xmlns=\"urn:other\"><code>x</code></Fault>".getBytes(StandardCharsets.UTF_8),
                new HashMap<String, String>());
        assertEquals("<Fault xmlns=\"urn:other\"><code>x</code></Fault>", Trigger.from(other, KEY, LIMIT).payload());

        MessageContext inside = soap11("", "", "<result xmlns=\"urn:other\"><soapenv:Fault>"
                + "<faultcode>soapenv:Server</faultcode></soapenv:Fault></result>");
        OMElement payload = AXIOMUtil.stringToOM(Trigger.from(inside, KEY, LIMIT).payload());
        assertEquals("result", payload.getLocalName());
        assertEquals("Fault", payload.getFirstElement().getLocalName());
        assertEquals(SOAP11Constants.SOAP_ENVELOPE_NAMESPACE_URI,
                payload.getFirstElement().getNamespace().getNamespaceURI());
    }

    @Test
    public void jsonPrimitiveIsReadFromTheElementTheEngineBuilt() throws Exception {
        PayloadMatrix.assumeUtf8Default();
        // The engine builds a value at the top of a JSON body as a plain element. It reads the stream with the
        // default charset, which is UTF 8 in the product.
        MessageContext utf8 = jsonStream("\"Jos\u00e9\"".getBytes(StandardCharsets.UTF_8));
        assertFalse(utf8.getEnvelope().getBody().getFirstElement() instanceof OMSourcedElementImpl);
        contentType(utf8, "application/json");
        assertEquals("\"Jos\u00e9\"", Trigger.from(utf8, KEY, LIMIT).payload());

        MessageContext latin1 = jsonStream("\"Jos\u00e9\"".getBytes(StandardCharsets.ISO_8859_1));
        contentType(latin1, "application/json; charset=ISO-8859-1");
        assertRefused(latin1, LIMIT, String.format(SuspendConstants.MSG_TRIGGER_CHARSET_LOST, KEY, "ISO-8859-1"));
    }

    @Test
    public void capturedJsonEqualsWhatTheEngineFormatterWrites() throws Exception {
        PayloadMatrix.assumeUtf8Default();
        MessageContext untouched = jsonStream("{\"name\":\"Jos\u00e9\",\"n\":1}".getBytes(StandardCharsets.UTF_8));
        MessageContext replaced = replacedLeavingTheStream("{\"name\":\"old\"}".getBytes(StandardCharsets.UTF_8),
                "<jsonObject><name>new</name></jsonObject>");
        MessageContext primitive = jsonStream("\"Jos\u00e9\"".getBytes(StandardCharsets.UTF_8));
        String[] written = {"{\"name\":\"Jos\u00e9\",\"n\":1}", "{\"name\":\"new\"}", "\"Jos\u00e9\""};
        MessageContext[] contexts = {untouched, replaced, primitive};
        for (int i = 0; i < contexts.length; i++) {
            contentType(contexts[i], "application/json");
            String captured = Trigger.from(contexts[i], KEY, LIMIT).payload();
            String formatted = formatterWrites(contexts[i]);
            assertEquals(written[i], formatted);
            assertEquals("the capture is what the formatter writes", formatted, captured);
        }

        // The preserve spaces setting, set the way a user sets it, on, off and not set, for a current stream, a
        // stream left after the body was replaced, and no stream.
        String spaced = "<jsonObject><reference>   </reference><changed>new</changed></jsonObject>";
        String kept = "{\"reference\":\"   \",\"changed\":\"new\"}";
        String dropped = "{\"reference\":null,\"changed\":\"new\"}";
        for (String preserve : new String[]{"true", "false", null}) {
            MessageContext current = jsonStream(kept.getBytes(StandardCharsets.UTF_8));
            MessageContext stale = replacedLeavingTheStream("{\"reference\":\"old\"}".getBytes(StandardCharsets.UTF_8),
                    spaced);
            MessageContext none = Contexts.xml(spaced);
            String[] states = {"current stream", "stale stream", "no stream"};
            String[] expected = {kept, dropped, "true".equals(preserve) ? kept : dropped};
            MessageContext[] spacedContexts = {current, stale, none};
            for (int i = 0; i < spacedContexts.length; i++) {
                String state = states[i] + ", preserve spaces " + preserve;
                if (preserve != null) {
                    PropertyMediator setting = new PropertyMediator();
                    setting.setName(org.apache.synapse.commons.json.Constants.PRESERVE_SPACES);
                    setting.setValue(preserve);
                    setting.setScope(XMLConfigConstants.SCOPE_AXIS2);
                    setting.mediate(spacedContexts[i]);
                }
                contentType(spacedContexts[i], "application/json");
                String captured = Trigger.from(spacedContexts[i], KEY, LIMIT).payload();
                String formatted = formatterWrites(spacedContexts[i]);
                assertEquals(state, expected[i], formatted);
                assertEquals(state + ": the capture is what the formatter writes", formatted, captured);
            }
        }
    }

    /**
     * What the JSON formatter of the engine writes for the message, in UTF 8. It runs after the capture, as
     * it can change the body it writes.
     */
    private static String formatterWrites(MessageContext context) throws Exception {
        OMOutputFormat format = new OMOutputFormat();
        format.setCharSetEncoding(StandardCharsets.UTF_8.name());
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        new JsonStreamFormatter().writeTo(axis2(context), format, out, true);
        return new String(out.toByteArray(), StandardCharsets.UTF_8);
    }

    /**
     * A JSON stream whose element is then replaced the way a script mediator does with setPayloadXML. The
     * stream stays on the message.
     */
    private static MessageContext replacedLeavingTheStream(byte[] stream, String element) throws Exception {
        MessageContext context = jsonStream(stream);
        assertTrue(context.getEnvelope().getBody().getFirstElement() instanceof OMSourcedElementImpl);
        new CallbackPayloadMatrixTest.ReplaceBodyLeaveStream(element).mediate(context);
        assertTrue("the stream is still there", JsonUtil.hasAJsonPayload(axis2(context)));
        assertFalse(context.getEnvelope().getBody().getFirstElement() instanceof OMSourcedElementImpl);
        return context;
    }

    /**
     * A JSON callback in the charset, an enrich with a json-eval target that reads the stream as UTF 8, then
     * the messageType property that removes the charset from the content type.
     */
    private static MessageContext enrichedThenJsonType(String charset) throws Exception {
        MessageContext context = Contexts.xml("<a/>");
        PayloadMatrix.arrive(axis2(context), "application/json; charset=" + charset,
                "{\"name\":\"José\",\"note\":\"José\"}".getBytes(charset), new HashMap<String, String>());
        PayloadMatrix.mediator("<enrich><source type=\"inline\" clone=\"true\">{\"enriched\":\"ok\"}</source>"
                + "<target xpath=\"json-eval($.name)\"/></enrich>").mediate(context);
        PayloadMatrix.mediator("<property name=\"messageType\" value=\"application/json\" scope=\"axis2\"/>")
                .mediate(context);
        assertEquals("application/json", axis2(context).getProperty(Constants.Configuration.CONTENT_TYPE));
        return context;
    }

    /**
     * A JSON callback in the charset, an XSLT that copies the body, then the messageType property for XML.
     */
    private static MessageContext transformedThenXmlType(String charset) throws Exception {
        Entry copy = new Entry("copy");
        copy.setType(Entry.INLINE_XML);
        copy.setValue(TestUtils.createOMElement("<xsl:stylesheet version=\"1.0\" "
                + "xmlns:xsl=\"http://www.w3.org/1999/XSL/Transform\"><xsl:template match=\"@*|node()\">"
                + "<xsl:copy><xsl:apply-templates select=\"@*|node()\"/></xsl:copy></xsl:template>"
                + "</xsl:stylesheet>"));
        Map<String, Entry> entries = new HashMap<>();
        entries.put("copy", copy);
        MessageContext context = TestUtils.getAxis2MessageContext("<a/>", entries);
        PayloadMatrix.arrive(axis2(context), "application/json; charset=" + charset,
                "{\"name\":\"José\"}".getBytes(charset), new HashMap<String, String>());
        PayloadMatrix.mediator("<xslt key=\"copy\"/>").mediate(context);
        PayloadMatrix.mediator("<property name=\"messageType\" value=\"application/xml\" scope=\"axis2\"/>")
                .mediate(context);
        assertFalse(JsonUtil.hasAJsonPayload(axis2(context)));
        assertEquals("application/xml", axis2(context).getProperty(Constants.Configuration.CONTENT_TYPE));
        return context;
    }

    private static void recorded(MessageContext context, String charset) {
        axis2(context).setProperty(Constants.Configuration.CHARACTER_SET_ENCODING, charset);
    }

    @Test
    public void sizeCountsTheStoredUtf8BytesOfALatin1Body() throws Exception {
        String body = "{\"a\":\"éééééééééé\"}";
        byte[] latin1 = body.getBytes(StandardCharsets.ISO_8859_1);
        long stored = body.getBytes(StandardCharsets.UTF_8).length;
        assertTrue(latin1.length < stored - 1);
        MessageContext context = jsonStream(latin1);
        contentType(context, "application/json; charset=ISO-8859-1");

        assertEquals(body, Trigger.from(context, KEY, stored).payload());
        assertRefused(context, stored - 1, String.format(SuspendConstants.MSG_TRIGGER_TOO_LARGE, KEY, stored,
                stored - 1));
    }

    @Test
    public void sizeCountsTheStoredUtf8BytesOfAUtf16Body() throws Exception {
        String body = "{\"a\":\"abcdefghij\"}";
        byte[] utf16 = body.getBytes(StandardCharsets.UTF_16);
        long stored = body.getBytes(StandardCharsets.UTF_8).length;
        assertTrue(utf16.length > stored);
        MessageContext context = jsonStream(utf16);
        contentType(context, "application/json; charset=UTF-16");

        assertEquals(body, Trigger.from(context, KEY, stored).payload());
        assertRefused(context, stored - 1, String.format(SuspendConstants.MSG_TRIGGER_TOO_LARGE, KEY, stored,
                stored - 1));
    }

    @Test
    public void jsonWithoutItsStreamAndTwoElementsRefused() throws Exception {
        MessageContext context = Contexts.xml("<first/>");
        context.getEnvelope().getBody().addChild(TestUtils.createOMElement("<second/>"));
        contentType(context, "application/json");

        assertRefused(context, LIMIT, String.format(SuspendConstants.MSG_TRIGGER_MULTIPLE_ELEMENTS, KEY));
    }

    private static MessageContext jsonStream(byte[] bytes) throws Exception {
        MessageContext context = Contexts.xml("<a/>");
        JsonUtil.getNewJsonPayload(axis2(context), new ByteArrayInputStream(bytes), true, true);
        return context;
    }

    /**
     * A SOAP 1.1 callback with the declarations on the Envelope and on the Body, built by the engine.
     */
    private static MessageContext soap11(String envelope, String body, String element) throws Exception {
        Map<String, String> headers = new HashMap<>();
        headers.put("SOAPAction", PayloadMatrix.SOAP_ACTION);
        return soap("text/xml; charset=UTF-8", SOAP11Constants.SOAP_ENVELOPE_NAMESPACE_URI, headers, envelope,
                body, element);
    }

    private static MessageContext soap12(String element) throws Exception {
        return soap("application/soap+xml; charset=UTF-8", SOAP12Constants.SOAP_ENVELOPE_NAMESPACE_URI,
                new HashMap<String, String>(), "", "", element);
    }

    private static MessageContext soap(String contentType, String namespace, Map<String, String> headers,
                                       String envelope, String body, String element) throws Exception {
        MessageContext context = Contexts.xml("<a/>");
        String document = "<soapenv:Envelope xmlns:soapenv=\"" + namespace + "\" " + envelope + "><soapenv:Body "
                + body + ">" + element + "</soapenv:Body></soapenv:Envelope>";
        PayloadMatrix.arrive(axis2(context), contentType, document.getBytes(StandardCharsets.UTF_8), headers);
        return context;
    }

    private static org.apache.axis2.context.MessageContext axis2(MessageContext context) {
        return ((Axis2MessageContext) context).getAxis2MessageContext();
    }

    private static void assertRefused(MessageContext context, long limit, String message) {
        try {
            Trigger.from(context, KEY, limit);
            fail("the trigger must be refused");
        } catch (SynapseException e) {
            assertEquals(message, e.getMessage());
            assertTrue(e.getMessage().contains(KEY));
        }
    }

    private static void contentType(MessageContext context, String value) {
        ((Axis2MessageContext) context).getAxis2MessageContext()
                .setProperty(Constants.Configuration.CONTENT_TYPE, value);
    }

    private static void transportHeaders(MessageContext context, Map<String, Object> headers) {
        ((Axis2MessageContext) context).getAxis2MessageContext()
                .setProperty(org.apache.axis2.context.MessageContext.TRANSPORT_HEADERS, headers);
    }
}
