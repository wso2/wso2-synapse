/*
 *  Copyright (c) 2020, WSO2 Inc. (http://www.wso2.org) All Rights Reserved.
 *
 *  WSO2 Inc. licenses this file to you under the Apache License,
 *  Version 2.0 (the "License"); you may not use this file except
 *  in compliance with the License.
 *  You may obtain a copy of the License at
 *
 *    http://www.apache.org/licenses/LICENSE-2.0
 *
 *  Unless required by applicable law or agreed to in writing,
 *  software distributed under the License is distributed on an
 *  "AS IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY
 *  KIND, either express or implied.  See the License for the
 *  specific language governing permissions and limitations
 *  under the License.
 */

package org.apache.synapse.endpoints;

import com.damnhandy.uri.template.VariableExpansionException;
import org.apache.axis2.AxisFault;
import org.apache.axis2.addressing.EndpointReference;
import org.apache.synapse.MessageContext;
import org.apache.synapse.SynapseConstants;
import org.apache.synapse.core.axis2.Axis2MessageContext;
import org.apache.synapse.endpoints.auth.AuthHandler;
import org.apache.synapse.endpoints.auth.AuthConstants;
import org.apache.synapse.endpoints.auth.AuthException;
import org.apache.synapse.endpoints.auth.oauth.OAuthHandler;
import org.apache.synapse.endpoints.auth.oauth.OAuthUtils;
import org.apache.synapse.transport.passthru.PassThroughConstants;
import org.apache.synapse.transport.passthru.util.RelayUtils;
import org.apache.synapse.util.MessageHelper;

/**
 * This class represents a http endpoint with oauth configured
 * This will configure the oauth headers and call the send method in HTTP endpoint
 */
public class OAuthConfiguredHTTPEndpoint extends HTTPEndpoint {

    private final OAuthHandler oAuthHandler;

    public OAuthConfiguredHTTPEndpoint(AuthHandler authHandler) {

        this.oAuthHandler = (OAuthHandler) authHandler;
    }

    @Override
    public void send(MessageContext synCtx) {

        try {
            setResolvedUrlTemplate(synCtx);
            oAuthHandler.setAuthHeader(synCtx);

            // If this a blocking call, add 401 as a non error http status code
            if (synCtx.getProperty(SynapseConstants.BLOCKING_MSG_SENDER) != null) {
                OAuthUtils.append401HTTPSC(synCtx);
            }

            boolean isMessageBuildingDisabled = Boolean.parseBoolean(synCtx.getEnvironment().getSynapseConfiguration().
                    getProperty(AuthConstants.OAUTH_RETRY_MESSAGE_BUILDING_DISABLED));
            if (!isMessageBuildingDisabled) {
                boolean isCorrelationIdPreserved = Boolean.parseBoolean(synCtx.getEnvironment()
                        .getSynapseConfiguration().getProperty(AuthConstants.OAUTH_RETRY_PRESERVE_CORRELATION_ID));
                // Clone the original MessageContext and save it to do a retry after a token refresh. When configured,
                // the clone keeps the request's correlation ID, so the retried response reports the same ID.
                MessageContext cloneMessageContext = MessageHelper.cloneMessageContext(synCtx, true, true, false,
                        !isCorrelationIdPreserved);
                // Hand the clone to this send's callback, so it is released together with the callback.
                synCtx.setProperty(AuthConstants.OAUTH_CACHED_MESSAGE_CONTEXT, cloneMessageContext);
            }

            try {
                super.send(synCtx);
            } finally {
                synCtx.getPropertyKeySet().remove(AuthConstants.OAUTH_CACHED_MESSAGE_CONTEXT);
            }

        } catch (AuthException e) {
            consumeInputOnException(synCtx);
            handleError(synCtx,
                    "Could not generate access token for oauth configured http endpoint " + this.getName() + ".", e);
        } catch (AxisFault axisFault) {
            consumeInputOnException(synCtx);
            handleError(synCtx,
                    "Error cloning the message context for oauth configured http endpoint " + this.getName() + ".",
                    axisFault);
        }
    }

