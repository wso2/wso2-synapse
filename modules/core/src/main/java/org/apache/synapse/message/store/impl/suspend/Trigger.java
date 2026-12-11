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

import org.apache.axiom.om.OMAttribute;
import org.apache.axiom.om.OMContainer;
import org.apache.axiom.om.OMElement;
import org.apache.axiom.om.OMNamespace;
import org.apache.axiom.om.impl.llom.OMSourcedElementImpl;
import org.apache.axiom.soap.SOAP11Constants;
import org.apache.axiom.soap.SOAP12Constants;
import org.apache.axis2.AxisFault;
import org.apache.axis2.Constants;
import org.apache.axis2.builder.BuilderUtil;
import org.apache.synapse.MessageContext;
import org.apache.synapse.SynapseException;
import org.apache.synapse.commons.json.JsonUtil;
import org.apache.synapse.core.axis2.Axis2MessageContext;
import org.apache.synapse.transport.passthru.PassThroughConstants;
import org.apache.synapse.transport.passthru.util.RelayConstants;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.Charset;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

public final class Trigger {

    private static final char REPLACEMENT_CHARACTER = '\uFFFD';

    private final String payload;
    private final String contentType;
    private final Map<String, String> headers;
    private final boolean json;

    private Trigger(String payload, String contentType, Map<String, String> headers, boolean json) {
        this.payload = payload;
        this.contentType = contentType;
        this.headers = headers;
        this.json = json;
    }

    public String payload() {
        return payload;
    }

    public String contentType() {
        return contentType;
    }

    public Map<String, String> headers() {
        return headers;
    }

    public boolean json() {
        return json;
    }

