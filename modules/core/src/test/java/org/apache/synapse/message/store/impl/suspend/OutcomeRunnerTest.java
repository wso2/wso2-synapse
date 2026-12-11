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

import org.apache.axiom.om.OMAbstractFactory;
import org.apache.axiom.om.OMElement;
import org.apache.axiom.om.OMException;
import org.apache.axiom.om.ds.ByteArrayDataSource;
import org.apache.axiom.soap.SOAP11Constants;
import org.apache.axiom.soap.SOAP12Constants;
import org.apache.axiom.soap.SOAPEnvelope;
import org.apache.axiom.soap.SOAPFactory;
import org.apache.axiom.soap.SOAPHeader;
import org.apache.axiom.soap.SOAPHeaderBlock;
import org.apache.axis2.Constants;
import org.apache.synapse.Mediator;
import org.apache.synapse.MessageContext;
import org.apache.synapse.SynapseConstants;
import org.apache.synapse.SynapseException;
import org.apache.synapse.commons.json.JsonUtil;
import org.apache.synapse.continuation.SeqContinuationState;
import org.apache.synapse.core.SynapseEnvironment;
import org.apache.synapse.core.axis2.Axis2MessageContext;
import org.apache.synapse.core.axis2.Axis2Sender;
import org.apache.synapse.core.axis2.ResponseState;
import org.apache.synapse.mediators.AbstractMediator;
import org.apache.synapse.mediators.base.SequenceMediator;
import org.apache.synapse.mediators.builtin.RespondMediator;
import org.apache.synapse.transport.passthru.PassThroughConstants;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import java.io.File;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;
import javax.xml.namespace.QName;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

public class OutcomeRunnerTest {

    private static final String STORE = "S";
    private static final String KEY = "k1";
    private static final String BODY = "{\"result\":\"ok\"}";
    private static final String TIMEOUT_SEQ = "PendingTimeoutSeq";
    private static final String DESTROY_SEQ = "PendingDestroySeq";
    private static final String ORPHAN_SEQ = "CallbackOrphanSeq";
    private static final String PENDING_TEXT = "left a non blocking call pending";

    private final RecordingTransport transport = new RecordingTransport();
    private final List<String> runs = new CopyOnWriteArrayList<>();
    private final SuspendMessageStore store = new SuspendMessageStore();

    private CountingEnvironment environment;
    private LogLines logLines;

    @Before
    public void createStore() throws Exception {
        environment = CountingEnvironment.create(TestExecutors.direct());
        store.setName(STORE);
        store.correlationProperty = Contexts.CORRELATION_PROPERTY;
        store.timeoutMillis = 8000;
        store.onTimeoutSequence = TIMEOUT_SEQ;
        store.onNotFoundSequence = ORPHAN_SEQ;
        store.onDestroySequence = DESTROY_SEQ;
        logLines = LogLines.attach();
    }

    @After
    public void detachLog() {
        logLines.detach();
    }

    @Test
    public void recordingTransportSeesRespond() throws Exception {
        MessageContext context = Contexts.parked(KEY, transport);

        assertFalse(new RespondMediator().mediate(context));

        assertEquals(1, transport.sent().size());
    }

    @Test
    public void jsonInstall() throws Exception {
        MessageContext context = Contexts.xml("<a/>");
        axis2(context).setProperty(PassThroughConstants.NO_ENTITY_BODY, Boolean.TRUE);

        OutcomeRunner.installPayload(context, Trigger.of(BODY, "application/json", null), KEY);

        assertEquals("application/json", axis2(context).getProperty(Constants.Configuration.MESSAGE_TYPE));
        assertEquals("application/json", axis2(context).getProperty(Constants.Configuration.CONTENT_TYPE));
        assertTrue(JsonUtil.hasAJsonPayload(axis2(context)));
        assertArrayEquals(BODY.getBytes(StandardCharsets.UTF_8), JsonUtil.jsonPayloadToByteArray(axis2(context)));
        assertNull(axis2(context).getProperty(PassThroughConstants.NO_ENTITY_BODY));
        assertEquals(1, children(context));
    }

    @Test
    public void problemJsonInstall() throws Exception {
        MessageContext context = Contexts.xml("<a/>");
        Trigger trigger = Trigger.of(BODY, "application/problem+json", null);

        OutcomeRunner.installPayload(context, trigger, KEY);

        assertEquals("application/json", axis2(context).getProperty(Constants.Configuration.MESSAGE_TYPE));
        assertEquals("application/problem+json",
                axis2(context).getProperty(Constants.Configuration.CONTENT_TYPE));
        assertArrayEquals(BODY.getBytes(StandardCharsets.UTF_8), JsonUtil.jsonPayloadToByteArray(axis2(context)));

        job(trigger).applyHeaders(context, trigger, SuspendConstants.HEADERS_KEEP);

        assertEquals("application/problem+json", headers(context).get("Content-Type"));
    }

