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

package org.apache.synapse.config.xml;

import org.apache.synapse.Mediator;
import org.apache.synapse.mediators.builtin.PropertyGroupMediator;
import org.apache.synapse.mediators.builtin.PropertyMediator;

import java.util.List;
import java.util.Properties;

/**
 * Factory and serializer tests for the {@link PropertyGroupMediator}.
 */
public class PropertyGroupMediatorSerializationTest extends AbstractTestCase {

    private final PropertyGroupMediatorFactory propertyGroupMediatorFactory;
    private final PropertyGroupMediatorSerializer propertyGroupMediatorSerializer;

    public PropertyGroupMediatorSerializationTest() {
        super(AbstractTestCase.class.getName());
        propertyGroupMediatorFactory = new PropertyGroupMediatorFactory();
        propertyGroupMediatorSerializer = new PropertyGroupMediatorSerializer();
    }

    public void testPropertyGroupWithValuePropertiesSerialization() throws Exception {
        String inputXml = "<propertyGroup xmlns=\"http://ws.apache.org/ns/synapse\">"
                + "<property name=\"propOne\" value=\"valueOne\"/>"
                + "<property name=\"propTwo\" value=\"valueTwo\"/>"
                + "</propertyGroup>";
        assertTrue(serialization(inputXml, propertyGroupMediatorFactory, propertyGroupMediatorSerializer));
        assertTrue(serialization(inputXml, propertyGroupMediatorSerializer));
    }

    public void testPropertyGroupWithExpressionTypeScopeAndRemoveSerialization() throws Exception {
        String inputXml = "<propertyGroup xmlns=\"http://ws.apache.org/ns/synapse\">"
                + "<property name=\"symbol\" expression=\"//symbol\"/>"
                + "<property name=\"count\" value=\"10\" type=\"INTEGER\" scope=\"axis2\"/>"
                + "<property name=\"To\" action=\"remove\"/>"
                + "</propertyGroup>";
        assertTrue(serialization(inputXml, propertyGroupMediatorFactory, propertyGroupMediatorSerializer));
        assertTrue(serialization(inputXml, propertyGroupMediatorSerializer));
    }

    public void testEmptyPropertyGroupSerialization() throws Exception {
        String inputXml = "<propertyGroup xmlns=\"http://ws.apache.org/ns/synapse\"/>";
        assertTrue(serialization(inputXml, propertyGroupMediatorFactory, propertyGroupMediatorSerializer));
        assertTrue(serialization(inputXml, propertyGroupMediatorSerializer));
    }

    public void testPropertyGroupWithDescriptionSerialization() throws Exception {
        String inputXml = "<propertyGroup xmlns=\"http://ws.apache.org/ns/synapse\" "
                + "description=\"Set request properties\">"
                + "<property name=\"propOne\" value=\"valueOne\"/>"
                + "</propertyGroup>";
        assertTrue(serialization(inputXml, propertyGroupMediatorFactory, propertyGroupMediatorSerializer));
        assertTrue(serialization(inputXml, propertyGroupMediatorSerializer));
    }

    public void testFactoryCreatesPropertiesInOrder() throws Exception {
        String inputXml = "<propertyGroup xmlns=\"http://ws.apache.org/ns/synapse\">"
                + "<property name=\"first\" value=\"one\"/>"
                + "<property name=\"second\" value=\"two\"/>"
                + "<property name=\"third\" value=\"three\"/>"
                + "</propertyGroup>";
        Mediator mediator = propertyGroupMediatorFactory.createMediator(createOMElement(inputXml), new Properties());

        assertTrue(mediator instanceof PropertyGroupMediator);
        List<PropertyMediator> properties = ((PropertyGroupMediator) mediator).getPropGroupList();
        assertEquals(3, properties.size());
        assertEquals("first", properties.get(0).getName());
        assertEquals("one", properties.get(0).getValue());
        assertEquals("second", properties.get(1).getName());
        assertEquals("two", properties.get(1).getValue());
        assertEquals("third", properties.get(2).getName());
        assertEquals("three", properties.get(2).getValue());
    }
}
