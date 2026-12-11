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
import org.apache.axiom.om.OMNamespace;
import org.apache.axiom.om.OMOutputFormat;
import org.apache.axiom.om.impl.llom.OMSourcedElementImpl;
import org.apache.axiom.om.util.AXIOMUtil;
import org.apache.axiom.soap.SOAP11Constants;
import org.apache.axiom.soap.SOAPEnvelope;
import org.apache.axiom.om.OMAbstractFactory;
import org.apache.axis2.AxisFault;
import org.apache.axis2.Constants;
import org.apache.axis2.addressing.EndpointReference;
import org.apache.axis2.builder.ApplicationXMLBuilder;
import org.apache.axis2.builder.SOAPBuilder;
import org.apache.axis2.context.ConfigurationContext;
import org.apache.axis2.description.AxisOperation;
import org.apache.axis2.format.PlainTextBuilder;
import org.apache.axis2.format.PlainTextFormatter;
import org.apache.axis2.transport.MessageFormatter;
import org.apache.axis2.transport.TransportUtils;
import org.apache.axis2.transport.http.ApplicationXMLFormatter;
import org.apache.axis2.transport.http.HTTPConstants;
import org.apache.axis2.transport.http.SOAPMessageFormatter;
import org.apache.synapse.ContinuationState;
import org.apache.synapse.Mediator;
import org.apache.synapse.MessageContext;
import org.apache.synapse.SynapseConstants;
import org.apache.synapse.commons.builders.XFormURLEncodedBuilder;
import org.apache.synapse.commons.json.JsonStreamBuilder;
import org.apache.synapse.commons.json.JsonStreamFormatter;
import org.apache.synapse.commons.json.JsonUtil;
import org.apache.synapse.config.SynapseConfiguration;
import org.apache.synapse.config.xml.MediatorFactoryFinder;
import org.apache.synapse.core.SynapseEnvironment;
import org.apache.synapse.core.axis2.Axis2MessageContext;
import org.apache.synapse.core.axis2.Axis2SynapseEnvironment;
import org.apache.synapse.endpoints.AbstractEndpoint;
import org.apache.synapse.mediators.AbstractMediator;
import org.apache.synapse.mediators.TestUtils;
import org.apache.synapse.mediators.base.SequenceMediator;
import org.apache.synapse.mediators.builtin.CallMediator;
import org.apache.synapse.mediators.store.MessageStoreMediator;
import org.apache.synapse.transport.nhttp.NhttpConstants;
import org.apache.synapse.transport.passthru.PassThroughConstants;
import org.apache.synapse.transport.passthru.util.BinaryRelayBuilder;
import org.apache.synapse.transport.passthru.util.RelayConstants;
import org.apache.synapse.util.MessageHelper;
import org.junit.Assume;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.PrintWriter;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.Charset;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Properties;
import java.util.TreeMap;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * Support for the payload matrix tests. A flow here runs on a real synapse environment, so a resume goes
 * through the real continuation and the call mediator post step of the engine. The bodies are built by the
 * real builders and mediators of the engine. A payload is read the way the engine would send it.
 */
final class PayloadMatrix {

    static final String STORE = "S";
    static final String KEY = "k1";
    static final String GROUP = "group1";
    static final String PARKED = "parked";
    static final String ON_TIMEOUT = "PendingTimeoutSeq";
    static final String ON_DESTROY = "PendingDestroySeq";
    static final String ON_NOT_FOUND = "CallbackOrphanSeq";
    static final String PARKED_HEADER = "X-Parked";
    static final String CALLBACK_HEADER = "X-Callback";
    // A SOAP client sends this header with text/xml, and the engine then builds the body as SOAP.
    static final String SOAP_ACTION = "\"urn:callback\"";

    static final String NON_ASCII = "café € 😀";
    static final String FORM = "application/x-www-form-urlencoded";
    static final String ENGINE_CAN_NOT_BUILD = "the engine can not build the body, with no store in the flow";
    static final String OCTET_STREAM = "application/octet-stream";
    static final String LATIN = "café Zoë";

    private static final String NS = "http://ws.apache.org/ns/synapse";
    private static final String SOAP12_NS = "http://www.w3.org/2003/05/soap-envelope";
    private static final List<String> DROPPED_HEADERS =
            Arrays.asList("Content-Length", "Transfer-Encoding", "Connection", "Host");

    private static File blockingAxis2Xml;
    private static File blockingRepository;

    enum Family { JSON, XML, TEXT, NONE }

    private PayloadMatrix() {
    }

    /**
     * Skips a test under a default charset other than UTF 8. Engine mediators such as the payload factory and
     * the enrich with a json-eval target, and the JSON formatter, read or write text with the default charset
     * of the JVM. The product starts with UTF 8.
     */
    static void assumeUtf8Default() {
        Charset charset = Charset.defaultCharset();
        Assume.assumeTrue("the engine mediators and formatters of this test use the default charset, here "
                + charset.name() + ", the product starts with UTF-8", StandardCharsets.UTF_8.equals(charset));
    }

    static String charsetName(String charset) {
        return charset == null ? "none" : charset;
    }

    /**
     * The text of a payload that the charset can carry.
     */
    static String textFor(String charset) {
        return "ISO-8859-1".equals(charset) ? LATIN : NON_ASCII;
    }

    static String contentTypeHeader(String type, String charset) {
        return charset == null ? type : type + "; charset=" + charset;
    }

    static String mediaType(Object contentType) {
        if (!(contentType instanceof String)) {
            return null;
        }
        String value = (String) contentType;
        int semicolon = value.indexOf(';');
        if (semicolon >= 0) {
            value = value.substring(0, semicolon);
        }
        return value.trim().toLowerCase(Locale.ROOT);
    }

    static String charsetOf(Object contentType) {
        if (!(contentType instanceof String)) {
            return null;
        }
        for (String part : ((String) contentType).split(";")) {
            String trimmed = part.trim();
            if (trimmed.toLowerCase(Locale.ROOT).startsWith("charset=")) {
                String value = trimmed.substring("charset=".length()).trim();
                if (value.startsWith("\"") && value.endsWith("\"") && value.length() > 1) {
                    value = value.substring(1, value.length() - 1);
                }
                return value;
            }
        }
        return null;
    }