    @Test
    public void xmlInstallClearsJsonStream() throws Exception {
        MessageContext context = Contexts.json("{\"old\":1}");
        axis2(context).setProperty(PassThroughConstants.NO_ENTITY_BODY, Boolean.TRUE);
        assertTrue(JsonUtil.hasAJsonPayload(axis2(context)));

        OutcomeRunner.installPayload(context, Trigger.of("<result>ok</result>", "application/xml", null), KEY);

        assertFalse(JsonUtil.hasAJsonPayload(axis2(context)));
        assertNull(axis2(context).getProperty(
                org.apache.synapse.commons.json.Constants.ORG_APACHE_SYNAPSE_COMMONS_JSON_JSON_INPUT_STREAM));
        assertEquals(1, children(context));
        OMElement element = context.getEnvelope().getBody().getFirstElement();
        assertEquals("result", element.getLocalName());
        assertEquals("ok", element.getText());
        assertEquals("application/xml", axis2(context).getProperty(Constants.Configuration.MESSAGE_TYPE));
        assertEquals("application/xml", axis2(context).getProperty(Constants.Configuration.CONTENT_TYPE));
        assertNull(axis2(context).getProperty(PassThroughConstants.NO_ENTITY_BODY));
    }

    @Test
    public void namedXmlTypesKeepTheirSelector() throws Exception {
        for (String type : Arrays.asList("text/xml", "application/soap+xml")) {
            MessageContext context = Contexts.xml("<a/>");

            OutcomeRunner.installPayload(context, Trigger.of("<result>ok</result>", type, null), KEY);

            assertEquals(type, axis2(context).getProperty(Constants.Configuration.MESSAGE_TYPE));
            assertEquals(type, axis2(context).getProperty(Constants.Configuration.CONTENT_TYPE));
        }
    }

    @Test
    public void headerBlocksMoveToASoap12Envelope() throws Exception {
        MessageContext context = Contexts.xml("<a/>");
        axis2(context).setEnvelope(envelopeWithHeaderBlock(OMAbstractFactory.getSOAP11Factory()));

        OutcomeRunner.installPayload(context, Trigger.of("<result>ok</result>", "application/soap+xml", null), KEY);

        assertEquals(SOAP12Constants.SOAP_ENVELOPE_NAMESPACE_URI,
                context.getEnvelope().getNamespace().getNamespaceURI());
        assertHeaderBlockKept(context);
    }

    @Test
    public void headerBlocksMoveToASoap11Envelope() throws Exception {
        MessageContext context = Contexts.xml("<a/>");
        axis2(context).setEnvelope(envelopeWithHeaderBlock(OMAbstractFactory.getSOAP12Factory()));

        OutcomeRunner.installPayload(context, Trigger.of("<result>ok</result>", "text/xml", null), KEY);

        assertEquals(SOAP11Constants.SOAP_ENVELOPE_NAMESPACE_URI,
                context.getEnvelope().getNamespace().getNamespaceURI());
        assertHeaderBlockKept(context);
    }

    @Test
    public void notFoundMessageTakesTheSoapVersionOfThePayload() throws Exception {
        Map<String, String> versions = new HashMap<>();
        versions.put("text/xml", SOAP11Constants.SOAP_ENVELOPE_NAMESPACE_URI);
        versions.put("application/soap+xml", SOAP12Constants.SOAP_ENVELOPE_NAMESPACE_URI);
        for (Map.Entry<String, String> version : versions.entrySet()) {
            MessageContext context = OrphanContextFactory.create(environment,
                    Trigger.of("<result>ok</result>", version.getKey(), null), STORE, KEY, "CALLBACK_KEY",
                    SuspendConstants.REASON_NOT_FOUND);

            assertEquals(version.getValue(), context.getEnvelope().getNamespace().getNamespaceURI());
            assertEquals(1, children(context));
            assertEquals("result", context.getEnvelope().getBody().getFirstElement().getLocalName());
            assertEquals(version.getKey(), axis2(context).getProperty(Constants.Configuration.MESSAGE_TYPE));
        }
    }

    @Test
    public void mustUnderstandAndActorMoveToASoap12Envelope() throws Exception {
        MessageContext context = Contexts.xml("<a/>");
        axis2(context).setEnvelope(envelopeWithTargetedHeaderBlock(OMAbstractFactory.getSOAP11Factory()));

        OutcomeRunner.installPayload(context, Trigger.of("<result>ok</result>", "application/soap+xml", null), KEY);

        assertEquals(SOAP12Constants.SOAP_ENVELOPE_NAMESPACE_URI,
                context.getEnvelope().getNamespace().getNamespaceURI());
        assertTargetedHeaderBlockKept(context, SOAP12Constants.SOAP_ENVELOPE_NAMESPACE_URI,
                SOAP12Constants.SOAP_ROLE);
    }

    @Test
    public void mustUnderstandAndRoleMoveToASoap11Envelope() throws Exception {
        MessageContext context = Contexts.xml("<a/>");
        axis2(context).setEnvelope(envelopeWithTargetedHeaderBlock(OMAbstractFactory.getSOAP12Factory()));

        OutcomeRunner.installPayload(context, Trigger.of("<result>ok</result>", "text/xml", null), KEY);

        assertEquals(SOAP11Constants.SOAP_ENVELOPE_NAMESPACE_URI,
                context.getEnvelope().getNamespace().getNamespaceURI());
        assertTargetedHeaderBlockKept(context, SOAP11Constants.SOAP_ENVELOPE_NAMESPACE_URI,
                SOAP11Constants.ATTR_ACTOR);
    }

