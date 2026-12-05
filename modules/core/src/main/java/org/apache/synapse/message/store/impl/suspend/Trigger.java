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

import org.apache.axiom.om.OMElement;
import org.apache.axis2.Constants;
import org.apache.synapse.MessageContext;
import org.apache.synapse.SynapseException;
import org.apache.synapse.commons.json.JsonUtil;
import org.apache.synapse.core.axis2.Axis2MessageContext;

import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.Iterator;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;

public final class Trigger {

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

    public static Trigger from(MessageContext triggering, String key, long limitBytes) throws SynapseException {
        org.apache.axis2.context.MessageContext axis2Context =
                ((Axis2MessageContext) triggering).getAxis2MessageContext();

        Object typeProperty = axis2Context.getProperty(Constants.Configuration.CONTENT_TYPE);
        if (!(typeProperty instanceof String) || ((String) typeProperty).trim().isEmpty()) {
            throw new SynapseException(String.format(SuspendConstants.MSG_TRIGGER_CONTENT_TYPE, key, "none"));
        }
        String contentType = (String) typeProperty;
        int semicolon = contentType.indexOf(';');
        if (semicolon >= 0) {
            contentType = contentType.substring(0, semicolon);
        }
        contentType = contentType.trim().toLowerCase(Locale.ROOT);

        boolean json = isJson(contentType);
        if (!json && !isXml(contentType)) {
            throw new SynapseException(String.format(SuspendConstants.MSG_TRIGGER_CONTENT_TYPE, key, contentType));
        }

        String payload;
        long payloadBytes;
        if (json) {
            if (!JsonUtil.hasAJsonPayload(axis2Context)) {
                throw new SynapseException(String.format(SuspendConstants.MSG_TRIGGER_BODY_EMPTY, key));
            }
            byte[] bytes;
            try {
                bytes = JsonUtil.jsonPayloadToByteArray(axis2Context);
            } catch (Exception e) {
                throw new SynapseException(String.format(SuspendConstants.MSG_TRIGGER_READ_FAILED, key,
                        e.getMessage()), e);
            }
            if (bytes == null || bytes.length == 0) {
                throw new SynapseException(String.format(SuspendConstants.MSG_TRIGGER_BODY_EMPTY, key));
            }
            payload = new String(bytes, StandardCharsets.UTF_8);
            payloadBytes = bytes.length;
        } else {
            Iterator<?> children = triggering.getEnvelope().getBody().getChildElements();
            if (!children.hasNext()) {
                throw new SynapseException(String.format(SuspendConstants.MSG_TRIGGER_BODY_EMPTY, key));
            }
            OMElement element = (OMElement) children.next();
            if (children.hasNext()) {
                throw new SynapseException(String.format(SuspendConstants.MSG_TRIGGER_MULTIPLE_ELEMENTS, key));
            }
            try {
                payload = element.toString();
            } catch (Exception e) {
                throw new SynapseException(String.format(SuspendConstants.MSG_TRIGGER_READ_FAILED, key,
                        e.getMessage()), e);
            }
            payloadBytes = payload.getBytes(StandardCharsets.UTF_8).length;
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

        long size = payloadBytes;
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

    private static boolean isJson(String contentType) {
        return "application/json".equals(contentType) || contentType.endsWith("+json");
    }

    private static boolean isXml(String contentType) {
        return "application/xml".equals(contentType) || "text/xml".equals(contentType)
                || "application/soap+xml".equals(contentType) || contentType.endsWith("+xml");
    }
}
