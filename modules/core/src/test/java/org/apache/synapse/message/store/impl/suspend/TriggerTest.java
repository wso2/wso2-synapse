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
import org.apache.synapse.core.axis2.Axis2MessageContext;
import org.apache.synapse.mediators.TestUtils;
import org.junit.Test;

import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Map;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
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
    public void emptyJsonRefused() throws Exception {
        MessageContext context = Contexts.xml("<result>ok</result>");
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
        MessageContext context = Contexts.json(body);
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