    @Test
    public void runtimeFailureOfTheSoapChangeGivesTheInstallFailedText() throws Exception {
        MessageContext context = Contexts.xml("<a/>");
        // A header block whose content is not well formed fails at runtime when the converter copies it.
        SOAPFactory factory = OMAbstractFactory.getSOAP11Factory();
        SOAPEnvelope envelope = factory.getDefaultEnvelope();
        envelope.getHeader().addChild(factory.createSOAPHeaderBlock("token", factory.createOMNamespace("urn:test",
                "t"), new ByteArrayDataSource("<t:token xmlns:t=\"urn:test\">".getBytes(StandardCharsets.UTF_8),
                "UTF-8")));
        axis2(context).setEnvelope(envelope);

        try {
            OutcomeRunner.installPayload(context, Trigger.of("<result>ok</result>", "application/soap+xml", null),
                    KEY);
            fail("the install must fail");
        } catch (SynapseException e) {
            assertTrue(e.getMessage(), e.getMessage().startsWith(String.format(
                    SuspendConstants.MSG_PAYLOAD_INSTALL_FAILED, KEY, "")));
            assertTrue(String.valueOf(e.getCause()), e.getCause() instanceof RuntimeException);
        }
    }

    private static SOAPEnvelope envelopeWithHeaderBlock(SOAPFactory factory) {
        SOAPEnvelope envelope = factory.getDefaultEnvelope();
        SOAPHeaderBlock block = envelope.getHeader().addHeaderBlock("token",
                factory.createOMNamespace("urn:test", "t"));
        block.setText("abc");
        envelope.getBody().addChild(factory.createOMElement("old", null));
        return envelope;
    }

    /**
     * A header block with mustUnderstand set and the actor of SOAP 1.1 or the role of SOAP 1.2.
     */
    private static SOAPEnvelope envelopeWithTargetedHeaderBlock(SOAPFactory factory) {
        SOAPEnvelope envelope = envelopeWithHeaderBlock(factory);
        SOAPHeaderBlock block = (SOAPHeaderBlock) envelope.getHeader()
                .getFirstChildWithName(new QName("urn:test", "token"));
        block.setMustUnderstand("1");
        block.setRole("urn:test:gateway");
        return envelope;
    }

    private static void assertHeaderBlockKept(MessageContext context) {
        SOAPHeader header = context.getEnvelope().getHeader();
        assertNotNull(header);
        OMElement block = header.getFirstChildWithName(new QName("urn:test", "token"));
        assertNotNull("the header block of the parked request", block);
        assertEquals("abc", block.getText());
        assertEquals(1, children(context));
        assertEquals("result", context.getEnvelope().getBody().getFirstElement().getLocalName());
    }

    private static void assertTargetedHeaderBlockKept(MessageContext context, String soapNamespace,
                                                      String targetAttribute) {
        assertHeaderBlockKept(context);
        SOAPHeaderBlock block = (SOAPHeaderBlock) context.getEnvelope().getHeader()
                .getFirstChildWithName(new QName("urn:test", "token"));
        assertTrue("mustUnderstand is kept", block.getMustUnderstand());
        assertEquals("urn:test:gateway", block.getRole());
        String mustUnderstand = block.getAttributeValue(new QName(soapNamespace, SOAP11Constants.ATTR_MUSTUNDERSTAND));
        assertTrue(mustUnderstand, "1".equals(mustUnderstand) || "true".equals(mustUnderstand));
        assertEquals("urn:test:gateway", block.getAttributeValue(new QName(soapNamespace, targetAttribute)));
    }

    @Test
    public void customXmlInstall() throws Exception {
        MessageContext context = Contexts.xml("<a/>");

        OutcomeRunner.installPayload(context,
                Trigger.of("<result>ok</result>", "application/vnd.x+xml", null), KEY);

        assertEquals("application/xml", axis2(context).getProperty(Constants.Configuration.MESSAGE_TYPE));
        assertEquals("application/vnd.x+xml", axis2(context).getProperty(Constants.Configuration.CONTENT_TYPE));
        assertEquals("result", context.getEnvelope().getBody().getFirstElement().getLocalName());
    }

    @Test
    public void multibytePayloadKeepsBytes() throws Exception {
        String text = "සිංහල ü €";
        String json = "{\"name\":\"" + text + "\"}";
        MessageContext jsonContext = Contexts.xml("<a/>");

        OutcomeRunner.installPayload(jsonContext, Trigger.of(json, "application/json", null), KEY);

        byte[] expected = json.getBytes(StandardCharsets.UTF_8);
        assertTrue(expected.length > json.length());
        assertArrayEquals(expected, JsonUtil.jsonPayloadToByteArray(axis2(jsonContext)));

        MessageContext xmlContext = Contexts.xml("<a/>");

        OutcomeRunner.installPayload(xmlContext,
                Trigger.of("<name>" + text + "</name>", "application/xml", null), KEY);

        assertEquals(text, xmlContext.getEnvelope().getBody().getFirstElement().getText());
    }

    @Test
    public void malformedXmlFailsInstall() throws Exception {
        for (String payload : Arrays.asList("<a", "<result>ok")) {
            MessageContext context = Contexts.xml("<a/>");

            try {
                OutcomeRunner.installPayload(context, Trigger.of(payload, "application/xml", null), KEY);
                fail("the install must fail");
            } catch (SynapseException e) {
                assertTrue(e.getCause() instanceof OMException);
                assertEquals("Suspending store could not install the trigger payload for key [k1], "
                        + e.getCause().getMessage(), e.getMessage());
            }
        }
    }

    @Test
    public void emptyJsonFailsInstall() throws Exception {
        MessageContext context = Contexts.xml("<a/>");

        try {
            OutcomeRunner.installPayload(context, Trigger.of("  ", "application/json", null), KEY);
            fail("the install must fail");
        } catch (SynapseException e) {
            assertEquals("Suspending store could not install the trigger payload for key [k1], "
                    + "the JSON payload is empty", e.getMessage());
        }
    }