    static Family familyOfType(String media) {
        if (media == null) {
            return Family.NONE;
        }
        if ("application/json".equals(media) || media.endsWith("+json")) {
            return Family.JSON;
        }
        if ("application/xml".equals(media) || "text/xml".equals(media) || "application/soap+xml".equals(media)
                || media.endsWith("+xml")) {
            return Family.XML;
        }
        if ("text/plain".equals(media)) {
            return Family.TEXT;
        }
        return Family.NONE;
    }

    /**
     * The family of the formatter the engine picks for a message type.
     */
    static Family familyOfFormatter(Object messageType) {
        String type = mediaType(messageType);
        if ("application/json".equals(type)) {
            return Family.JSON;
        }
        if ("application/xml".equals(type) || "text/xml".equals(type) || "application/soap+xml".equals(type)) {
            return Family.XML;
        }
        if ("text/plain".equals(type)) {
            return Family.TEXT;
        }
        return Family.NONE;
    }

    static org.apache.axis2.context.MessageContext axis2(MessageContext context) {
        return ((Axis2MessageContext) context).getAxis2MessageContext();
    }

    // Bodies as the transport builds them

    static void arrive(org.apache.axis2.context.MessageContext axis2, String header, byte[] body,
                       Map<String, String> extraHeaders) throws Exception {
        arrive(axis2, "POST", header, body, extraHeaders);
    }

    /**
     * Fills a message the way the pass through transport leaves it after the builder ran. With a Content-Type
     * header, the content type is the header and the charset is the one it names, else UTF 8. Before the
     * build the message type is the media type of the header, but a form post takes application/xml. With no
     * Content-Type, a POST takes the content type application/octet-stream and a GET or a DELETE takes
     * application/x-www-form-urlencoded with no body, and both take the message type application/xml. The
     * build of a POST then sets the message type to the media type of the content type, as the engine does
     * when it picks the builder for that type: a form post and a POST with no Content-Type change their
     * message type there. A GET or a DELETE is not built again. The body is built by the builder the engine
     * uses for the content type. A text/xml POST with no SOAPAction header is built as plain XML, so the
     * whole envelope that was sent is the body element. A type the node has no builder for, for example
     * application/problem+json, is built here as JSON, as on a node that has a builder for it.
     */
    static void arrive(org.apache.axis2.context.MessageContext axis2, String method, String header, byte[] body,
                       Map<String, String> extraHeaders) throws Exception {
        boolean getOrDelete = "GET".equals(method) || "DELETE".equals(method);
        String contentType = header;
        if (contentType == null) {
            contentType = getOrDelete ? FORM : OCTET_STREAM;
        }
        String media = mediaType(contentType);
        Map<String, Object> headers = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
        if (header != null) {
            headers.put("Content-Type", header);
        }
        if (!getOrDelete) {
            headers.put("Content-Length", String.valueOf(body.length));
        }
        headers.putAll(extraHeaders);
        axis2.setProperty(org.apache.axis2.context.MessageContext.TRANSPORT_HEADERS, headers);
        axis2.setProperty(Constants.Configuration.HTTP_METHOD, method);
        axis2.setProperty(HTTPConstants.HTTP_METHOD, method);
        axis2.setProperty(Constants.Configuration.CONTENT_TYPE, contentType);
        axis2.setProperty(Constants.Configuration.MESSAGE_TYPE, header == null || FORM.equals(media)
                ? "application/xml" : contentType.split(";")[0].trim());
        String charset = charsetOf(contentType);
        axis2.setProperty(Constants.Configuration.CHARACTER_SET_ENCODING, charset == null ? "UTF-8" : charset);
        axis2.setProperty(PassThroughConstants.MESSAGE_BUILDER_INVOKED, Boolean.TRUE);

        if (getOrDelete) {
            axis2.setProperty(PassThroughConstants.NO_ENTITY_BODY, Boolean.TRUE);
            axis2.setEnvelope((SOAPEnvelope) buildForm(axis2, null, contentType));
            return;
        }
        if (body.length == 0 && familyOfType(media) != Family.JSON) {
            axis2.setProperty(PassThroughConstants.NO_ENTITY_BODY, Boolean.TRUE);
            axis2.setEnvelope(OMAbstractFactory.getSOAP11Factory().getDefaultEnvelope());
            return;
        }
        InputStream in = new ByteArrayInputStream(body);
        OMElement element;
        boolean soapAction = headers.containsKey("SOAPAction");
        if ("application/soap+xml".equals(media) || ("text/xml".equals(media) && soapAction)) {
            element = new SOAPBuilder().processDocument(in, contentType, axis2);
        } else if (familyOfType(media) == Family.XML) {
            element = new ApplicationXMLBuilder().processDocument(in, contentType, axis2);
        } else if ("text/plain".equals(media)) {
            element = new PlainTextBuilder().processDocument(in, contentType, axis2);
        } else if (OCTET_STREAM.equals(media)) {
            element = new BinaryRelayBuilder().processDocument(in, contentType, axis2);
        } else if (FORM.equals(media)) {
            element = buildForm(axis2, in, contentType);
        } else {
            element = new JsonStreamBuilder().processDocument(in, contentType, axis2);
        }
        axis2.setEnvelope(element instanceof SOAPEnvelope ? (SOAPEnvelope) element
                : TransportUtils.createSOAPEnvelope(element));
        axis2.setProperty(Constants.Configuration.MESSAGE_TYPE, contentType.split(";")[0].trim());
    }

    /**
     * The form builder as it runs for a call to an API, where the transport finds no operation for the
     * address. A form post gets the parameters in the XML form, a GET gets an empty body.
     */
    private static OMElement buildForm(org.apache.axis2.context.MessageContext axis2, InputStream in,
                                       String contentType) throws Exception {
        AxisOperation operation = axis2.getAxisOperation();
        axis2.setAxisOperation(null);
        axis2.setTo(new EndpointReference("/callback"));
        try {
            return new XFormURLEncodedBuilder().processDocument(in, contentType, axis2);
        } finally {
            axis2.setAxisOperation(operation);
        }
    }