    /**
     * Reads the callback as the engine would send it. The message type decides JSON or XML, as it picks the
     * formatter, and the content type counts only when there is no message type. A JSON body is read from its
     * JSON stream while the first element is the sourced element built from that stream, the choice the JSON
     * formatter makes, in the charset that the content type names, else in UTF 8. US ASCII counts as UTF 8.
     * The charset that the transport recorded at arrival does not choose the charset, as a mediator that
     * writes a new stream leaves it as it was. When another charset is named and the stream is valid UTF 8
     * with text outside ASCII, the stream can be a mediator's UTF 8 text or text of the named charset, so it
     * is refused. Read in another charset, the text must also pass the JSON check that the install makes. In
     * every other case the body is the XML form written as JSON, also when a mediator replaced the element
     * and the old stream is still on the message. The engine builds the XML form of a JSON stream as UTF 8,
     * so where that form is read under another charset and holds text outside ASCII, it is refused. A body
     * that the engine keeps as bytes, and a body that is a SOAP fault, are refused in both families. An XML
     * body is read with the namespaces in scope on it. The charset recorded at arrival is used only for one
     * check: when it is not UTF 8, a payload that holds the replacement character is refused as lost, as a
     * mediator read that text in the wrong charset before the store. The size limit counts the UTF 8 bytes of
     * the payload as stored.
     */
    public static Trigger from(MessageContext triggering, String key, long limitBytes) throws SynapseException {
        org.apache.axis2.context.MessageContext axis2Context =
                ((Axis2MessageContext) triggering).getAxis2MessageContext();

        Object contentTypeProperty = axis2Context.getProperty(Constants.Configuration.CONTENT_TYPE);
        String contentType = mediaType(axis2Context.getProperty(Constants.Configuration.MESSAGE_TYPE));
        if (contentType == null) {
            contentType = mediaType(contentTypeProperty);
        }
        if (contentType == null) {
            throw new SynapseException(String.format(SuspendConstants.MSG_TRIGGER_CONTENT_TYPE, key, "none"));
        }

        boolean json = isJson(contentType);
        if (!json && !isXml(contentType)) {
            throw new SynapseException(String.format(SuspendConstants.MSG_TRIGGER_CONTENT_TYPE, key, contentType));
        }

        OMElement first = triggering.getEnvelope().getBody().getFirstElement();
        if (first != null && RelayConstants.BINARY_CONTENT_QNAME.equals(first.getQName())) {
            // A body the engine keeps as bytes, for example a post with no content type. When a mediator set
            // a JSON or XML type after that, the type of the bytes is named.
            String type = mediaType(contentTypeProperty);
            if (type == null) {
                type = "none";
            } else if (isJson(type) || isXml(type)) {
                type = PassThroughConstants.DEFAULT_CONTENT_TYPE;
            }
            throw new SynapseException(String.format(SuspendConstants.MSG_TRIGGER_CONTENT_TYPE, key, type));
        }
        // A SOAP fault is refused in both families. An element named Fault in another namespace, or a fault
        // inside another body element, is a normal payload.
        if (first != null && "Fault".equals(first.getLocalName()) && first.getNamespace() != null
                && isSoapEnvelope(first.getNamespace().getNamespaceURI())) {
            throw new SynapseException(String.format(SuspendConstants.MSG_TRIGGER_SOAP_FAULT, key));
        }

        // The JSON formatter of the engine writes the stream only while the first element is the sourced
        // element built from it, and else writes the element. A mediator that puts a plain element in its
        // place, for example a script with setPayloadXML, leaves the old stream on the message. The store
        // makes the same choice as the formatter, so such a body is read from the element.
        boolean stream = first instanceof OMSourcedElementImpl && JsonUtil.hasAJsonPayload(axis2Context);
        String payload;
        // The UTF 8 byte count of the payload when it is known with no extra pass, else -1.
        long payloadBytes = -1;
        String namedCharset = contentTypeProperty instanceof String
                ? BuilderUtil.extractCharSetValue((String) contentTypeProperty) : null;
        if (json) {
            if (stream) {
                Charset charset = charset(namedCharset, key);
                byte[] bytes = streamBytes(axis2Context, key);
                if (bytes.length == 0) {
                    throw new SynapseException(String.format(SuspendConstants.MSG_TRIGGER_BODY_EMPTY, key));
                }
                if (!StandardCharsets.UTF_8.equals(charset) && hasByteAboveAscii(bytes) && isUtf8(bytes)) {
                    throw new SynapseException(String.format(SuspendConstants.MSG_TRIGGER_CHARSET_AMBIGUOUS, key,
                            charset.name()));
                }
                try {
                    payload = charset.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                            .onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(bytes)).toString();
                } catch (CharacterCodingException e) {
                    throw new SynapseException(String.format(SuspendConstants.MSG_TRIGGER_CHARSET_INVALID, key,
                            charset.name()), e);
                }
                // Bytes of another charset can read without an error and still not be JSON, for example UTF 8
                // text of only ASCII under a content type that names UTF 16. The install would fail at the
                // resume, so the callback is refused here.
                if (!StandardCharsets.UTF_8.equals(charset) && !installsAsJson(payload)) {
                    throw new SynapseException(String.format(SuspendConstants.MSG_TRIGGER_CHARSET_INVALID, key,
                            charset.name()));
                }
                if (StandardCharsets.UTF_8.equals(charset)) {
                    payloadBytes = bytes.length;
                }
            } else {
                OMElement element = onlyElement(triggering, key);
                Charset charset = charset(namedCharset, key);
                // The conversion removes the namespaces of the element it is given, and the callback flow
                // goes on with its own body, so a copy is converted. The formatter passes the preserve spaces
                // setting only when the message has no JSON stream. With a stream left on the message it
                // converts the element with no settings, and so does the store.
                Map<String, Object> properties = null;
                if (!(axis2Context.getProperty(org.apache.synapse.commons.json.Constants
                        .ORG_APACHE_SYNAPSE_COMMONS_JSON_JSON_INPUT_STREAM) instanceof InputStream)) {
                    properties = new HashMap<>();
                    properties.put(org.apache.synapse.commons.json.Constants.PRESERVE_SPACES,
                            axis2Context.getProperty(org.apache.synapse.commons.json.Constants.PRESERVE_SPACES));
                }
                ByteArrayOutputStream out = new ByteArrayOutputStream();
                try {
                    JsonUtil.writeAsJson(element.cloneOMElement(), out, properties, null,
                            StandardCharsets.UTF_8.name());
                } catch (Exception e) {
                    throw new SynapseException(String.format(SuspendConstants.MSG_TRIGGER_READ_FAILED, key,
                            e.getMessage()), e);
                }
                if (out.size() == 0) {
                    throw new SynapseException(String.format(SuspendConstants.MSG_TRIGGER_BODY_EMPTY, key));
                }
                payload = new String(out.toByteArray(), StandardCharsets.UTF_8);
                // The engine builds the XML form of a JSON stream as UTF 8. Under a content type that names
                // another charset, a replacement character shows that the text was lost in that form. Other
                // text outside ASCII can be the lost text or text a mediator wrote, which can not be told.
                if (!StandardCharsets.UTF_8.equals(charset) && hasCharAboveAscii(payload)) {
                    String reason = payload.indexOf(REPLACEMENT_CHARACTER) >= 0
                            ? SuspendConstants.MSG_TRIGGER_CHARSET_LOST
                            : SuspendConstants.MSG_TRIGGER_CHARSET_AMBIGUOUS;
                    throw new SynapseException(String.format(reason, key, charset.name()));
                }
            }
        } else {
            OMElement element = onlyElement(triggering, key);
            if (stream) {
                // The body is the XML form of a JSON stream, and the engine reads the stream as UTF 8 to build
                // that form.
                Charset charset = charset(namedCharset, key);
                byte[] bytes = streamBytes(axis2Context, key);
                if (StandardCharsets.UTF_8.equals(charset)) {
                    if (!isUtf8(bytes)) {
                        throw new SynapseException(String.format(SuspendConstants.MSG_TRIGGER_CHARSET_INVALID, key,
                                charset.name()));
                    }
                } else if (hasByteAboveAscii(bytes)) {
                    String reason = isUtf8(bytes)
                            ? SuspendConstants.MSG_TRIGGER_CHARSET_AMBIGUOUS
                            : SuspendConstants.MSG_TRIGGER_CHARSET_LOST;
                    throw new SynapseException(String.format(reason, key, charset.name()));
                }
            }
            try {
                payload = withNamespacesInScope(element);
            } catch (Exception e) {
                throw new SynapseException(String.format(SuspendConstants.MSG_TRIGGER_READ_FAILED, key,
                        e.getMessage()), e);
            }
        }