    @Test
    public void orphanContextInstallFailureNamesKey() throws Exception {
        try {
            OrphanContextFactory.create(environment, Trigger.of("  ", "application/json", null), STORE, KEY,
                    Contexts.CORRELATION_PROPERTY, SuspendConstants.REASON_NOT_FOUND);
            fail("the install must fail");
        } catch (SynapseException e) {
            assertEquals("Suspending store could not install the trigger payload for key [k1], "
                    + "the JSON payload is empty", e.getMessage());
        }
    }

    @Test
    public void failedEmergencyAnswerIsLoggedAtWarn() throws Exception {
        MessageContext context = parked();
        context.setProperty(SynapseConstants.IS_INBOUND, Boolean.TRUE);

        OutcomeRunner.emergency(context, 503);

        assertTrue(transport.sent().isEmpty());
        assertEquals(1, logLines.lines.size());
        LogRecord record = logLines.record(logLines.lines.get(0));
        assertEquals(Level.WARNING, record.getLevel());
        assertTrue(record.getThrown() instanceof SynapseException);
        assertEquals("Suspending store could not send the answer 503 to the client, "
                + record.getThrown().getMessage(), record.getMessage());
    }

    @Test
    public void keepRetainsParkedHeaders() throws Exception {
        MessageContext context = Contexts.xml("<a/>");
        Map<String, String> parked = parkedHeaders();
        axis2(context).setProperty(org.apache.axis2.context.MessageContext.TRANSPORT_HEADERS, parked);
        Trigger trigger = Trigger.of(BODY, "application/json", callbackHeaders());

        job(trigger).applyHeaders(context, trigger, SuspendConstants.HEADERS_KEEP);

        Map<?, ?> found = headers(context);
        assertEquals("parked", found.get("X-Custom"));
        assertEquals("parked", found.get("x-custom"));
        assertEquals("p", found.get("X-Parked-Only"));
        assertFalse(found.containsKey("X-Callback-Only"));
        assertFalse(found.containsKey("Authorization"));
        assertFramingGone(found);
        assertEquals("application/json", found.get("Content-Type"));
        assertEquals(3, found.size());
        assertEquals(parkedHeaders(), parked);
    }

    @Test
    public void replaceUsesCallbackHeaders() throws Exception {
        MessageContext context = Contexts.xml("<a/>");
        axis2(context).setProperty(org.apache.axis2.context.MessageContext.TRANSPORT_HEADERS, parkedHeaders());
        Trigger trigger = Trigger.of(BODY, "application/json", callbackHeaders());

        job(trigger).applyHeaders(context, trigger, SuspendConstants.HEADERS_REPLACE);

        Map<?, ?> found = headers(context);
        assertEquals("callback", found.get("X-Custom"));
        assertEquals("c", found.get("X-Callback-Only"));
        assertEquals("Bearer abc", found.get("authorization"));
        assertFalse(found.containsKey("X-Parked-Only"));
        assertFramingGone(found);
        assertEquals("application/json", found.get("Content-Type"));
        assertEquals(4, found.size());
    }

    @Test
    public void keepWithNoParkedHeadersSetsContentTypeOnly() throws Exception {
        MessageContext context = Contexts.xml("<a/>");
        Trigger trigger = Trigger.of(BODY, "application/json", callbackHeaders());

        job(trigger).applyHeaders(context, trigger, SuspendConstants.HEADERS_KEEP);

        assertEquals(Collections.singletonMap("Content-Type", "application/json"), headers(context));
    }

    @Test
    public void timeoutRunsSequenceAndClearsState() throws Exception {
        MessageContext context = parked();
        final List<Object> seen = new CopyOnWriteArrayList<>();
        deploy(context, TIMEOUT_SEQ, new Step() {
            @Override
            public boolean mediate(MessageContext running) {
                runs.add(TIMEOUT_SEQ);
                seen.add(String.valueOf(running.getProperty(SynapseConstants.CONTINUATION_CALL)));
                seen.add(String.valueOf(axis2(running).getProperty(SynapseConstants.HTTP_SC)));
                seen.add(axis2(running).getProperty(PassThroughConstants.SC_ACCEPTED));
                seen.add(running.getContinuationStateStack().size());
                seen.add(((SeqContinuationState) running.getContinuationStateStack().peek()).getSeqName());
                return true;
            }
        });

        OutcomeRunner.run(OutcomeRunner.Mode.TIMEOUT, context, store, KEY);

        assertEquals(Collections.singletonList(TIMEOUT_SEQ), runs);
        assertEquals(Arrays.<Object>asList("null", "null", Boolean.FALSE, 1, TIMEOUT_SEQ), seen);
        assertTrue(context.getContinuationStateStack().isEmpty());
        assertNull(context.getProperty(SynapseConstants.CONTINUATION_CALL));
        assertNull(axis2(context).getProperty(SynapseConstants.HTTP_SC));
        assertEquals(Boolean.FALSE, axis2(context).getProperty(PassThroughConstants.SC_ACCEPTED));
        assertEquals(1, logLines.count(
                "Suspending store [S] timed out key [k1] after 8000 ms, running PendingTimeoutSeq"));
        assertTrue(transport.sent().isEmpty());
    }

    @Test
    public void destroyRunsDestroySequence() throws Exception {
        MessageContext context = parked();
        deploy(context, DESTROY_SEQ, recording(DESTROY_SEQ));
        deploy(context, TIMEOUT_SEQ, recording(TIMEOUT_SEQ));

        OutcomeRunner.run(OutcomeRunner.Mode.DESTROY, context, store, KEY);

        assertEquals(Collections.singletonList(DESTROY_SEQ), runs);
        assertEquals(1, logLines.count("Suspending store [S] destroying key [k1], running PendingDestroySeq"));
        assertFalse(logLines.containsText(PENDING_TEXT));
    }