    /**
     * This method will consume the input stream in case of an exception
     *
     * @param synCtx Synapse message context.
     */
    private void consumeInputOnException(MessageContext synCtx) {
        org.apache.axis2.context.MessageContext axis2MessageContext = ((Axis2MessageContext) synCtx).
                getAxis2MessageContext();
        axis2MessageContext.setProperty(PassThroughConstants.MESSAGE_BUILDER_INVOKED, Boolean.TRUE);

        try {
            RelayUtils.discardRequestMessage(axis2MessageContext);
        } catch (AxisFault axisFault) {
            log.error("Exception while consuming the input stream on Om Exception", axisFault);
        }
    }

    /**
     * This method is called when we need to retry a call to the resource with a new token
     *
     * @param synCtx Original Synapse MessageContext that went through this endpoint
     * @return MessageContext response obtained after a retry
     */
    public MessageContext retryCallWithNewToken(MessageContext synCtx) {
        // remove the existing token from the cache so that a new token is generated
        try {
            // set RETRIED_ON_OAUTH_FAILURE property to true
            synCtx.setProperty(AuthConstants.RETRIED_ON_OAUTH_FAILURE, true);
            oAuthHandler.removeTokenFromCache(synCtx);
            send(synCtx);
        } catch (AuthException e) {
            handleError(synCtx,
                    "Error removing access token for oauth configured http endpoint " + this.getName(), e);
        }
        return synCtx;
    }

    @Override
    public void destroy() {

        oAuthHandler.removeTokensFromCache();
        super.destroy();
    }

    public OAuthHandler getOauthHandler() {

        return oAuthHandler;
    }

    /**
     * This method will log the error and call the fault sequence
     *
     * @param synCtx    Original Synapse MessageContext that went through this endpoint
     * @param exception Exception
     * @param message   Error message
     */
    private void handleError(MessageContext synCtx, String message, Exception exception) {

        String errorMsg = message + " " + exception.getMessage();
        log.error(errorMsg);
        // Set the error and mark this endpoint as the last endpoint, as a normal send would, so that a parent
        // endpoint's informFailure keeps this error code and message instead of overwriting them.
        setErrorOnMessage(synCtx, SynapseConstants.ENDPOINT_AUTH_FAILURE, errorMsg);
        synCtx.setProperty(SynapseConstants.LAST_ENDPOINT, this);
        informFailure(synCtx, SynapseConstants.ENDPOINT_AUTH_FAILURE, errorMsg);
    }

    /**
     * A token failure happens before the message reaches the transport, so this endpoint is never suspended and
     * stays ready to send. Retrying from a parent (failover / load balance) endpoint would select this same
     * endpoint again with no bound, so token failures are not retried.
     *
     * @param synCtx Synapse MessageContext of the failed message
     * @return false for an endpoint authentication failure, otherwise the default retry decision
     */
    @Override
    protected boolean isRetry(MessageContext synCtx) {

        if (isEndpointAuthFailure(synCtx)) {
            if (log.isDebugEnabled()) {
                log.debug("Endpoint authentication failure in endpoint : " + this.getName()
                        + ". The message will not be retried.");
            }
            return false;
        }
        return super.isRetry(synCtx);
    }

    private void setResolvedUrlTemplate(MessageContext messageContext) {
        String resolvedUrl = resolveUrlTemplate(messageContext);
        if (resolvedUrl != null) {
            messageContext.setTo(new EndpointReference(resolvedUrl));
            if (super.getDefinition() != null) {
                messageContext.setProperty(EndpointDefinition.DYNAMIC_URL_VALUE, resolvedUrl);
            }
        }
    }

    @Override
    protected void processUrlTemplate(MessageContext synCtx) throws VariableExpansionException {
        // Since we set the resolved URL in the OAuthConfiguredHTTPEndpoint.send method
        // return the processUrlTemplate to skip re-resolving at HTTPEndpoint.
        return;
    }
}