    static byte[] xmlBody(String type, String charset, String payload) {
        String document = payload;
        if ("text/xml".equals(type)) {
            document = "<soapenv:Envelope xmlns:soapenv=\"" + SOAP11Constants.SOAP_ENVELOPE_NAMESPACE_URI
                    + "\"><soapenv:Body>" + payload + "</soapenv:Body></soapenv:Envelope>";
        } else if ("application/soap+xml".equals(type)) {
            document = "<soapenv:Envelope xmlns:soapenv=\"" + SOAP12_NS + "\"><soapenv:Body>" + payload
                    + "</soapenv:Body></soapenv:Envelope>";
        }
        String encoding = charset == null ? "UTF-8" : charset;
        return ("<?xml version=\"1.0\" encoding=\"" + encoding + "\"?>" + document).getBytes(
                Charset.forName(encoding));
    }

    static byte[] bytes(String text, String charset) {
        return text.getBytes(Charset.forName(charset == null ? "UTF-8" : charset));
    }

    // Mediators of the engine, built from their configuration

    static Mediator mediator(String xml) throws Exception {
        String withNamespace = xml.replaceFirst("^<([a-zA-Z]+)", "<$1 xmlns=\"" + NS + "\"");
        return MediatorFactoryFinder.getInstance().getMediator(AXIOMUtil.stringToOM(withNamespace),
                new Properties());
    }

    static String blockingAttributes() throws IOException {
        synchronized (PayloadMatrix.class) {
            if (blockingAxis2Xml == null) {
                File folder = new File("target", "payload-matrix-client");
                File repository = new File(folder, "repository");
                if (!repository.isDirectory() && !repository.mkdirs()) {
                    throw new IOException("could not create " + repository);
                }
                File axis2Xml = new File(folder, "axis2_blocking_client.xml");
                try (InputStream in = PayloadMatrix.class.getClassLoader()
                        .getResourceAsStream("org/apache/axis2/deployment/axis2_default.xml")) {
                    Files.copy(in, axis2Xml.toPath(), StandardCopyOption.REPLACE_EXISTING);
                }
                blockingRepository = repository;
                blockingAxis2Xml = axis2Xml;
            }
        }
        return " axis2xml=\"" + blockingAxis2Xml.getAbsolutePath() + "\" repository=\""
                + blockingRepository.getAbsolutePath() + "\"";
    }

    // A backend answer, the way the client worker of the transport builds it

    static final class Answer {

        final String name;
        final int status;
        final String header;
        final byte[] body;

        Answer(String name, int status, String header, byte[] body) {
            this.name = name;
            this.status = status;
            this.header = header;
            this.body = body;
        }

        org.apache.axis2.context.MessageContext build(ConfigurationContext configurationContext) throws Exception {
            org.apache.axis2.context.MessageContext response = new org.apache.axis2.context.MessageContext();
            response.setConfigurationContext(configurationContext);
            Map<String, String> extra = new HashMap<>();
            extra.put("X-Backend", "b1");
            if (body.length == 0) {
                response.setEnvelope(OMAbstractFactory.getSOAP11Factory().getDefaultEnvelope());
                Map<String, Object> headers = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
                headers.putAll(extra);
                response.setProperty(org.apache.axis2.context.MessageContext.TRANSPORT_HEADERS, headers);
                response.setProperty(PassThroughConstants.NO_ENTITY_BODY, Boolean.TRUE);
            } else {
                arrive(response, header, body, extra);
            }
            response.setProperty(PassThroughConstants.HTTP_SC, status);
            if (status == 202) {
                response.setProperty(PassThroughConstants.MESSAGE_BUILDER_INVOKED, Boolean.FALSE);
                response.setProperty(PassThroughConstants.SC_ACCEPTED, Boolean.TRUE);
            }
            if (status >= 400) {
                response.setProperty(PassThroughConstants.FAULT_MESSAGE, PassThroughConstants.TRUE);
            }
            return response;
        }
    }

    /**
     * An endpoint in place of the backend. A non blocking call keeps the message, the test answers it later.
     * A blocking call gets the answer here, the same way the blocking sender puts it on the message.
     */
    static final class Backend extends AbstractEndpoint {

        final Answer answer;
        final List<MessageContext> sent = new CopyOnWriteArrayList<>();

        Backend(Answer answer) {
            this.answer = answer;
        }

        @Override
        public void init(SynapseEnvironment synapseEnvironment) {
        }

        @Override
        public void destroy() {
        }

        @Override
        public void send(MessageContext synCtx) {
            sent.add(synCtx);
            if (synCtx.getProperty(SynapseConstants.BLOCKING_MSG_SENDER) == null) {
                return;
            }
            try {
                org.apache.axis2.context.MessageContext result =
                        answer.build(axis2(synCtx).getConfigurationContext());
                synCtx.setEnvelope(result.getEnvelope());
                if (JsonUtil.hasAJsonPayload(result)) {
                    JsonUtil.cloneJsonPayload(result, axis2(synCtx));
                }
                axis2(synCtx).setProperty(SynapseConstants.HTTP_SC, String.valueOf(answer.status));
                synCtx.setProperty(SynapseConstants.BLOCKING_SENDER_ERROR, "false");
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        }

        @Override
        protected void createJsonRepresentation() {
        }

        /**
         * Answers a non blocking call the way the callback receiver of the engine does.
         */
        void answer(MessageContext out) throws Exception {
            org.apache.axis2.context.MessageContext axisOut = axis2(out);
            org.apache.axis2.context.MessageContext response = answer.build(axisOut.getConfigurationContext());
            response.setOperationContext(axisOut.getOperationContext());
            response.setServerSide(true);
            Object contentType = response.getProperty(Constants.Configuration.CONTENT_TYPE);
            if (contentType != null) {
                response.setProperty(Constants.Configuration.MESSAGE_TYPE,
                        contentType.toString().split(";")[0].trim());
            } else {
                response.setProperty(Constants.Configuration.MESSAGE_TYPE,
                        axisOut.getProperty(Constants.Configuration.MESSAGE_TYPE));
            }
            Axis2MessageContext in = new Axis2MessageContext(response, out.getConfiguration(), out.getEnvironment());
            in.setResponse(true);
            for (Object key : out.getPropertyKeySet()) {
                in.setProperty((String) key, out.getProperty((String) key));
            }
            for (Object key : out.getVariableKeySet()) {
                in.setVariable((String) key, out.getVariable((String) key));
            }
            if (Boolean.TRUE.equals(out.getProperty(SynapseConstants.CONTINUATION_CALL))) {
                if (!out.isResponse()) {
                    in.setResponse(false);
                }
                for (ContinuationState state : out.getContinuationStateStack()) {
                    in.pushContinuationState(state);
                }
                in.getFaultStack().addAll(out.getFaultStack());
            }
            out.getEnvironment().injectMessage(in);
        }
    }