    @Test
    public void destroyFallsBackToTimeoutSequence() throws Exception {
        MessageContext context = parked();
        deploy(context, TIMEOUT_SEQ, recording(TIMEOUT_SEQ));

        OutcomeRunner.run(OutcomeRunner.Mode.DESTROY, context, store, KEY);

        assertEquals(Collections.singletonList(TIMEOUT_SEQ), runs);
        assertEquals(1, logLines.count("Suspending store [S] destroying key [k1], running PendingTimeoutSeq"));

        store.onDestroySequence = null;
        MessageContext second = parked();
        deploy(second, TIMEOUT_SEQ, recording(TIMEOUT_SEQ));
        deploy(second, DESTROY_SEQ, recording(DESTROY_SEQ));

        OutcomeRunner.run(OutcomeRunner.Mode.DESTROY, second, store, KEY);

        assertEquals(Arrays.asList(TIMEOUT_SEQ, TIMEOUT_SEQ), runs);
        assertEquals(2, logLines.count("Suspending store [S] destroying key [k1], running PendingTimeoutSeq"));
        assertTrue(transport.sent().isEmpty());
    }

    @Test
    public void destroyWithNothingDeployedAnswers503() throws Exception {
        MessageContext context = parked();
        String line = "Suspending store [S] destroying key [k1], no outcome sequence deployed, answering 503";

        OutcomeRunner.run(OutcomeRunner.Mode.DESTROY, context, store, KEY);

        assertEquals(Collections.<Object>singletonList(503), transport.sent());
        assertEquals(Boolean.TRUE, axis2(context).getProperty(PassThroughConstants.NO_ENTITY_BODY));
        assertEquals(1, logLines.count(line));
        assertEquals(Level.WARNING, logLines.record(line).getLevel());
        assertTrue(context.getContinuationStateStack().isEmpty());
        assertNull(context.getProperty(SynapseConstants.CONTINUATION_CALL));
        assertEquals(Boolean.FALSE, axis2(context).getProperty(PassThroughConstants.SC_ACCEPTED));
    }

    @Test
    public void timeoutWithNothingDeployedAnswers503() throws Exception {
        MessageContext context = parked();
        deploy(context, DESTROY_SEQ, recording(DESTROY_SEQ));
        String line = "Suspending store [S] timed out key [k1], no outcome sequence deployed, answering 503";

        OutcomeRunner.run(OutcomeRunner.Mode.TIMEOUT, context, store, KEY);

        assertEquals(Collections.<Object>singletonList(503), transport.sent());
        assertEquals(1, logLines.count(line));
        assertEquals(Level.WARNING, logLines.record(line).getLevel());
        assertTrue(runs.isEmpty());
    }

    @Test
    public void orphanWithNoSequenceDoesNothing() throws Exception {
        MessageContext context = OrphanContextFactory.create(environment,
                Trigger.of(BODY, "application/json", null), STORE, KEY, Contexts.CORRELATION_PROPERTY,
                SuspendConstants.REASON_NOT_FOUND);
        String line = "Suspending store [S] no parked flow for key [k1], reason NOT_FOUND, no sequence to run";

        OutcomeRunner.run(OutcomeRunner.Mode.ORPHAN, context, store, KEY);

        assertEquals(Collections.singletonList(line), logLines.lines);
        assertEquals(Level.INFO, logLines.record(line).getLevel());
        assertTrue(runs.isEmpty());
        assertTrue(transport.sent().isEmpty());
        assertNull(axis2(context).getProperty(SynapseConstants.HTTP_SC));
    }

    @Test
    public void orphanRunsSequenceWithReasonInLine() throws Exception {
        environment.getSynapseConfiguration().addSequence(ORPHAN_SEQ,
                sequence(ORPHAN_SEQ, recording(ORPHAN_SEQ)));
        MessageContext context = OrphanContextFactory.create(environment,
                Trigger.of(BODY, "application/json", null), STORE, KEY, Contexts.CORRELATION_PROPERTY,
                SuspendConstants.REASON_EXPIRED_EVENT);

        OutcomeRunner.run(OutcomeRunner.Mode.ORPHAN, context, store, KEY);

        assertEquals(Collections.singletonList(ORPHAN_SEQ), runs);
        assertEquals(Collections.singletonList(
                "Suspending store [S] no parked flow for key [k1], reason EXPIRED_EVENT, running CallbackOrphanSeq"),
                logLines.lines);
    }

    @Test
    public void destroyWarnsWhenCallLeftPending() throws Exception {
        MessageContext context = parked();
        deploy(context, DESTROY_SEQ, new Step() {
            @Override
            public boolean mediate(MessageContext running) {
                running.setProperty(SynapseConstants.CONTINUATION_CALL, true);
                return false;
            }
        });
        String line = "Suspending store [S] outcome sequence [PendingDestroySeq] left a non blocking call pending "
                + "for key [k1], the client may not be answered";

        OutcomeRunner.run(OutcomeRunner.Mode.DESTROY, context, store, KEY);

        assertEquals(1, logLines.count(line));
        assertEquals(Level.WARNING, logLines.record(line).getLevel());
        assertTrue(transport.sent().isEmpty());
    }

