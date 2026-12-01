/*
 * Copyright (c) 2026, WSO2 LLC. (https://www.wso2.com).
 *
 * WSO2 LLC. licenses this file to you under the Apache License,
 * Version 2.0 (the "License"); you may not use this file except
 * in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing,
 * software distributed under the License is distributed on an
 * "AS IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY
 * KIND, either express or implied. See the License for the
 * specific language governing permissions and limitations
 * under the License.
 */

package org.apache.synapse.unittest;

import com.google.gson.JsonObject;
import junit.framework.TestCase;
import org.apache.axiom.om.OMElement;
import org.apache.synapse.MessageContext;
import org.apache.synapse.config.SynapseConfiguration;
import org.apache.synapse.core.axis2.Axis2MessageContext;
import org.apache.synapse.mediators.base.SequenceMediator;

import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.apache.synapse.unittest.Constants.TEST_CASE_INPUT_PROPERTY_NAME;
import static org.apache.synapse.unittest.Constants.TEST_CASE_INPUT_PROPERTY_SCOPE;
import static org.apache.synapse.unittest.Constants.TEST_CASE_INPUT_PROPERTY_TYPE;
import static org.apache.synapse.unittest.Constants.TEST_CASE_INPUT_PROPERTY_VALUE;

/**
 * Tests for typed input properties of unit test cases.
 */
public class TestCasesMediatorPropertyTypeTest extends TestCase {

    static {
        // TestCasesMediator reads the pass-through ports in its static initializer
        System.setProperty("http.nio.port", "8290");
        System.setProperty("https.nio.port", "8253");
    }

    private static Map<String, String> property(String name, String scope, String type, String value) {

        Map<String, String> property = new HashMap<>();
        property.put(TEST_CASE_INPUT_PROPERTY_NAME, name);
        property.put(TEST_CASE_INPUT_PROPERTY_SCOPE, scope);
        property.put(TEST_CASE_INPUT_PROPERTY_TYPE, type);
        property.put(TEST_CASE_INPUT_PROPERTY_VALUE, value);
        return property;
    }

    private static MessageContext mediate(List<Map<String, String>> properties) {

        SynapseConfiguration synapseConfiguration = new SynapseConfiguration();
        synapseConfiguration.addSequence("testSequence", new SequenceMediator());
        org.apache.synapse.unittest.testcase.data.classes.TestCase testCase =
                new org.apache.synapse.unittest.testcase.data.classes.TestCase();
        testCase.setPropertyMap(properties);
        return TestCasesMediator.sequenceMediate(testCase, synapseConfiguration, "testSequence").getValue();
    }

    public void testTypedPropertiesAreSetInAllScopes() {

        List<Map<String, String>> properties = Arrays.asList(
                property("cfg", "default", "OM", "<cfg><a>1</a></cfg>"),
                property("count", "default", "INTEGER", "7"),
                property("plain", "default", null, "7"),
                property("tier", "axis2", "JSON", "{\"level\":\"gold\"}"),
                property("X-Count", "transport", "INTEGER", "5"),
                property("X-Id", "transport", "STRING", "id-1"));
        MessageContext messageContext = mediate(properties);
        Object cfg = messageContext.getProperty("cfg");
        assertTrue(cfg instanceof OMElement);
        assertEquals("<cfg><a>1</a></cfg>", cfg.toString());
        assertEquals(7, messageContext.getProperty("count"));
        assertEquals("7", messageContext.getProperty("plain"));

        org.apache.axis2.context.MessageContext axis2MessageContext =
                ((Axis2MessageContext) messageContext).getAxis2MessageContext();
        Object tier = axis2MessageContext.getProperty("tier");
        assertTrue(tier instanceof JsonObject);
        assertEquals("gold", ((JsonObject) tier).get("level").getAsString());

        Map<?, ?> headers = (Map<?, ?>) axis2MessageContext
                .getProperty(org.apache.axis2.context.MessageContext.TRANSPORT_HEADERS);
        assertEquals(5, headers.get("X-Count"));
        assertEquals("id-1", headers.get("X-Id"));
    }

    public void testUntypedAndStringPropertiesStayStrings() {

        MessageContext messageContext = mediate(Arrays.asList(
                property("untyped", "default", null, "<a/>"),
                property("string", "default", "STRING", "7"),
                property("noValue", "default", null, null)));

        assertEquals("<a/>", messageContext.getProperty("untyped"));
        assertEquals("7", messageContext.getProperty("string"));
        assertNull(messageContext.getProperty("noValue"));
    }

    public void testReaderReadsType() {

        String descriptor = "<unit-test><test-cases><test-case name=\"tc\"><input><properties>"
                + "<property name=\"typed\" scope=\"axis2\" type=\"OM\" value=\"&lt;a/&gt;\"/>"
                + "<property name=\"untyped\" value=\"x\"/>"
                + "</properties></input><assertions/></test-case></test-cases></unit-test>";
        List<Map<String, String>> properties = new SynapseTestcaseDataReader(descriptor)
                .readAndStoreTestCaseData().getTestCase(0).getPropertyMap();

        assertEquals(2, properties.size());
        assertEquals("OM", properties.get(0).get(TEST_CASE_INPUT_PROPERTY_TYPE));
        assertEquals("<a/>", properties.get(0).get(TEST_CASE_INPUT_PROPERTY_VALUE));
        assertEquals("axis2", properties.get(0).get(TEST_CASE_INPUT_PROPERTY_SCOPE));
        assertNull(properties.get(1).get(TEST_CASE_INPUT_PROPERTY_TYPE));
        assertEquals("default", properties.get(1).get(TEST_CASE_INPUT_PROPERTY_SCOPE));
    }
}