    // A flow on a real environment

    static final class Flow {

        final Axis2SynapseEnvironment environment;
        final SynapseConfiguration configuration;
        final SuspendMessageStore store;
        final List<Seen> atStore = new CopyOnWriteArrayList<>();
        final List<Seen> resumed = new CopyOnWriteArrayList<>();
        final List<Seen> timedOut = new CopyOnWriteArrayList<>();
        final List<Seen> destroyed = new CopyOnWriteArrayList<>();
        final List<Seen> notFound = new CopyOnWriteArrayList<>();
        final SequenceMediator parked;

        Flow(List<Mediator> beforeStore, String headersMode, String registryMode, long timeoutMillis,
             long graceMillis) throws Exception {
            MessageContext seed = TestUtils.getTestContext("<a/>");
            ConfigurationContext configurationContext =
                    ((Axis2SynapseEnvironment) seed.getEnvironment()).getAxis2ConfigurationContext();
            configuration = new SynapseConfiguration();
            environment = new Axis2SynapseEnvironment(configurationContext, configuration);

            store = new SuspendMessageStore();
            store.setName(STORE);
            Map<String, Object> parameters = new HashMap<>();
            parameters.put(SuspendConstants.PARAM_CORRELATION_PROPERTY, Contexts.CORRELATION_PROPERTY);
            parameters.put(SuspendConstants.PARAM_TIMEOUT, String.valueOf(timeoutMillis));
            parameters.put(SuspendConstants.PARAM_ON_TIMEOUT, ON_TIMEOUT);
            parameters.put(SuspendConstants.PARAM_ON_NOT_FOUND, ON_NOT_FOUND);
            parameters.put(SuspendConstants.PARAM_ON_DESTROY, ON_DESTROY);
            parameters.put(SuspendConstants.PARAM_MAX_ENTRIES, "100");
            parameters.put(SuspendConstants.PARAM_GRACE, String.valueOf(graceMillis));
            parameters.put(SuspendConstants.PARAM_HEADERS, headersMode);
            parameters.put(SuspendConstants.PARAM_REGISTRY, registryMode);
            store.setParameters(parameters);
            configuration.addMessageStore(STORE, store);
            store.init(environment);
            store.sweep.cancel(false);
            store.dispatcher = new Dispatcher(TestExecutors.direct(), 10);

            List<Mediator> children = new ArrayList<>(beforeStore);
            children.add(new Probe(atStore));
            children.add(storeMediator(null));
            children.add(new Probe(resumed));
            parked = sequence(PARKED, children);
            configuration.addSequence(ON_TIMEOUT, sequence(ON_TIMEOUT,
                    Collections.<Mediator>singletonList(new Probe(timedOut))));
            configuration.addSequence(ON_DESTROY, sequence(ON_DESTROY,
                    Collections.<Mediator>singletonList(new Probe(destroyed))));
            configuration.addSequence(ON_NOT_FOUND, sequence(ON_NOT_FOUND,
                    Collections.<Mediator>singletonList(new Probe(notFound))));
            configuration.addSequence(PARKED, parked);
            parked.init(environment);
        }

        private static SequenceMediator sequence(String name, List<Mediator> children) {
            SequenceMediator sequence = new SequenceMediator();
            sequence.setName(name);
            for (Mediator child : children) {
                sequence.addChild(child);
            }
            return sequence;
        }

        static MessageStoreMediator storeMediator(String action) {
            MessageStoreMediator mediator = new MessageStoreMediator();
            mediator.setMessageStoreName(STORE);
            mediator.setAction(action);
            return mediator;
        }

        MessageContext message(String key) {
            MessageContext context = environment.createMessageContext();
            context.setProperty(Contexts.CORRELATION_PROPERTY, key);
            return context;
        }

        /**
         * Runs a request through the parked sequence. The sequence stops at the call or at the store.
         */
        void request(MessageContext request) {
            parked.mediate(request);
        }

        /**
         * The callback flow: the body state mediators run first, then the store resumes.
         */
        void callback(MessageContext callback, List<Mediator> state) {
            for (Mediator mediator : state) {
                mediator.mediate(callback);
            }
            storeMediator(SuspendConstants.ACTION_RESUME).mediate(callback);
        }

        void destroy() {
            if (!store.destroyed) {
                store.destroy();
            }
        }
    }

    /**
     * Keeps a reading of the message at the point it runs.
     */
    static final class Probe extends AbstractMediator {

        private final List<Seen> seen;

        Probe(List<Seen> seen) {
            this.seen = seen;
        }

        @Override
        public boolean mediate(MessageContext synCtx) {
            seen.add(Seen.of(synCtx));
            return true;
        }

        @Override
        public boolean isContentAware() {
            return false;
        }
    }

    // A reading of a message

    static final class Seen {

        String messageType;
        String contentType;
        Object status;
        Object accepted;
        String soap;
        int elements;
        String element;
        boolean jsonStream;
        String sent;
        String sentHeader;
        // The formatter threw, sent then holds the failure.
        boolean sendFailed;
        Map<String, String> headers = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
        // The second and later values of repeated headers, as the transport keeps them, null with no such map.
        Map<String, List<String>> excessHeaders;
        Object sourceFlag;
        Object targetFlag;

