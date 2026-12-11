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
import org.apache.axiom.om.OMException;
import org.apache.axiom.om.util.AXIOMUtil;
import org.apache.axiom.soap.SOAP11Constants;
import org.apache.axis2.AxisFault;
import org.apache.axis2.Constants;
import org.apache.commons.logging.Log;
import org.apache.commons.logging.LogFactory;
import org.apache.synapse.Mediator;
import org.apache.synapse.MessageContext;
import org.apache.synapse.SynapseConstants;
import org.apache.synapse.SynapseException;
import org.apache.synapse.commons.json.JsonUtil;
import org.apache.synapse.continuation.ContinuationStackManager;
import org.apache.synapse.core.axis2.Axis2MessageContext;
import org.apache.synapse.core.axis2.Axis2Sender;
import org.apache.synapse.core.axis2.SOAPUtils;
import org.apache.synapse.transport.passthru.PassThroughConstants;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.util.Iterator;
import javax.xml.stream.XMLStreamException;

final class OutcomeRunner {

    private static final Log log = LogFactory.getLog(OutcomeRunner.class);

    enum Mode { TIMEOUT, DESTROY, ORPHAN }

    private OutcomeRunner() {
    }

    static void run(Mode mode, MessageContext ctx, SuspendMessageStore store, String key) {
        normalise(ctx);
        String sequenceName;
        String fallbackName = null;
        if (mode == Mode.TIMEOUT) {
            sequenceName = store.onTimeoutSequence;
        } else if (mode == Mode.DESTROY) {
            if (store.onDestroySequence != null && !store.onDestroySequence.trim().isEmpty()) {
                sequenceName = store.onDestroySequence;
                fallbackName = store.onTimeoutSequence;
            } else {
                sequenceName = store.onTimeoutSequence;
            }
        } else {
            sequenceName = store.onNotFoundSequence;
        }
        Mediator seq = lookup(ctx, store, sequenceName, key);
        if (seq == null && fallbackName != null) {
            sequenceName = fallbackName;
            seq = lookup(ctx, store, sequenceName, key);
        }
        if (seq == null) {
            if (mode == Mode.ORPHAN) {
                log.info(String.format(SuspendConstants.LOG_ORPHAN_NO_SEQUENCE, store.getName(), key,
                        ctx.getProperty(SuspendConstants.PROP_SUSPEND_REASON)));
                return;
            }
            if (mode == Mode.TIMEOUT) {
                log.warn(String.format(SuspendConstants.LOG_TIMEOUT_FALLBACK, store.getName(), key));
            } else {
                log.warn(String.format(SuspendConstants.LOG_DESTROY_FALLBACK, store.getName(), key));
            }
            emergency(ctx, 503);
            return;
        }
        if (mode == Mode.TIMEOUT) {
            log.info(String.format(SuspendConstants.LOG_TIMEOUT_SEQUENCE, store.getName(), key, store.timeoutMillis,
                    sequenceName));
        } else if (mode == Mode.DESTROY) {
            log.info(String.format(SuspendConstants.LOG_DESTROY_SEQUENCE, store.getName(), key, sequenceName));
        } else {
            log.info(String.format(SuspendConstants.LOG_ORPHAN_SEQUENCE, store.getName(), key,
                    ctx.getProperty(SuspendConstants.PROP_SUSPEND_REASON), sequenceName));
        }
        try {
            seq.mediate(ctx);
        } catch (Exception e) {
            log.error(String.format(SuspendConstants.LOG_OUTCOME_FAILED, store.getName(), sequenceName, key), e);
            if (mode != Mode.ORPHAN) {
                emergency(ctx, 503);
            }
        }
        if (mode == Mode.DESTROY && Boolean.TRUE.equals(ctx.getProperty(SynapseConstants.CONTINUATION_CALL))) {
            log.warn(String.format(SuspendConstants.LOG_DESTROY_CALL_PENDING, store.getName(), sequenceName, key));
        }
    }

    /**
     * A sequence whose lookup throws, for example a registry sequence that cannot be built, is treated as a
     * sequence that is not deployed, so the path for a missing sequence answers the client.
     */
    private static Mediator lookup(MessageContext ctx, SuspendMessageStore store, String sequenceName, String key) {
        try {
            return ctx.getSequence(sequenceName);
        } catch (Exception e) {
            log.error(String.format(SuspendConstants.LOG_SEQUENCE_LOOKUP_FAILED, store.getName(), sequenceName,
                    key), e);
            return null;
        }
    }

