/*
 *  Copyright (c) 2026, WSO2 LLC. (http://www.wso2.org) All Rights Reserved.
 *
 *  WSO2 LLC. licenses this file to you under the Apache License,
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

package org.apache.synapse.mediators.builtin;

import junit.framework.TestCase;
import org.apache.synapse.MessageContext;
import org.apache.synapse.config.xml.XMLConfigConstants;
import org.apache.synapse.core.axis2.Axis2MessageContext;
import org.apache.synapse.mediators.TestUtils;
import org.apache.synapse.mediators.util.MediatorIdLogSetter;
import org.apache.synapse.util.xpath.SynapseXPath;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;

/**
 * Unit tests for {@link PropertyGroupMediator}.
 */
public class PropertyGroupMediatorTest extends TestCase {

    @Override
    protected void tearDown() throws Exception {
        MediatorIdLogSetter.getInstance().clearMediatorId();
        super.tearDown();
    }

    /**
     * Every property in the group is set, each in its own scope.
     */
    public void testAllPropertiesInGroupAreSet() throws Exception {
        PropertyMediator defaultScopeProperty = createProperty("defaultProp", "defaultValue");
        PropertyMediator axis2ScopeProperty = createProperty("axis2Prop", "axis2Value");
        axis2ScopeProperty.setScope(XMLConfigConstants.SCOPE_AXIS2);
        PropertyMediator transportScopeProperty = createProperty("transportProp", "transportValue");
        transportScopeProperty.setScope(XMLConfigConstants.SCOPE_TRANSPORT);

        PropertyGroupMediator propertyGroupMediator = createGroup(
                defaultScopeProperty, axis2ScopeProperty, transportScopeProperty);

        MessageContext synCtx = TestUtils.createLightweightSynapseMessageContext("<empty/>");
        assertTrue(propertyGroupMediator.mediate(synCtx));

        org.apache.axis2.context.MessageContext axisCtx = ((Axis2MessageContext) synCtx).getAxis2MessageContext();
        Map transportHeaders = (Map) axisCtx.getProperty(
                org.apache.axis2.context.MessageContext.TRANSPORT_HEADERS);

        assertEquals("defaultValue", synCtx.getProperty("defaultProp"));
        assertEquals("axis2Value", axisCtx.getProperty("axis2Prop"));
        assertNotNull(transportHeaders);
        assertEquals("transportValue", transportHeaders.get("transportProp"));
    }

    /**
     * Properties are mediated in the order they are listed, so a later property with the same name wins.
     */
    public void testLaterPropertyOverridesEarlierPropertyWithSameName() throws Exception {
        PropertyGroupMediator propertyGroupMediator = createGroup(
                createProperty("status", "first"),
                createProperty("status", "second"));

        MessageContext synCtx = TestUtils.createLightweightSynapseMessageContext("<empty/>");
        propertyGroupMediator.mediate(synCtx);

        assertEquals("second", synCtx.getProperty("status"));
    }

    /**
     * A property can read the value of a property that was set earlier in the same group.
     */
    public void testPropertyCanReadEarlierPropertyInGroup() throws Exception {
        PropertyMediator expressionProperty = new PropertyMediator();
        expressionProperty.setName("copy");
        expressionProperty.setExpression(new SynapseXPath("$ctx:original"));

        PropertyGroupMediator propertyGroupMediator = createGroup(
                createProperty("original", "originalValue"),
                expressionProperty);

        MessageContext synCtx = TestUtils.createLightweightSynapseMessageContext("<empty/>");
        propertyGroupMediator.mediate(synCtx);

        assertEquals("originalValue", synCtx.getProperty("copy"));
    }

    /**
     * A property with the remove action removes a property set earlier in the same group.
     */
    public void testRemoveActionInGroup() throws Exception {
        PropertyMediator removeProperty = new PropertyMediator();
        removeProperty.setName("temporary");
        removeProperty.setAction(PropertyMediator.ACTION_REMOVE);

        PropertyGroupMediator propertyGroupMediator = createGroup(
                createProperty("temporary", "temporaryValue"),
                createProperty("kept", "keptValue"),
                removeProperty);

        MessageContext synCtx = TestUtils.createLightweightSynapseMessageContext("<empty/>");
        propertyGroupMediator.mediate(synCtx);

        assertNull(synCtx.getProperty("temporary"));
        assertEquals("keptValue", synCtx.getProperty("kept"));
    }

    /**
     * An empty group does nothing and lets mediation continue.
     */
    public void testEmptyGroup() throws Exception {
        PropertyGroupMediator propertyGroupMediator = new PropertyGroupMediator();
        assertTrue(propertyGroupMediator.getPropGroupList().isEmpty());

        MessageContext synCtx = TestUtils.createLightweightSynapseMessageContext("<empty/>");
        assertTrue(propertyGroupMediator.mediate(synCtx));
    }

    /**
     * The mediator ID of each property is set for logging before that property is mediated.
     */
    public void testMediatorIdIsSetForEachProperty() throws Exception {
        List<String> observedMediatorIds = new ArrayList<>();
        PropertyMediator firstProperty = createRecordingProperty("first", "firstValue", observedMediatorIds);
        firstProperty.setMediatorId("firstPropertyId");
        PropertyMediator lastProperty = createRecordingProperty("last", "lastValue", observedMediatorIds);
        lastProperty.setMediatorId("lastPropertyId");

        PropertyGroupMediator propertyGroupMediator = createGroup(firstProperty, lastProperty);

        MessageContext synCtx = TestUtils.createLightweightSynapseMessageContext("<empty/>");
        propertyGroupMediator.mediate(synCtx);

        assertEquals(Arrays.asList("firstPropertyId", "lastPropertyId"), observedMediatorIds);
        assertEquals("firstValue", synCtx.getProperty("first"));
        assertEquals("lastValue", synCtx.getProperty("last"));
    }

    private static PropertyMediator createProperty(String name, String value) {
        PropertyMediator propertyMediator = new PropertyMediator();
        propertyMediator.setName(name);
        propertyMediator.setValue(value);
        return propertyMediator;
    }

    /**
     * Creates a property mediator that records the mediator ID set for logging when its mediation starts.
     */
    private static PropertyMediator createRecordingProperty(String name, String value,
                                                            final List<String> observedMediatorIds) {
        PropertyMediator propertyMediator = new PropertyMediator() {
            @Override
            public boolean mediate(MessageContext synCtx) {
                observedMediatorIds.add(MediatorIdLogSetter.getInstance().getMediatorId());
                return super.mediate(synCtx);
            }
        };
        propertyMediator.setName(name);
        propertyMediator.setValue(value);
        return propertyMediator;
    }

    private static PropertyGroupMediator createGroup(PropertyMediator... propertyMediators) {
        PropertyGroupMediator propertyGroupMediator = new PropertyGroupMediator();
        propertyGroupMediator.setPropGroupList(Arrays.asList(propertyMediators));
        return propertyGroupMediator;
    }
}