        static Seen of(MessageContext context) {
            Seen seen = new Seen();
            org.apache.axis2.context.MessageContext axis2 = axis2(context);
            Object messageType = axis2.getProperty(Constants.Configuration.MESSAGE_TYPE);
            seen.messageType = messageType == null ? null : messageType.toString();
            Object contentType = axis2.getProperty(Constants.Configuration.CONTENT_TYPE);
            seen.contentType = contentType == null ? null : contentType.toString();
            seen.status = axis2.getProperty(SynapseConstants.HTTP_SC);
            seen.accepted = axis2.getProperty(PassThroughConstants.SC_ACCEPTED);
            seen.sourceFlag = context.getProperty(CallMediator.IS_SOURCE_AVAILABLE);
            seen.targetFlag = context.getProperty(CallMediator.IS_TARGET_AVAILABLE);
            SOAPEnvelope envelope = context.getEnvelope();
            seen.soap = envelope == null ? "none"
                    : SOAP11Constants.SOAP_ENVELOPE_NAMESPACE_URI.equals(envelope.getNamespace().getNamespaceURI())
                    ? "1.1" : "1.2";
            seen.jsonStream = JsonUtil.hasAJsonPayload(axis2);
            if (envelope != null && envelope.getBody() != null) {
                Iterator<?> children = envelope.getBody().getChildElements();
                while (children.hasNext()) {
                    OMElement child = (OMElement) children.next();
                    if (seen.elements == 0) {
                        try {
                            seen.element = child.toString();
                        } catch (Exception e) {
                            seen.element = "(read failed: " + e.getMessage() + ")";
                        }
                    }
                    seen.elements++;
                }
            }
            Object headers = axis2.getProperty(org.apache.axis2.context.MessageContext.TRANSPORT_HEADERS);
            if (headers instanceof Map) {
                for (Map.Entry<?, ?> header : ((Map<?, ?>) headers).entrySet()) {
                    seen.headers.put(String.valueOf(header.getKey()), String.valueOf(header.getValue()));
                }
            }
            Object excess = axis2.getProperty(NhttpConstants.EXCESS_TRANSPORT_HEADERS);
            if (excess instanceof Map) {
                seen.excessHeaders = new TreeMap<>();
                for (Map.Entry<?, ?> header : ((Map<?, ?>) excess).entrySet()) {
                    List<String> values = new ArrayList<>();
                    for (Object value : (Collection<?>) header.getValue()) {
                        values.add(String.valueOf(value));
                    }
                    seen.excessHeaders.put(String.valueOf(header.getKey()), values);
                }
            }
            String[] sent = engineSend(axis2);
            seen.sentHeader = sent[0];
            seen.sent = sent[1];
            seen.sendFailed = sent[2] != null;
            return seen;
        }

        String describe() {
            return "messageType=" + messageType + " contentType=" + contentType + " soap=" + soap
                    + " elements=" + elements + " sent=" + abbreviate(sent);
        }
    }

    static String abbreviate(String text) {
        if (text == null) {
            return "null";
        }
        String flat = text.replace('\n', ' ').replace('\t', ' ');
        return flat.length() > 160 ? flat.substring(0, 160) + "...(" + flat.length() + " chars)" : flat;
    }

    /**
     * What the engine would send for a message: the formatter picked by the message type writes the bytes
     * with the charset of the transport, and the Content-Type header is the content type of the message
     * with that charset added when it has none. The text is the bytes read with the charset of the header.
     * The third value is the failure of the formatter, null when it wrote the message.
     */
    static String[] engineSend(org.apache.axis2.context.MessageContext axis2) {
        Object messageType = axis2.getProperty(Constants.Configuration.MESSAGE_TYPE);
        MessageFormatter formatter;
        switch (familyOfFormatter(messageType)) {
            case JSON:
                formatter = new JsonStreamFormatter();
                break;
            case TEXT:
                formatter = new PlainTextFormatter();
                break;
            case XML:
                formatter = "application/xml".equals(mediaType(messageType)) ? new ApplicationXMLFormatter()
                        : new SOAPMessageFormatter();
                break;
            default:
                return new String[]{null, "(no formatter for message type " + messageType + ")", null};
        }
        OMOutputFormat format = new OMOutputFormat();
        format.setCharSetEncoding(TransportUtils.getCharSetEncoding(axis2));
        format.setSOAP11(axis2.isSOAP11());
        Object contentType = axis2.getProperty(Constants.Configuration.CONTENT_TYPE);
        String header;
        if (contentType != null) {
            header = contentType.toString();
            if (!header.contains("charset") && format.getCharSetEncoding() != null) {
                header = header + "; charset=" + format.getCharSetEncoding();
            }
        } else {
            header = formatter.getContentType(axis2, format, axis2.getSoapAction());
        }
        // The formatter marks the JSON stream to be kept. The mark is put back so that reading does not
        // change the message under test.
        Object preserve = axis2.getProperty(JsonUtil.PRESERVE_JSON_STREAM);
        try {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            if (formatter instanceof JsonStreamFormatter && !streamIsWritten(axis2)) {
                formatter.writeTo(copyOfXmlBody(axis2), format, out, true);
            } else {
                formatter.writeTo(axis2, format, out, true);
            }
            String charset = charsetOf(header);
            return new String[]{header, new String(out.toByteArray(), charset == null ? "UTF-8" : charset), null};
        } catch (Exception e) {
            return new String[]{header, "(send failed: " + e.getMessage() + ")", String.valueOf(e)};
        } finally {
            if (preserve == null) {
                axis2.removeProperty(JsonUtil.PRESERVE_JSON_STREAM);
            } else {
                axis2.setProperty(JsonUtil.PRESERVE_JSON_STREAM, preserve);
            }
        }
    }

    /**
     * The JSON stream counts only while the first element of the body is still the sourced element built
     * from it. That is the choice the JSON formatter of the engine makes, and else it writes the element.
     */
    static boolean streamIsWritten(org.apache.axis2.context.MessageContext axis2) {
        return JsonUtil.hasAJsonPayload(axis2)
                && axis2.getEnvelope().getBody().getFirstElement() instanceof OMSourcedElementImpl;
    }