    @Test
    public void timeoutDoesNotWarnWhenCallLeftPending() throws Exception {
        MessageContext context = parked();
        deploy(context, TIMEOUT_SEQ, new Step() {
            @Override
            public boolean mediate(MessageContext running) {
                running.setProperty(SynapseConstants.CONTINUATION_CALL, true);
                return false;
            }
        });

        OutcomeRunner.run(OutcomeRunner.Mode.TIMEOUT, context, store, KEY);

        assertFalse(logLines.containsText(PENDING_TEXT));
    }

    @Test
    public void destroyNoWarnOnRespond() throws Exception {
        MessageContext context = parked();
        deploy(context, DESTROY_SEQ, new RespondMediator());

        OutcomeRunner.run(OutcomeRunner.Mode.DESTROY, context, store, KEY);

        assertEquals(1, transport.sent().size());
        assertNull(transport.sent().get(0));
        assertFalse(logLines.containsText(PENDING_TEXT));
        assertEquals(1, logLines.count("Suspending store [S] destroying key [k1], running PendingDestroySeq"));
    }

    @Test
    public void sequenceFailureAnswers503Once() throws Exception {
        MessageContext context = parked();
        final SynapseException failure = new SynapseException("sequence broke");
        deploy(context, TIMEOUT_SEQ, new Step() {
            @Override
            public boolean mediate(MessageContext running) {
                throw failure;
            }
        });
        String line = "Suspending store [S] outcome sequence [PendingTimeoutSeq] failed for key [k1]";

        OutcomeRunner.run(OutcomeRunner.Mode.TIMEOUT, context, store, KEY);

        assertEquals(Collections.<Object>singletonList(503), transport.sent());
        assertEquals(1, logLines.count(line));
        assertEquals(Level.SEVERE, logLines.record(line).getLevel());
        assertSame(failure, logLines.record(line).getThrown());

        RecordingTransport answered = new RecordingTransport();
        MessageContext second = Contexts.parked(KEY, answered);
        second.setProperty(SynapseConstants.RESPONSE_STATE, new ResponseState());
        deploy(second, DESTROY_SEQ, new Step() {
            @Override
            public boolean mediate(MessageContext running) {
                axis2(running).setProperty(SynapseConstants.HTTP_SC, 200);
                Axis2Sender.sendBack(running);
                throw failure;
            }
        });

        OutcomeRunner.run(OutcomeRunner.Mode.DESTROY, second, store, KEY);

        assertEquals(Collections.<Object>singletonList(200), answered.sent());
        assertEquals(1, logLines.count(
                "Suspending store [S] outcome sequence [PendingDestroySeq] failed for key [k1]"));
    }

    @Test
    public void orphanSequenceFailureIsLoggedOnly() throws Exception {
        final SynapseException failure = new SynapseException("sequence broke");
        environment.getSynapseConfiguration().addSequence(ORPHAN_SEQ, sequence(ORPHAN_SEQ, new Step() {
            @Override
            public boolean mediate(MessageContext running) {
                throw failure;
            }
        }));
        MessageContext context = OrphanContextFactory.create(environment,
                Trigger.of(BODY, "application/json", null), STORE, KEY, Contexts.CORRELATION_PROPERTY,
                SuspendConstants.REASON_NOT_FOUND);
        String line = "Suspending store [S] outcome sequence [CallbackOrphanSeq] failed for key [k1]";

        OutcomeRunner.run(OutcomeRunner.Mode.ORPHAN, context, store, KEY);

        assertEquals(1, logLines.count(line));
        assertSame(failure, logLines.record(line).getThrown());
        assertNull(axis2(context).getProperty(SynapseConstants.HTTP_SC));
    }

    @Test
    public void timeoutSequenceWhoseLookupThrowsTakesThePathOfAMissingSequence() throws Exception {
        MessageContext context = parked();
        SynapseException failure = new SynapseException("registry sequence cannot be built");
        deploy(context, TIMEOUT_SEQ, failingLookup(TIMEOUT_SEQ, failure));
        String lookupLine = "Suspending store [S] could not look up the sequence [PendingTimeoutSeq] for key [k1],"
                + " it is treated as not deployed";
        String line = "Suspending store [S] timed out key [k1], no outcome sequence deployed, answering 503";

        OutcomeRunner.run(OutcomeRunner.Mode.TIMEOUT, context, store, KEY);

        assertEquals(Collections.<Object>singletonList(503), transport.sent());
        assertEquals(1, logLines.count(lookupLine));
        assertEquals(Level.SEVERE, logLines.record(lookupLine).getLevel());
        assertSame(failure, logLines.record(lookupLine).getThrown());
        assertEquals(1, logLines.count(line));
        assertTrue(runs.isEmpty());
    }

    @Test
    public void destroySequenceWhoseLookupThrowsFallsBackToTheTimeoutSequence() throws Exception {
        MessageContext context = parked();
        SynapseException failure = new SynapseException("registry sequence cannot be built");
        deploy(context, DESTROY_SEQ, failingLookup(DESTROY_SEQ, failure));
        deploy(context, TIMEOUT_SEQ, recording(TIMEOUT_SEQ));
        String lookupLine = "Suspending store [S] could not look up the sequence [PendingDestroySeq] for key [k1],"
                + " it is treated as not deployed";

        OutcomeRunner.run(OutcomeRunner.Mode.DESTROY, context, store, KEY);

        assertEquals(Collections.singletonList(TIMEOUT_SEQ), runs);
        assertEquals(1, logLines.count(lookupLine));
        assertSame(failure, logLines.record(lookupLine).getThrown());
        assertEquals(1, logLines.count("Suspending store [S] destroying key [k1], running PendingTimeoutSeq"));
        assertTrue(transport.sent().isEmpty());

        MessageContext second = parked();
        deploy(second, DESTROY_SEQ, failingLookup(DESTROY_SEQ, failure));
        deploy(second, TIMEOUT_SEQ, failingLookup(TIMEOUT_SEQ, failure));

        OutcomeRunner.run(OutcomeRunner.Mode.DESTROY, second, store, KEY);

        assertEquals(Arrays.<Object>asList(503), transport.sent());
        assertEquals(1, logLines.count(
                "Suspending store [S] destroying key [k1], no outcome sequence deployed, answering 503"));
    }

