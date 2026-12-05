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

import org.apache.axis2.AxisFault;
import org.apache.axis2.Constants;
import org.apache.axis2.context.ConfigurationContext;
import org.apache.axis2.context.OperationContext;
import org.apache.axis2.context.ServiceContext;
import org.apache.axis2.description.InOutAxisOperation;
import org.apache.axis2.description.TransportOutDescription;
import org.apache.axis2.handlers.AbstractHandler;
import org.apache.axis2.transport.OutTransportInfo;
import org.apache.axis2.transport.TransportSender;
import org.apache.synapse.MessageContext;
import org.apache.synapse.SynapseConstants;
import org.apache.synapse.core.axis2.Axis2MessageContext;
import org.apache.synapse.core.axis2.Axis2SynapseEnvironment;

import java.io.ByteArrayOutputStream;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

final class RecordingTransport {

    private final List<Object> sent = new CopyOnWriteArrayList<>();
    final List<String> contentTypes = new CopyOnWriteArrayList<>();

    void attach(MessageContext synCtx) throws AxisFault {
        org.apache.axis2.context.MessageContext axis2 = ((Axis2MessageContext) synCtx).getAxis2MessageContext();
        TransportOutDescription description = new TransportOutDescription("recording");
        description.setSender(new Sender());
        axis2.setTransportOut(description);
        axis2.setProperty(Constants.OUT_TRANSPORT_INFO, (OutTransportInfo) contentTypes::add);
        axis2.setProperty(org.apache.axis2.context.MessageContext.TRANSPORT_OUT, new ByteArrayOutputStream());
        axis2.setServerSide(true);
        axis2.setOperationContext(new OperationContext(new InOutAxisOperation(), new ServiceContext()));
        axis2.setConfigurationContext(
                ((Axis2SynapseEnvironment) synCtx.getEnvironment()).getAxis2ConfigurationContext());
    }

    List<Object> sent() {
        return sent;
    }

    private final class Sender extends AbstractHandler implements TransportSender {

        @Override
        public InvocationResponse invoke(org.apache.axis2.context.MessageContext msgContext) {
            sent.add(msgContext.getProperty(SynapseConstants.HTTP_SC));
            return InvocationResponse.CONTINUE;
        }

        @Override
        public void cleanup(org.apache.axis2.context.MessageContext msgContext) {
        }

        @Override
        public void init(ConfigurationContext confContext, TransportOutDescription transportOut) {
        }

        @Override
        public void stop() {
        }
    }
}