    /**
     * The JSON formatter writes an XML body by first taking the namespaces out of the element. A reading
     * must not change the message under test, so the formatter writes a message that holds a copy.
     */
    static org.apache.axis2.context.MessageContext copyOfXmlBody(org.apache.axis2.context.MessageContext axis2)
            throws Exception {
        org.apache.axis2.context.MessageContext copy = new org.apache.axis2.context.MessageContext();
        copy.setEnvelope(MessageHelper.cloneSOAPEnvelope(axis2.getEnvelope()));
        Object preserveSpaces = axis2.getProperty(org.apache.synapse.commons.json.Constants.PRESERVE_SPACES);
        if (preserveSpaces != null) {
            copy.setProperty(org.apache.synapse.commons.json.Constants.PRESERVE_SPACES, preserveSpaces);
        }
        return copy;
    }

    // What the store must do with a callback

    static final class Expected {

        final String kind;
        final Family family;
        final String text;
        final String reason;
        final boolean reasonPrefix;
        // The text the sender or a mediator wrote. When it is set, a resumed payload must hold it.
        final String senderText;

        private Expected(String kind, Family family, String text, String reason, boolean reasonPrefix,
                         String senderText) {
            this.kind = kind;
            this.family = family;
            this.text = text;
            this.reason = reason;
            this.reasonPrefix = reasonPrefix;
            this.senderText = senderText;
        }

        static Expected resume(Family family, String text) {
            return new Expected("PASS", family, text, null, false, null);
        }

        static Expected refused(String reason) {
            return new Expected("REFUSED", Family.NONE, null, reason, false, null);
        }

        /**
         * The charset is honoured or the callback is refused. So a resumed payload must hold the text that
         * the sender or the last mediator wrote, as it was written.
         */
        Expected keeping(String text) {
            return new Expected(kind, family, this.text, reason, reasonPrefix, text);
        }

        boolean sameReason(String actual) {
            return actual != null && (reasonPrefix ? actual.startsWith(reason) : reason.equals(actual));
        }

        String senderTextProblem(Seen seen) {
            if (senderText == null || (seen.sent != null && seen.sent.contains(senderText))
                    || (seen.element != null && seen.element.contains(senderText))) {
                return null;
            }
            return "the text that was written, " + senderText + ", is not in the payload";
        }

        String describe() {
            if ("REFUSED".equals(kind)) {
                return "REFUSED " + reason + (reasonPrefix ? "..." : "");
            }
            return "PASS " + family + " " + abbreviate(text);
        }
    }