    @Test
    public void orphanSequenceWhoseLookupThrowsRunsNothing() throws Exception {
        SynapseException failure = new SynapseException("registry sequence cannot be built");
        environment.getSynapseConfiguration().addSequence(ORPHAN_SEQ, failingLookup(ORPHAN_SEQ, failure));
        MessageContext context = OrphanContextFactory.create(environment,
                Trigger.of(BODY, "application/json", null), STORE, KEY, Contexts.CORRELATION_PROPERTY,
                SuspendConstants.REASON_NOT_FOUND);
        String lookupLine = "Suspending store [S] could not look up the sequence [CallbackOrphanSeq] for key [k1],"
                + " it is treated as not deployed";

        OutcomeRunner.run(OutcomeRunner.Mode.ORPHAN, context, store, KEY);

        assertEquals(Arrays.asList(lookupLine,
                "Suspending store [S] no parked flow for key [k1], reason NOT_FOUND, no sequence to run"),
                logLines.lines);
        assertSame(failure, logLines.record(lookupLine).getThrown());
        assertTrue(transport.sent().isEmpty());
    }

    /**
     * The JSON payload goes into the message as UTF 8 bytes whatever the default charset of the JVM is. The
     * default charset is fixed when a JVM starts, so the install runs in a JVM started with another one.
     */
    @Test
    public void jsonIsInstalledInUtf8WhateverTheDefaultCharset() throws Exception {
        String java = System.getProperty("java.home") + File.separator + "bin" + File.separator + "java";
        // The output goes to a file, so the wait has its timeout and the child is stopped if it hangs.
        File output = File.createTempFile("install-charset", ".txt");
        List<String> lines;
        int exit;
        try {
            Process child = new ProcessBuilder(java, "-Dfile.encoding=ISO-8859-1", "-cp",
                    System.getProperty("java.class.path"), InstallInAnotherCharset.class.getName())
                    .redirectErrorStream(true).redirectOutput(output).start();
            boolean ended;
            try {
                ended = child.waitFor(60, TimeUnit.SECONDS);
            } finally {
                child.destroyForcibly();
            }
            assertTrue("the child JVM ends within 60 seconds", ended);
            exit = child.exitValue();
            lines = Files.readAllLines(output.toPath(), StandardCharsets.UTF_8);
        } finally {
            Files.deleteIfExists(output.toPath());
        }
        assertEquals(lines.toString(), 0, exit);
        String charset = valueOf(lines, InstallInAnotherCharset.CHARSET);
        assertNotNull(lines.toString(), charset);
        assertEquals("the default charset of the child JVM", "ISO-8859-1", charset);
        assertEquals(hex(InstallInAnotherCharset.JSON.getBytes(StandardCharsets.UTF_8)),
                valueOf(lines, InstallInAnotherCharset.BYTES));
    }

    /**
     * Runs in its own JVM. It installs a JSON payload with characters outside ISO-8859-1 and prints the
     * default charset and the bytes of the JSON stream.
     */
    public static final class InstallInAnotherCharset {

        static final String JSON = "{\"name\":\"caf\u00e9 \u20ac \u0dc3\"}";
        static final String CHARSET = "charset=";
        static final String BYTES = "bytes=";

        public static void main(String[] args) throws Exception {
            MessageContext context = Contexts.xml("<a/>");
            OutcomeRunner.installPayload(context, Trigger.of(JSON, "application/json", null), KEY);
            System.out.println(CHARSET + Charset.defaultCharset().name());
            System.out.println(BYTES + hex(JsonUtil.jsonPayloadToByteArray(axis2(context))));
            System.exit(0);
        }
    }

    private static String valueOf(List<String> lines, String prefix) {
        for (String line : lines) {
            if (line.startsWith(prefix)) {
                return line.substring(prefix.length());
            }
        }
        return null;
    }

    private static String hex(byte[] bytes) {
        StringBuilder text = new StringBuilder();
        for (byte b : bytes) {
            text.append(String.format("%02x", b));
        }
        return text.toString();
    }

    private static SequenceMediator failingLookup(String name, RuntimeException failure) {
        SequenceMediator sequence = new SequenceMediator() {
            @Override
            public void init(SynapseEnvironment environment) {
                throw failure;
            }
        };
        sequence.setName(name);
        return sequence;
    }