        // A mediator that read a stream of another charset as UTF 8 left the replacement character in the
        // text, and a later change of the type can remove the named charset. The charset that the transport
        // recorded at arrival is used only to find that. A UTF 8 arrival is not scanned.
        Charset recorded = recordedCharset(axis2Context);
        if (recorded != null && payload.indexOf(REPLACEMENT_CHARACTER) >= 0) {
            throw new SynapseException(String.format(SuspendConstants.MSG_TRIGGER_CHARSET_LOST, key,
                    recorded.name()));
        }

        Map<String, String> headers = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
        Object transportHeaders = axis2Context.getProperty(org.apache.axis2.context.MessageContext.TRANSPORT_HEADERS);
        if (transportHeaders instanceof Map) {
            for (Map.Entry<?, ?> header : ((Map<?, ?>) transportHeaders).entrySet()) {
                if (header.getKey() instanceof String && header.getValue() instanceof String) {
                    headers.put((String) header.getKey(), (String) header.getValue());
                }
            }
        }

        long size = payloadBytes >= 0 ? payloadBytes : payload.getBytes(StandardCharsets.UTF_8).length;
        for (Map.Entry<String, String> header : headers.entrySet()) {
            size += header.getKey().getBytes(StandardCharsets.UTF_8).length;
            size += header.getValue().getBytes(StandardCharsets.UTF_8).length;
        }
        if (size > limitBytes) {
            throw new SynapseException(String.format(SuspendConstants.MSG_TRIGGER_TOO_LARGE, key, size, limitBytes));
        }