    /**
     * The expected outcome for the callback message as it stands at the store. The message type decides the
     * family, the content type only when there is no message type. A body that is the binary wrapper of the
     * engine is refused in both families, the reason names the content type, or application/octet-stream when
     * a mediator set a JSON or XML content type after the body was kept as bytes. A body element named Fault
     * in the SOAP 1.1 or 1.2 envelope namespace is refused in both families. A JSON stream counts only
     * while the first element of the body is the sourced element built from it, and it is read with the
     * charset that the content type names, else as UTF 8, and US ASCII counts as UTF 8. Where another charset
     * is named and the bytes are well formed UTF 8 with a byte outside ASCII, the store can not tell the text
     * and refuses with "reads as UTF 8". Read in another charset, the text must pass the JSON check of the
     * install, else it is not valid in that charset. With no such stream, a JSON body is the XML form written
     * as JSON. The engine builds the XML form of a JSON stream as UTF 8, so where another charset is named, a
     * form with a replacement character has lost the text, a form with other text outside ASCII reads as UTF
     * 8, and a form that is only ASCII passes. In the XML family with such a stream, under UTF 8 or no
     * charset, bytes that are not well formed UTF 8 are not valid in UTF 8. Under another charset,
     * bytes outside ASCII read as UTF 8 when they are well formed UTF 8, else the text is lost. After that,
     * in every family, when the charset that the transport recorded at arrival is neither UTF 8 nor US ASCII
     * and the payload holds a replacement character, the text is lost and the reason names that charset. The
     * record is used for nothing else. A body is empty only when it has no content, and more than one body
     * element is refused in both families. The size counts the payload as stored, in UTF 8.
     */
    static Expected expected(MessageContext callback, String key, long limit) throws Exception {
        org.apache.axis2.context.MessageContext axis2 = axis2(callback);
        Object contentType = axis2.getProperty(Constants.Configuration.CONTENT_TYPE);
        Object messageType = axis2.getProperty(Constants.Configuration.MESSAGE_TYPE);
        String media = messageType instanceof String && !((String) messageType).trim().isEmpty()
                ? mediaType(messageType) : null;
        if (media == null && contentType instanceof String && !((String) contentType).trim().isEmpty()) {
            media = mediaType(contentType);
        }
        if (media == null) {
            return Expected.refused(String.format(SuspendConstants.MSG_TRIGGER_CONTENT_TYPE, key, "none"));
        }
        Family family = familyOfType(media);
        if (family != Family.JSON && family != Family.XML) {
            return Expected.refused(String.format(SuspendConstants.MSG_TRIGGER_CONTENT_TYPE, key, media));
        }
        List<OMElement> elements = new ArrayList<>();
        Iterator<?> children = callback.getEnvelope().getBody().getChildElements();
        while (children.hasNext()) {
            elements.add((OMElement) children.next());
        }
        if (!elements.isEmpty() && RelayConstants.BINARY_CONTENT_QNAME.equals(elements.get(0).getQName())) {
            String type = mediaType(contentType);
            Family typeFamily = familyOfType(type);
            return Expected.refused(String.format(SuspendConstants.MSG_TRIGGER_CONTENT_TYPE, key, type == null
                    ? "none" : typeFamily == Family.JSON || typeFamily == Family.XML ? OCTET_STREAM : type));
        }
        OMNamespace firstNamespace = elements.isEmpty() ? null : elements.get(0).getNamespace();
        if (firstNamespace != null && "Fault".equals(elements.get(0).getLocalName())
                && (SOAP11Constants.SOAP_ENVELOPE_NAMESPACE_URI.equals(firstNamespace.getNamespaceURI())
                || SOAP12_NS.equals(firstNamespace.getNamespaceURI()))) {
            return Expected.refused(String.format(SuspendConstants.MSG_TRIGGER_SOAP_FAULT, key));
        }
        String named = charsetOf(contentType);
        Charset charset = StandardCharsets.UTF_8;
        if (named != null && !named.trim().isEmpty()) {
            try {
                charset = Charset.forName(named.trim());
            } catch (IllegalArgumentException e) {
                return Expected.refused(String.format(SuspendConstants.MSG_TRIGGER_CHARSET_UNKNOWN, key, named));
            }
        }
        boolean utf8 = StandardCharsets.UTF_8.equals(charset) || StandardCharsets.US_ASCII.equals(charset);
        boolean stream = streamIsWritten(axis2);
        String text;
        if (family == Family.JSON && stream) {
            byte[] bytes = JsonUtil.jsonPayloadToByteArray(axis2);
            if (bytes == null || bytes.length == 0) {
                return Expected.refused(String.format(SuspendConstants.MSG_TRIGGER_BODY_EMPTY, key));
            }
            if (!utf8 && outsideAscii(bytes) && readsAs(bytes, StandardCharsets.UTF_8) != null) {
                return Expected.refused(String.format(SuspendConstants.MSG_TRIGGER_CHARSET_AMBIGUOUS, key,
                        charset.name()));
            }
            text = readsAs(bytes, utf8 ? StandardCharsets.UTF_8 : charset);
            if (text == null || (!utf8 && !jsonForTheInstall(text))) {
                return Expected.refused(String.format(SuspendConstants.MSG_TRIGGER_CHARSET_INVALID, key,
                        (utf8 ? StandardCharsets.UTF_8 : charset).name()));
            }
        } else {
            if (elements.isEmpty()) {
                return Expected.refused(String.format(SuspendConstants.MSG_TRIGGER_BODY_EMPTY, key));
            }
            if (elements.size() > 1) {
                return Expected.refused(String.format(SuspendConstants.MSG_TRIGGER_MULTIPLE_ELEMENTS, key));
            }
            if (family == Family.XML) {
                if (stream) {
                    // The body is the XML form the engine built from the stream, read as UTF 8.
                    byte[] bytes = JsonUtil.jsonPayloadToByteArray(axis2);
                    boolean wellFormed = readsAs(bytes, StandardCharsets.UTF_8) != null;
                    if (utf8 && !wellFormed) {
                        return Expected.refused(String.format(SuspendConstants.MSG_TRIGGER_CHARSET_INVALID, key,
                                StandardCharsets.UTF_8.name()));
                    }
                    if (!utf8 && outsideAscii(bytes)) {
                        return Expected.refused(String.format(wellFormed
                                ? SuspendConstants.MSG_TRIGGER_CHARSET_AMBIGUOUS
                                : SuspendConstants.MSG_TRIGGER_CHARSET_LOST, key, charset.name()));
                    }
                }
                text = elements.get(0).toString();
            } else {
                OMOutputFormat format = new OMOutputFormat();
                format.setCharSetEncoding("UTF-8");
                ByteArrayOutputStream out = new ByteArrayOutputStream();
                new JsonStreamFormatter().writeTo(copyOfXmlBody(axis2), format, out, true);
                text = new String(out.toByteArray(), StandardCharsets.UTF_8);
                if (text.isEmpty()) {
                    return Expected.refused(String.format(SuspendConstants.MSG_TRIGGER_BODY_EMPTY, key));
                }
                if (!utf8 && outsideAscii(text.getBytes(StandardCharsets.UTF_8))) {
                    return Expected.refused(String.format(text.indexOf('\uFFFD') >= 0
                            ? SuspendConstants.MSG_TRIGGER_CHARSET_LOST
                            : SuspendConstants.MSG_TRIGGER_CHARSET_AMBIGUOUS, key, charset.name()));
                }
            }
        }
        Charset recorded = recordedCharset(axis2.getProperty(Constants.Configuration.CHARACTER_SET_ENCODING));
        if (recorded != null && text.indexOf('\uFFFD') >= 0) {
            return Expected.refused(String.format(SuspendConstants.MSG_TRIGGER_CHARSET_LOST, key, recorded.name()));
        }
        long size = text.getBytes(StandardCharsets.UTF_8).length;
        Object headers = axis2.getProperty(org.apache.axis2.context.MessageContext.TRANSPORT_HEADERS);
        if (headers instanceof Map) {
            for (Map.Entry<?, ?> header : ((Map<?, ?>) headers).entrySet()) {
                if (header.getKey() instanceof String && header.getValue() instanceof String) {
                    size += ((String) header.getKey()).getBytes(StandardCharsets.UTF_8).length;
                    size += ((String) header.getValue()).getBytes(StandardCharsets.UTF_8).length;
                }
            }
        }
        if (size > limit) {
            return Expected.refused(String.format(SuspendConstants.MSG_TRIGGER_TOO_LARGE, key, size, limit));
        }
        return Expected.resume(family, text);
    }