    @Test
    public void orphanContextCarriesKeyStoreReasonAndRespondDone() throws Exception {
        Map<String, String> callback = new HashMap<>();
        callback.put("Authorization", "Bearer abc");
        callback.put("X-Custom", "one");
        Trigger trigger = Trigger.of(BODY, "application/problem+json", callback);

        MessageContext context = OrphanContextFactory.create(environment, trigger, STORE, KEY, "CALLBACK_KEY",
                SuspendConstants.REASON_EXPIRED_EVENT);

        assertEquals(KEY, context.getProperty("CALLBACK_KEY"));
        assertNull(context.getProperty(Contexts.CORRELATION_PROPERTY));
        assertEquals(STORE, context.getProperty(SuspendConstants.PROP_SUSPEND_STORE));
        assertEquals(SuspendConstants.REASON_EXPIRED_EVENT,
                context.getProperty(SuspendConstants.PROP_SUSPEND_REASON));
        Object state = context.getProperty(SynapseConstants.RESPONSE_STATE);
        assertTrue(state instanceof ResponseState);
        assertTrue(((ResponseState) state).isRespondDone());
        assertArrayEquals(BODY.getBytes(StandardCharsets.UTF_8), JsonUtil.jsonPayloadToByteArray(axis2(context)));
        assertEquals("application/json", axis2(context).getProperty(Constants.Configuration.MESSAGE_TYPE));
        assertEquals("application/problem+json",
                axis2(context).getProperty(Constants.Configuration.CONTENT_TYPE));
        Map<?, ?> found = headers(context);
        assertEquals(2, found.size());
        assertEquals("Bearer abc", found.get("authorization"));
        assertEquals("one", found.get("x-custom"));
        assertSame(environment, context.getEnvironment());
    }

    private MessageContext parked() throws Exception {
        MessageContext context = Contexts.parked(KEY, transport);
        ((Axis2MessageContext) context).setContinuationEnabled(true);
        context.setProperty(SynapseConstants.CONTINUATION_CALL, true);
        axis2(context).setProperty(SynapseConstants.HTTP_SC, 202);
        axis2(context).setProperty(PassThroughConstants.SC_ACCEPTED, Boolean.TRUE);
        return context;
    }

    private Step recording(final String name) {
        return new Step() {
            @Override
            public boolean mediate(MessageContext running) {
                runs.add(name);
                return true;
            }
        };
    }

    private static void deploy(MessageContext context, String name, Mediator step) {
        context.getConfiguration().addSequence(name, sequence(name, step));
    }

    private static SequenceMediator sequence(String name, Mediator step) {
        SequenceMediator sequence = new SequenceMediator();
        sequence.setName(name);
        sequence.addChild(step);
        return sequence;
    }

    private static ResumeJob job(Trigger trigger) {
        return new ResumeJob(null, null, trigger);
    }

    private static Map<String, String> parkedHeaders() {
        Map<String, String> headers = new HashMap<>();
        headers.put("X-Custom", "parked");
        headers.put("X-Parked-Only", "p");
        headers.put("content-length", "10");
        headers.put("Transfer-Encoding", "chunked");
        headers.put("connection", "keep-alive");
        headers.put("hOsT", "backend:8080");
        return headers;
    }

    private static Map<String, String> callbackHeaders() {
        Map<String, String> headers = new HashMap<>();
        headers.put("X-Custom", "callback");
        headers.put("X-Callback-Only", "c");
        headers.put("Authorization", "Bearer abc");
        headers.put("Content-Length", "20");
        headers.put("transfer-encoding", "chunked");
        headers.put("CONNECTION", "close");
        headers.put("Host", "mi:8290");
        return headers;
    }

    private static void assertFramingGone(Map<?, ?> headers) {
        for (String name : Arrays.asList("Content-Length", "Transfer-Encoding", "Connection", "Host")) {
            assertFalse(name, headers.containsKey(name));
        }
    }

    private static Map<?, ?> headers(MessageContext context) {
        return (Map<?, ?>) axis2(context).getProperty(org.apache.axis2.context.MessageContext.TRANSPORT_HEADERS);
    }

    private static int children(MessageContext context) {
        int count = 0;
        Iterator<?> children = context.getEnvelope().getBody().getChildren();
        while (children.hasNext()) {
            children.next();
            count++;
        }
        return count;
    }

    private static org.apache.axis2.context.MessageContext axis2(MessageContext context) {
        return ((Axis2MessageContext) context).getAxis2MessageContext();
    }

    private abstract static class Step extends AbstractMediator {

        @Override
        public boolean isContentAware() {
            return false;
        }
    }

    private static final class LogLines extends Handler {

        private static final Class<?>[] SOURCES = {OutcomeRunner.class, ResumeJob.class};

        final List<String> lines = new CopyOnWriteArrayList<>();
        private final List<LogRecord> records = new CopyOnWriteArrayList<>();

        // Java logging holds a logger only while something else holds it. A logger that is collected comes
        // back new and without this handler, so the handler keeps the loggers it is attached to.
        private final List<Logger> loggers = new CopyOnWriteArrayList<>();

        static LogLines attach() {
            LogLines handler = new LogLines();
            for (Class<?> source : SOURCES) {
                Logger logger = Logger.getLogger(source.getName());
                logger.addHandler(handler);
                handler.loggers.add(logger);
            }
            return handler;
        }

        void detach() {
            for (Logger logger : loggers) {
                logger.removeHandler(this);
            }
        }

        @Override
        public void publish(LogRecord record) {
            lines.add(record.getMessage());
            records.add(record);
        }

        LogRecord record(String line) {
            return records.get(lines.indexOf(line));
        }

        int count(String line) {
            return Collections.frequency(lines, line);
        }

        @Override
        public void flush() {
        }

        @Override
        public void close() {
        }

        boolean containsText(String text) {
            for (String line : lines) {
                if (line.contains(text)) {
                    return true;
                }
            }
            return false;
        }
    }
}