    /**
     * Puts the callback payload into the message in UTF 8. The message type and the content type become
     * those of the payload, and the SOAP version of the envelope follows text/xml and application/soap+xml.
     */
    static void installPayload(MessageContext ctx, Trigger trigger, String key) {
        org.apache.axis2.context.MessageContext axis2Context = ((Axis2MessageContext) ctx).getAxis2MessageContext();
        String messageType;
        if (trigger.json()) {
            OMElement installed;
            try {
                installed = JsonUtil.getNewJsonPayload(axis2Context,
                        new ByteArrayInputStream(trigger.payload().getBytes(StandardCharsets.UTF_8)), true, true);
            } catch (Exception e) {
                throw new SynapseException(String.format(SuspendConstants.MSG_PAYLOAD_INSTALL_FAILED, key,
                        e.getMessage()), e);
            }
            if (installed == null) {
                throw new SynapseException(String.format(SuspendConstants.MSG_PAYLOAD_INSTALL_FAILED, key,
                        "the JSON payload is empty"));
            }
            messageType = SuspendConstants.JSON_SELECTOR;
        } else {
            JsonUtil.removeJsonPayload(axis2Context);
            Iterator<?> children = ctx.getEnvelope().getBody().getChildren();
            while (children.hasNext()) {
                children.next();
                children.remove();
            }
            matchSoapVersion(axis2Context, trigger.contentType(), key);
            try {
                ctx.getEnvelope().getBody().addChild(AXIOMUtil.stringToOM(trigger.payload()));
            } catch (XMLStreamException | OMException e) {
                throw new SynapseException(String.format(SuspendConstants.MSG_PAYLOAD_INSTALL_FAILED, key,
                        e.getMessage()), e);
            }
            String type = trigger.contentType();
            if ("application/xml".equals(type) || "text/xml".equals(type) || "application/soap+xml".equals(type)) {
                messageType = type;
            } else {
                messageType = SuspendConstants.XML_SELECTOR;
            }
        }
        axis2Context.setProperty(Constants.Configuration.MESSAGE_TYPE, messageType);
        axis2Context.setProperty(Constants.Configuration.CONTENT_TYPE, trigger.contentType());
        axis2Context.setProperty(Constants.Configuration.CHARACTER_SET_ENCODING, StandardCharsets.UTF_8.name());
        axis2Context.removeProperty(PassThroughConstants.NO_ENTITY_BODY);
    }

    /**
     * text/xml needs a SOAP 1.1 envelope and application/soap+xml a SOAP 1.2 envelope. When the envelope of
     * the message is of the other version, it is converted as the engine converts a message, so the header
     * blocks move to the new envelope. The body is empty here, the payload goes in after.
     */
    private static void matchSoapVersion(org.apache.axis2.context.MessageContext axis2Context, String type,
                                         String key) {
        boolean soap11 = SOAP11Constants.SOAP_ENVELOPE_NAMESPACE_URI.equals(
                axis2Context.getEnvelope().getNamespace().getNamespaceURI());
        try {
            if ("text/xml".equals(type) && !soap11) {
                SOAPUtils.convertSOAP12toSOAP11(axis2Context);
            } else if ("application/soap+xml".equals(type) && soap11) {
                SOAPUtils.convertSOAP11toSOAP12(axis2Context);
            }
        } catch (AxisFault | RuntimeException e) {
            // The converter can also fail at runtime, for example on a header block it can not copy.
            throw new SynapseException(String.format(SuspendConstants.MSG_PAYLOAD_INSTALL_FAILED, key,
                    e.getMessage()), e);
        }
    }

    static void normalise(MessageContext ctx) {
        org.apache.axis2.context.MessageContext axis2Context = ((Axis2MessageContext) ctx).getAxis2MessageContext();
        ContinuationStackManager.clearStack(ctx);
        ctx.getPropertyKeySet().remove(SynapseConstants.CONTINUATION_CALL);
        axis2Context.removeProperty(SynapseConstants.HTTP_SC);
        axis2Context.setProperty(PassThroughConstants.SC_ACCEPTED, false);
    }

    static void emergency(MessageContext ctx, int status) {
        normalise(ctx);
        org.apache.axis2.context.MessageContext axis2Context = ((Axis2MessageContext) ctx).getAxis2MessageContext();
        axis2Context.setProperty(SynapseConstants.HTTP_SC, status);
        axis2Context.setProperty(PassThroughConstants.NO_ENTITY_BODY, Boolean.TRUE);
        try {
            Axis2Sender.sendBack(ctx);
        } catch (Exception e) {
            log.warn(String.format(SuspendConstants.LOG_RESPONSE_SEND_FAILED, status, e.getMessage()), e);
        }
    }
}