    /**
     * The charset recorded at arrival when it is neither UTF 8 nor US ASCII, else null. A record that is
     * empty or not known counts as UTF 8.
     */
    private static Charset recordedCharset(Object record) {
        if (!(record instanceof String) || ((String) record).trim().isEmpty()) {
            return null;
        }
        try {
            Charset charset = Charset.forName(((String) record).trim());
            return StandardCharsets.UTF_8.equals(charset) || StandardCharsets.US_ASCII.equals(charset)
                    ? null : charset;
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    /**
     * The JSON check that the install makes at the resume, on a message of its own.
     */
    private static boolean jsonForTheInstall(String text) {
        try {
            return JsonUtil.getNewJsonPayload(new org.apache.axis2.context.MessageContext(),
                    new ByteArrayInputStream(text.getBytes(StandardCharsets.UTF_8)), false, false) != null;
        } catch (AxisFault e) {
            return false;
        }
    }

    private static boolean outsideAscii(byte[] bytes) {
        for (byte b : bytes) {
            if ((b & 0xff) >= 0x80) {
                return true;
            }
        }
        return false;
    }

    /**
     * The bytes read with the charset, or null when they are not valid in it.
     */
    private static String readsAs(byte[] bytes, Charset charset) {
        try {
            return charset.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(bytes)).toString();
        } catch (CharacterCodingException e) {
            return null;
        }
    }

    // Grades

    static final class Result {

        final String grade;
        final boolean matches;
        final String did;
        final String detail;

        Result(String grade, boolean matches, String did, String detail) {
            this.grade = grade;
            this.matches = matches;
            this.did = did;
            this.detail = detail;
        }
    }

    /**
     * Grades what the store did against the expected value. A resume is checked on the bytes the engine
     * would send, on the two types, on the SOAP version for text/xml and application/soap+xml, on the
     * charset UTF 8 the payload is installed in, and for a resumed flow on the status and the headers.
     */
    static Result grade(Expected expected, Throwable refusal, Seen seen, String headersMode,
                        Map<String, String> parkedHeaders, Map<String, String> callbackHeaders) {
        boolean resume = headersMode != null;
        if (refusal != null) {
            String reason = refusal.getMessage();
            String did = "REFUSED " + reason;
            if ("REFUSED".equals(expected.kind)) {
                boolean same = expected.sameReason(reason);
                return new Result("REFUSED", same, did, same ? "" : "another reason than expected");
            }
            return new Result("REFUSED", false, did, "a resume of this payload is expected");
        }
        if (seen == null) {
            return new Result("ERROR", false, "no refusal and the flow did not continue", "");
        }
        Family sentFamily = familyOfFormatter(seen.messageType);
        Family typeFamily = familyOfType(mediaType(seen.contentType));
        String typeProblem = null;
        if (sentFamily != typeFamily) {
            typeProblem = "message type " + seen.messageType + " and content type " + seen.contentType
                    + " are of different families";
        }
        if ("REFUSED".equals(expected.kind)) {
            return new Result(typeProblem == null ? "PASS" : "WRONG TYPE", false, "RESUMED " + seen.describe(),
                    "a refusal of this callback is expected");
        }
        String payloadProblem = null;
        if (seen.sendFailed) {
            payloadProblem = "the formatter failed: " + seen.sent;
        } else if (expected.family == Family.JSON) {
            if (!expected.text.equals(seen.sent)) {
                payloadProblem = "sent " + abbreviate(seen.sent) + " expected " + abbreviate(expected.text);
            }
        } else if (seen.elements != 1 || !expected.text.equals(seen.element)) {
            payloadProblem = "body has " + seen.elements + " elements, first " + abbreviate(seen.element)
                    + " expected " + abbreviate(expected.text);
        }
        if (payloadProblem == null) {
            payloadProblem = expected.senderTextProblem(seen);
        }
        if (payloadProblem == null && !"UTF-8".equalsIgnoreCase(charsetOf(seen.sentHeader))) {
            payloadProblem = "the payload is sent with " + seen.sentHeader + ", not in UTF 8";
        }
        if (payloadProblem != null) {
            return new Result("WRONG PAYLOAD", false, "RESUMED " + seen.describe(), payloadProblem);
        }
        if (typeProblem == null && sentFamily != expected.family) {
            typeProblem = "message type " + seen.messageType + " does not match a " + expected.family + " payload";
        }
        if (typeProblem == null && "text/xml".equals(mediaType(seen.messageType)) && !"1.1".equals(seen.soap)) {
            typeProblem = "message type text/xml on a SOAP " + seen.soap + " envelope";
        }
        if (typeProblem == null && "application/soap+xml".equals(mediaType(seen.messageType))
                && !"1.2".equals(seen.soap)) {
            typeProblem = "message type application/soap+xml on a SOAP " + seen.soap + " envelope";
        }
        if (typeProblem != null) {
            return new Result("WRONG TYPE", false, "RESUMED " + seen.describe(), typeProblem);
        }
        if (resume) {
            if (seen.status != null || Boolean.TRUE.equals(seen.accepted)) {
                return new Result("ERROR", false, "RESUMED " + seen.describe(),
                        "status left on the message: HTTP_SC=" + seen.status + " accepted=" + seen.accepted);
            }
            String headerProblem = headerProblem(seen, SuspendConstants.HEADERS_KEEP.equals(headersMode)
                    ? parkedHeaders : callbackHeaders);
            if (headerProblem != null) {
                return new Result("ERROR", false, "RESUMED " + seen.describe(), headerProblem);
            }
        }
        return new Result("PASS", true, "RESUMED " + seen.describe(), "");
    }

    /**
     * The headers of a resumed message are the parked headers for keep and the callback headers for
     * replace, without the hop headers, and with the Content-Type of the callback.
     */
    private static String headerProblem(Seen seen, Map<String, String> source) {
        Map<String, String> expected = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
        for (Map.Entry<String, String> header : source.entrySet()) {
            if (!DROPPED_HEADERS.contains(header.getKey()) && !"Content-Type".equalsIgnoreCase(header.getKey())) {
                expected.put(header.getKey(), header.getValue());
            }
        }
        expected.put("Content-Type", mediaType(seen.contentType));
        if (!expected.equals(seen.headers)) {
            return "headers " + seen.headers + " expected " + expected;
        }
        return null;
    }

    // Evidence

    static final class Report {

        private final String side;
        private final List<String> lines = Collections.synchronizedList(new ArrayList<String>());

        Report(String side) {
            this.side = side;
        }

        void add(String cell, Result result, Expected expected, String extra) {
            line(cell + "\t" + result.grade + "\t" + (result.matches ? "expected" : "not expected")
                    + "\t" + result.did + "\t" + expected.describe() + "\t" + result.detail + "\t"
                    + (extra == null ? "" : extra));
        }

        void add(String cell, String grade, boolean matches, String did, String expected, String detail) {
            line(cell + "\t" + grade + "\t" + (matches ? "expected" : "not expected") + "\t" + did
                    + "\t" + expected + "\t" + detail + "\t");
        }

        /**
         * One line per cell. A message of an exception can hold line breaks.
         */
        private void line(String text) {
            lines.add(text.replace('\r', ' ').replace('\n', ' '));
        }

        void write() throws IOException {
            File folder = new File("target", "payload-matrix");
            if (!folder.isDirectory() && !folder.mkdirs()) {
                throw new IOException("could not create " + folder);
            }
            List<String> sorted;
            synchronized (lines) {
                sorted = new ArrayList<>(lines);
            }
            Collections.sort(sorted);
            try (PrintWriter out = new PrintWriter(new File(folder, side + ".tsv"), "UTF-8")) {
                out.println("cell\tgrade\tas expected\tstore did\texpected\tdetail\tmore");
                for (String line : sorted) {
                    out.println(line);
                }
            }
        }
    }
}