        return new Trigger(payload, contentType, Collections.unmodifiableMap(headers), json);
    }

    public static Trigger of(String payload, String contentType, Map<String, String> headers) {
        Map<String, String> copy = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
        if (headers != null) {
            copy.putAll(headers);
        }
        return new Trigger(payload, contentType, Collections.unmodifiableMap(copy), isJson(contentType));
    }

    private static OMElement onlyElement(MessageContext triggering, String key) {
        Iterator<?> children = triggering.getEnvelope().getBody().getChildElements();
        if (!children.hasNext()) {
            throw new SynapseException(String.format(SuspendConstants.MSG_TRIGGER_BODY_EMPTY, key));
        }
        OMElement element = (OMElement) children.next();
        if (children.hasNext()) {
            throw new SynapseException(String.format(SuspendConstants.MSG_TRIGGER_MULTIPLE_ELEMENTS, key));
        }
        return element;
    }

    /**
     * The element as text, with every namespace that is in scope on it in the callback declared on it, so a
     * prefix that is used only in a text or an attribute value still resolves after the resume. A prefix that
     * the element declares, or uses in its own name or in the name of an attribute, keeps its binding, and a
     * nearer ancestor wins over a farther one. The binding of the SOAP envelope namespace is not copied, an
     * element that uses it in its own name declares it anyway. The default namespace of an ancestor is copied
     * only to an element whose name has a prefix, as an element with no prefix takes the default namespace of
     * its own name. When nothing is missing, the text is the element as it is.
     */
    private static String withNamespacesInScope(OMElement element) {
        Map<String, String> inherited = new LinkedHashMap<>();
        Set<String> seen = new HashSet<>();
        for (OMContainer parent = element.getParent(); parent instanceof OMElement;
             parent = ((OMElement) parent).getParent()) {
            Iterator<?> declared = ((OMElement) parent).getAllDeclaredNamespaces();
            while (declared.hasNext()) {
                OMNamespace namespace = (OMNamespace) declared.next();
                String prefix = prefixOf(namespace);
                String uri = namespace.getNamespaceURI() == null ? "" : namespace.getNamespaceURI();
                if (seen.add(prefix) && !uri.isEmpty() && !isSoapEnvelope(uri)) {
                    inherited.put(prefix, uri);
                }
            }
        }
        if (inherited.isEmpty()) {
            return element.toString();
        }
        Iterator<?> declared = element.getAllDeclaredNamespaces();
        while (declared.hasNext()) {
            inherited.remove(prefixOf((OMNamespace) declared.next()));
        }
        inherited.remove(prefixOf(element.getNamespace()));
        Iterator<?> attributes = element.getAllAttributes();
        while (attributes.hasNext()) {
            OMNamespace namespace = ((OMAttribute) attributes.next()).getNamespace();
            if (namespace != null && !prefixOf(namespace).isEmpty()) {
                inherited.remove(prefixOf(namespace));
            }
        }
        if (inherited.isEmpty()) {
            return element.toString();
        }
        OMElement copy = element.cloneOMElement();
        for (Map.Entry<String, String> namespace : inherited.entrySet()) {
            if (namespace.getKey().isEmpty()) {
                copy.declareDefaultNamespace(namespace.getValue());
            } else {
                copy.declareNamespace(namespace.getValue(), namespace.getKey());
            }
        }
        return copy.toString();
    }

    private static boolean isSoapEnvelope(String uri) {
        return SOAP11Constants.SOAP_ENVELOPE_NAMESPACE_URI.equals(uri)
                || SOAP12Constants.SOAP_ENVELOPE_NAMESPACE_URI.equals(uri);
    }

    private static String prefixOf(OMNamespace namespace) {
        return namespace == null || namespace.getPrefix() == null ? "" : namespace.getPrefix();
    }

    private static byte[] streamBytes(org.apache.axis2.context.MessageContext axis2Context, String key) {
        byte[] bytes;
        try {
            bytes = JsonUtil.jsonPayloadToByteArray(axis2Context);
        } catch (Exception e) {
            throw new SynapseException(String.format(SuspendConstants.MSG_TRIGGER_READ_FAILED, key,
                    e.getMessage()), e);
        }
        return bytes == null ? new byte[0] : bytes;
    }

    /**
     * The charset that the content type names, else UTF 8. US ASCII is a subset of UTF 8 and counts as UTF 8.
     */
    private static Charset charset(String name, String key) {
        if (name == null || name.trim().isEmpty()) {
            return StandardCharsets.UTF_8;
        }
        Charset charset;
        try {
            charset = Charset.forName(name.trim());
        } catch (IllegalArgumentException e) {
            throw new SynapseException(String.format(SuspendConstants.MSG_TRIGGER_CHARSET_UNKNOWN, key, name), e);
        }
        return StandardCharsets.US_ASCII.equals(charset) ? StandardCharsets.UTF_8 : charset;
    }

    /**
     * The charset that the transport recorded at arrival when it is one other than UTF 8 and US ASCII, else
     * null. A record that is empty or not known counts as UTF 8 here.
     */
    private static Charset recordedCharset(org.apache.axis2.context.MessageContext axis2Context) {
        Object record = axis2Context.getProperty(Constants.Configuration.CHARACTER_SET_ENCODING);
        if (!(record instanceof String) || ((String) record).trim().isEmpty()) {
            return null;
        }
        Charset charset;
        try {
            charset = Charset.forName(((String) record).trim());
        } catch (IllegalArgumentException e) {
            return null;
        }
        return StandardCharsets.UTF_8.equals(charset) || StandardCharsets.US_ASCII.equals(charset) ? null : charset;
    }

    /**
     * The check that the install makes at the resume: the engine takes the text as a JSON payload.
     */
    private static boolean installsAsJson(String text) {
        try {
            return JsonUtil.getNewJsonPayload(new org.apache.axis2.context.MessageContext(),
                    new ByteArrayInputStream(text.getBytes(StandardCharsets.UTF_8)), false, false) != null;
        } catch (AxisFault e) {
            return false;
        }
    }

    private static boolean hasByteAboveAscii(byte[] bytes) {
        for (byte b : bytes) {
            if (b < 0) {
                return true;
            }
        }
        return false;
    }

    private static boolean hasCharAboveAscii(String text) {
        for (int i = 0; i < text.length(); i++) {
            if (text.charAt(i) > 0x7f) {
                return true;
            }
        }
        return false;
    }

    private static boolean isUtf8(byte[] bytes) {
        try {
            StandardCharsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(bytes));
            return true;
        } catch (CharacterCodingException e) {
            return false;
        }
    }

    private static String mediaType(Object type) {
        if (!(type instanceof String)) {
            return null;
        }
        String media = (String) type;
        int semicolon = media.indexOf(';');
        if (semicolon >= 0) {
            media = media.substring(0, semicolon);
        }
        media = media.trim().toLowerCase(Locale.ROOT);
        return media.isEmpty() ? null : media;
    }

    private static boolean isJson(String contentType) {
        return "application/json".equals(contentType) || contentType.endsWith("+json");
    }

    private static boolean isXml(String contentType) {
        return "application/xml".equals(contentType) || "text/xml".equals(contentType)
                || "application/soap+xml".equals(contentType) || contentType.endsWith("+xml");
    }
}
