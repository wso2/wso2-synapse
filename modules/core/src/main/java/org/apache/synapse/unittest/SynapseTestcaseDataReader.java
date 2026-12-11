/*
 * Copyright (c) 2019, WSO2 Inc. (http://www.wso2.org) All Rights Reserved.
 *
 * WSO2 Inc. licenses this file to you under the Apache License,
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

package org.apache.synapse.unittest;

import org.apache.axiom.om.OMElement;
import org.apache.axiom.om.OMText;
import org.apache.axiom.om.util.AXIOMUtil;
import org.apache.commons.logging.Log;
import org.apache.commons.logging.LogFactory;

import org.apache.synapse.unittest.testcase.data.classes.Artifact;
import org.apache.synapse.unittest.testcase.data.classes.AssertEqual;
import org.apache.synapse.unittest.testcase.data.classes.AssertNotNull;
import org.apache.synapse.unittest.testcase.data.classes.MockDataService;
import org.apache.synapse.unittest.testcase.data.classes.MockService;
import org.apache.synapse.unittest.testcase.data.classes.RegistryResource;
import org.apache.synapse.unittest.testcase.data.classes.ServiceResource;
import org.apache.synapse.unittest.testcase.data.classes.TestCase;
import org.apache.synapse.unittest.testcase.data.holders.ArtifactData;
import org.apache.synapse.unittest.testcase.data.holders.MockServiceData;
import org.apache.synapse.unittest.testcase.data.holders.TestCaseData;
import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.Node;
import org.w3c.dom.NodeList;
import org.xml.sax.InputSource;

import java.io.IOException;
import java.io.StringReader;
import java.io.StringWriter;
import java.util.AbstractMap;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import javax.xml.namespace.QName;
import javax.xml.parsers.DocumentBuilder;
import javax.xml.parsers.DocumentBuilderFactory;
import javax.xml.stream.XMLStreamException;
import javax.xml.transform.Transformer;
import javax.xml.transform.TransformerFactory;
import javax.xml.transform.dom.DOMSource;
import javax.xml.transform.stream.StreamResult;

import static org.apache.synapse.unittest.Constants.ARTIFACT;
import static org.apache.synapse.unittest.Constants.ARTIFACT_KEY_ATTRIBUTE;
import static org.apache.synapse.unittest.Constants.ARTIFACTS;
import static org.apache.synapse.unittest.Constants.ARTIFACT_TRANSPORTS_ATTRIBUTE;
import static org.apache.synapse.unittest.Constants.ASSERTION_ACTUAL;
import static org.apache.synapse.unittest.Constants.ASSERTION_EXPECTED;
import static org.apache.synapse.unittest.Constants.ASSERTION_MESSAGE;
import static org.apache.synapse.unittest.Constants.CONNECTOR_RESOURCES;
import static org.apache.synapse.unittest.Constants.HTTPS_KEY;
import static org.apache.synapse.unittest.Constants.HTTP_KEY;
import static org.apache.synapse.unittest.Constants.MOCK_SERVICES;
import static org.apache.synapse.unittest.Constants.NAME_ATTRIBUTE;
import static org.apache.synapse.unittest.Constants.PASSED_KEY;
import static org.apache.synapse.unittest.Constants.REGISTRY_MEDIA_TYPE;
import static org.apache.synapse.unittest.Constants.REGISTRY_NAME;
import static org.apache.synapse.unittest.Constants.REGISTRY_PATH;
import static org.apache.synapse.unittest.Constants.REGISTRY_RESOURCES;
import static org.apache.synapse.unittest.Constants.SERVICE_CONTEXT;
import static org.apache.synapse.unittest.Constants.MOCK_SERVICE_TYPE;
import static org.apache.synapse.unittest.Constants.MOCK_SERVICE_TYPE_DATA_SERVICE;
import static org.apache.synapse.unittest.Constants.MOCK_DATA_SERVICE_ERROR;
import static org.apache.synapse.unittest.Constants.MOCK_DATA_SERVICE_OPERATION;
import static org.apache.synapse.unittest.Constants.MOCK_DATA_SERVICE_OPERATION_NAME;
import static org.apache.synapse.unittest.Constants.MOCK_DATA_SERVICE_RESOURCE_METHOD;
import static org.apache.synapse.unittest.Constants.MOCK_DATA_SERVICE_RESOURCE_PATH;
import static org.apache.synapse.unittest.Constants.MOCK_DATA_SERVICE_PARAM;
import static org.apache.synapse.unittest.Constants.MOCK_DATA_SERVICE_PARAM_ITEM;
import static org.apache.synapse.unittest.Constants.MOCK_DATA_SERVICE_PARAMS;
import static org.apache.synapse.unittest.Constants.MOCK_DATA_SERVICE_PAYLOAD;
import static org.apache.synapse.unittest.Constants.MOCK_DATA_SERVICE_REQUEST;
import static org.apache.synapse.unittest.Constants.MOCK_DATA_SERVICE_OPERATIONS;
import static org.apache.synapse.unittest.Constants.MOCK_DATA_SERVICE_RESPONSE;
import static org.apache.synapse.unittest.Constants.SERVICE_NAME;
import static org.apache.synapse.unittest.Constants.SERVICE_PORT;
import static org.apache.synapse.unittest.Constants.SERVICE_RESOURCES;
import static org.apache.synapse.unittest.Constants.SERVICE_RESOURCE_HEADERS;
import static org.apache.synapse.unittest.Constants.SERVICE_RESOURCE_HEADER_NAME;
import static org.apache.synapse.unittest.Constants.SERVICE_RESOURCE_HEADER_VALUE;
import static org.apache.synapse.unittest.Constants.SERVICE_RESOURCE_METHOD;
import static org.apache.synapse.unittest.Constants.SERVICE_RESOURCE_PAYLOAD;
import static org.apache.synapse.unittest.Constants.SERVICE_RESOURCE_REQUEST;
import static org.apache.synapse.unittest.Constants.SERVICE_RESOURCE_RESPONSE;
import static org.apache.synapse.unittest.Constants.SERVICE_RESOURCE_RESPONSE_CODE;
import static org.apache.synapse.unittest.Constants.SERVICE_RESOURCE_SUBCONTEXT;
import static org.apache.synapse.unittest.Constants.DATASOURCE_NAME_ELEMENT;
import static org.apache.synapse.unittest.Constants.SUPPORTIVE_ARTIFACTS;
import static org.apache.synapse.unittest.Constants.TYPE_DATASOURCE;
import static org.apache.synapse.unittest.Constants.TEST_ARTIFACT;
import static org.apache.synapse.unittest.Constants.TEST_CASE_ASSERTIONS;
import static org.apache.synapse.unittest.Constants.TEST_CASE_ASSERTION_EQUALS;
import static org.apache.synapse.unittest.Constants.TEST_CASE_ASSERTION_NOTNULL;
import static org.apache.synapse.unittest.Constants.TEST_CASE_INPUT;
import static org.apache.synapse.unittest.Constants.TEST_CASE_INPUT_PAYLOAD;
import static org.apache.synapse.unittest.Constants.TEST_CASES;
import static org.apache.synapse.unittest.Constants.TEST_CASE_INPUT_PROPERTIES;
import static org.apache.synapse.unittest.Constants.TEST_CASE_INPUT_PROPERTY_NAME;
import static org.apache.synapse.unittest.Constants.TEST_CASE_INPUT_PROPERTY_SCOPE;
import static org.apache.synapse.unittest.Constants.TEST_CASE_INPUT_PROPERTY_TYPE;
import static org.apache.synapse.unittest.Constants.TEST_CASE_INPUT_PROPERTY_VALUE;
import static org.apache.synapse.unittest.Constants.TEST_CASE_INPUT_VARIABLES;
import static org.apache.synapse.unittest.Constants.TEST_CASE_INPUT_VARIABLE_NAME;
import static org.apache.synapse.unittest.Constants.TEST_CASE_INPUT_VARIABLE_TYPE;
import static org.apache.synapse.unittest.Constants.TEST_CASE_INPUT_VARIABLE_VALUE;
import static org.apache.synapse.unittest.Constants.TEST_CASE_PROTOCOL_TYPE;
import static org.apache.synapse.unittest.Constants.TEST_CASE_REQUEST_METHOD;
import static org.apache.synapse.unittest.Constants.TEST_CASE_REQUEST_PATH;
import static org.apache.synapse.unittest.Constants.TYPE_LOCAL_ENTRY;
import static org.apache.synapse.unittest.Constants.TYPE_PROXY;
import static org.apache.synapse.unittest.Constants.TYPE_SEQUENCE;
import static org.apache.synapse.unittest.Constants.TYPE_TEMPLATE;


/**
 * descriptor data read class in unit test framework.
 */
class SynapseTestcaseDataReader {

    private static Log log = LogFactory.getLog(SynapseTestcaseDataReader.class.getName());
    private OMElement importXMLFile = null;

    /**
     * Constructor of the SynapseTestcaseDataReader class.
     *
     * @param descriptorData defines the descriptor data of the received message
     */
    SynapseTestcaseDataReader(String descriptorData) {
        try {
            this.importXMLFile = AXIOMUtil.stringToOM(descriptorData);

        } catch (Exception e) {
            log.error(e);
        }

    }

    /**
     * Read artifact data from the descriptor data.
     * Append artifact data into the data holder object
     *
     * @return dataHolder object with artifact data
     */
    ArtifactData readAndStoreArtifactData() throws XMLStreamException, IOException {
        ArtifactData artifactDataHolder = new ArtifactData();
        Artifact testArtifact = new Artifact();

        //Read artifact from descriptor data
        QName qualifiedArtifacts = new QName("", ARTIFACTS, "");
        OMElement artifactsNode = importXMLFile.getFirstChildWithName(qualifiedArtifacts);

        QName qualifiedTestArtifact = new QName("", TEST_ARTIFACT, "");
        OMElement testArtifactNode = artifactsNode.getFirstChildWithName(qualifiedTestArtifact);

        QName qualifiedArtifact = new QName("", ARTIFACT, "");
        OMElement testArtifactDataNode = testArtifactNode.getFirstChildWithName(qualifiedArtifact);
        //Read test artifact type from synapse test data
        String testArtifactType = testArtifactDataNode.getFirstElement().getLocalName();
        String testArtifactData = testArtifactDataNode.getFirstElement().toString();
        if (testArtifactType.equals(TYPE_SEQUENCE)) {
            testArtifactData = updateCallMediatorBlockingMode(testArtifactData);
        }
        testArtifact.setArtifact(testArtifactData);
        testArtifact.setArtifactType(testArtifactType);

        //Read artifact name from descriptor data
        String testArtifactNameOrKey;
        if (testArtifactType.equals(TYPE_LOCAL_ENTRY)) {
            testArtifactNameOrKey
                    = testArtifactDataNode.getFirstElement().getAttributeValue(new QName(ARTIFACT_KEY_ATTRIBUTE));
        } else {
            testArtifactNameOrKey
                    = testArtifactDataNode.getFirstElement().getAttributeValue(new QName(NAME_ATTRIBUTE));
        }
        testArtifact.setArtifactNameOrKey(testArtifactNameOrKey);

        //Read artifact transport from descriptor data if artifact is a proxy
        if (testArtifact.getArtifactType().equals(TYPE_PROXY)) {
            String transport = testArtifactDataNode.getFirstElement()
                    .getAttributeValue(new QName(ARTIFACT_TRANSPORTS_ATTRIBUTE));
            if (transport == null) {
                throw new IOException("Local transport method for proxy currently not supported");
            }

            String[] transportMethods = transport.split(" ");
            if (Arrays.asList(transportMethods).contains(HTTP_KEY)) {
                testArtifact.setTransportMethod(HTTP_KEY);
            } else if (Arrays.asList(transportMethods).contains(HTTPS_KEY)) {
                testArtifact.setTransportMethod(HTTPS_KEY);
            } else {
                throw new IOException("Defined transport method for proxy currently not supported");
            }
        }

        artifactDataHolder.setTestArtifact(testArtifact);

        //Read supportive test cases data
        QName qualifiedSupportiveTestArtifact = new QName("", SUPPORTIVE_ARTIFACTS, "");
        OMElement supportiveArtifactsNode = artifactsNode.getFirstChildWithName(qualifiedSupportiveTestArtifact);

        Iterator artifactIterator = Collections.emptyIterator();
        int supportiveArtifactCount = 0;

        if (supportiveArtifactsNode != null) {
            artifactIterator = supportiveArtifactsNode.getChildElements();
        }

        while (artifactIterator.hasNext()) {
            OMElement artifact = (OMElement) artifactIterator.next();
            Artifact supportiveArtifact = new Artifact();

            //Read supportive artifact from synapse test data
            String supportiveArtifactData = artifact.getFirstElement().toString();
            //Read supportive artifact type from synapse test data
            String supportiveArtifactType = artifact.getFirstElement().getLocalName();
            if (supportiveArtifactType.equals(TYPE_SEQUENCE) || supportiveArtifactType.equals(TYPE_TEMPLATE)) {
                supportiveArtifactData = updateCallMediatorBlockingMode(supportiveArtifactData);
            }
            supportiveArtifact.setArtifact(supportiveArtifactData);
            supportiveArtifact.setArtifactType(supportiveArtifactType);

            //Read artifact name from descriptor data
            String supportiveArtifactNameOrKey;
            if (supportiveArtifactType.equals(TYPE_LOCAL_ENTRY)) {
                supportiveArtifactNameOrKey
                        = artifact.getFirstElement().getAttributeValue(new QName(ARTIFACT_KEY_ATTRIBUTE));
            } else if (supportiveArtifactType.equals(TYPE_DATASOURCE)) {
                OMElement dataSourceName = artifact.getFirstElement()
                        .getFirstChildWithName(new QName(DATASOURCE_NAME_ELEMENT));
                supportiveArtifactNameOrKey = dataSourceName != null ? dataSourceName.getText().trim() : null;
            } else {
                supportiveArtifactNameOrKey
                        = artifact.getFirstElement().getAttributeValue(new QName(NAME_ATTRIBUTE));
            }
            supportiveArtifact.setArtifactNameOrKey(supportiveArtifactNameOrKey);

            artifactDataHolder.addSupportiveArtifact(supportiveArtifact);
            supportiveArtifactCount++;
        }

        //set supportive artifact count
        artifactDataHolder.setSupportiveArtifactCount(supportiveArtifactCount);

        //Read and store registry data
        QName qualifiedRegistryArtifact = new QName("", REGISTRY_RESOURCES, "");
        OMElement registryArtifactsNode = artifactsNode.getFirstChildWithName(qualifiedRegistryArtifact);
        Iterator<?> registryIterator = Collections.emptyIterator();

        if (registryArtifactsNode != null) {
            registryIterator = registryArtifactsNode.getChildElements();
        }

        while (registryIterator.hasNext()) {
            OMElement resource = (OMElement) registryIterator.next();

            //Read registry artifact from synapse test data
            QName qualifiedRegistryArtifactFileName = new QName("", REGISTRY_NAME, "");
            OMElement registryArtifactsNameNode = resource.getFirstChildWithName(qualifiedRegistryArtifactFileName);
            String resourceName = registryArtifactsNameNode.getText();

            QName qualifiedRegistryArtifactFilePath = new QName("", REGISTRY_PATH, "");
            OMElement registryArtifactsPathNode = resource.getFirstChildWithName(qualifiedRegistryArtifactFilePath);
            String resourcePath = registryArtifactsPathNode.getText();

            QName qualifiedRegistryArtifactFile = new QName("", ARTIFACT, "");
            OMElement registryArtifactsFileNode = resource.getFirstChildWithName(qualifiedRegistryArtifactFile);
            String resourceArtifact = registryArtifactsFileNode.getText();
            if (resourceArtifact.isEmpty() && registryArtifactsFileNode.getFirstOMChild() != null) {
                resourceArtifact = registryArtifactsFileNode.getFirstOMChild().toString();
            }

            QName qualifiedRegistryArtifactMediaType = new QName("", REGISTRY_MEDIA_TYPE, "");
            OMElement registryArtifactsMediaTypeNode = resource.getFirstChildWithName(qualifiedRegistryArtifactMediaType);
            String resourceMediaType = registryArtifactsMediaTypeNode.getText();

            RegistryResource registryResource = new RegistryResource();
            registryResource.setRegistryResourceName(resourceName);
            registryResource.setArtifact(resourceArtifact);
            registryResource.setRegistryPath(resourcePath);
            registryResource.setMediaType(resourceMediaType);

            String registryKey = resourcePath + Constants.BACK_SLASH + resourceName;
            artifactDataHolder.addRegistryResource(registryKey, registryResource);
        }

        //Read and store registry data
        QName qualifiedConnectorResources = new QName("", CONNECTOR_RESOURCES, "");
        OMElement connectorResourcesNode = artifactsNode.getFirstChildWithName(qualifiedConnectorResources);
        Iterator<?> connectorIterator = Collections.emptyIterator();

        if (connectorResourcesNode != null) {
            connectorIterator = connectorResourcesNode.getChildElements();
        }

        while (connectorIterator.hasNext()) {
            OMElement resource = (OMElement) connectorIterator.next();
            String connectorResourceFileBase64 = resource.getText();
            artifactDataHolder.addConnectorResource(connectorResourceFileBase64);
        }

        log.info("Artifact data from descriptor data read successfully");
        return artifactDataHolder;
    }

    /**
     * Read test-case data from the descriptor data.
     * Append test-case data into the test data holder object
     *
     * @return testCaseDataHolder object with test case data
     */
    TestCaseData readAndStoreTestCaseData() {

        TestCaseData testCaseDataHolder = new TestCaseData();

        //Set test case count as zero
        int testCasesCount = 0;

        //Read test cases from descriptor data
        QName qualifiedTestCases = new QName("", TEST_CASES, "");
        OMElement testCasesNode = importXMLFile.getFirstChildWithName(qualifiedTestCases);

        //Iterate through test-cases in descriptor data
        Iterator<?> testCaseIterator = Collections.emptyIterator();
        if (testCasesNode != null) {
            testCaseIterator = testCasesNode.getChildElements();
        }

        while (testCaseIterator.hasNext()) {
            TestCase testCase = new TestCase();
            OMElement testCaseNode = (OMElement) (testCaseIterator.next());
            String testCaseName = testCaseNode.getAttributeValue(new QName(NAME_ATTRIBUTE));
            testCase.setTestCaseName(testCaseName);

            //Read input child from test-case node
            QName qualifiedInput = new QName("", TEST_CASE_INPUT, "");
            OMElement testCaseInputNode = testCaseNode.getFirstChildWithName(qualifiedInput);

            //Read input node data of payload and properties if not null
            if (testCaseInputNode != null) {
                readTestCaseInputData(testCaseInputNode, testCase);
            }

            //Read assertions of test-case node
            QName qualifiedAssertions = new QName("", TEST_CASE_ASSERTIONS, "");
            OMElement testCaseAssertionNode = testCaseNode.getFirstChildWithName(qualifiedAssertions);
            ArrayList<AssertEqual> assertEquals = new ArrayList<>();
            ArrayList<AssertNotNull> assertNotNulls = new ArrayList<>();
            readTestCaseAssertions(testCaseAssertionNode, assertEquals, assertNotNulls);

            //set assertion values in testCase object
            testCase.setAssertEquals(assertEquals);
            testCase.setAssertNotNull(assertNotNulls);

            //set testCase object in testCase data holder
            testCaseDataHolder.setTestCases(testCase);
            testCasesCount++;
        }

        //Set test case count in test data holder
        testCaseDataHolder.setTestCaseCount(testCasesCount);

        log.info("Test case data from descriptor data read successfully");
        return testCaseDataHolder;
    }

    /**
     * Read test case input data from the descriptor data.
     * Read payload, properties and variables if exists
     *
     * @param testCaseInputNode node of test cases
     * @param testCase          test case object
     */
    private void readTestCaseInputData(OMElement testCaseInputNode, TestCase testCase) {
        QName qualifiedInputPayload = new QName("", TEST_CASE_INPUT_PAYLOAD, "");
        OMElement testCaseInputPayloadNode = testCaseInputNode.getFirstChildWithName(qualifiedInputPayload);

        if (testCaseInputPayloadNode != null) {
            String inputPayload = testCaseInputPayloadNode.getText();
            testCase.setInputPayload(inputPayload);
        }

        QName qualifiedInputRequestPath = new QName("", TEST_CASE_REQUEST_PATH, "");
        OMElement testCaseRequestPathNode = testCaseInputNode.getFirstChildWithName(qualifiedInputRequestPath);

        if (testCaseRequestPathNode != null) {
            String requestPath = testCaseRequestPathNode.getText();
            testCase.setRequestPath(requestPath);
        }

        QName qualifiedInputRequestMethod = new QName("", TEST_CASE_REQUEST_METHOD, "");
        OMElement testCaseRequestMethodNode = testCaseInputNode.getFirstChildWithName(qualifiedInputRequestMethod);

        if (testCaseRequestMethodNode != null) {
            String requestMethod = testCaseRequestMethodNode.getText();
            testCase.setRequestMethod(requestMethod);
        }        
        
        QName qualifiedInputProtocolType = new QName("", TEST_CASE_PROTOCOL_TYPE, "");
        OMElement testCaseProtocolTypeNode = testCaseInputNode.getFirstChildWithName(qualifiedInputProtocolType);

        if (testCaseProtocolTypeNode != null) {
            String protocolType = testCaseProtocolTypeNode.getText();
            testCase.setProtocolType(protocolType);
        }


        QName qualifiedInputProperties = new QName("", TEST_CASE_INPUT_PROPERTIES, "");
        OMElement testCaseInputPropertyNode = testCaseInputNode.getFirstChildWithName(qualifiedInputProperties);

        if (testCaseInputPropertyNode != null) {
            Iterator<?> propertyIterator = testCaseInputPropertyNode.getChildElements();

            ArrayList<Map<String, String>> properties = new ArrayList<>();
            while (propertyIterator.hasNext()) {
                OMElement propertyNode = (OMElement) (propertyIterator.next());

                String propName = propertyNode.getAttributeValue(new QName(TEST_CASE_INPUT_PROPERTY_NAME));
                String propValue = propertyNode.getAttributeValue(new QName(TEST_CASE_INPUT_PROPERTY_VALUE));
                //Optional data type of the property, same as the Property mediator. Null if not given.
                String propType = propertyNode.getAttributeValue(new QName(TEST_CASE_INPUT_PROPERTY_TYPE));
                String propScope = "default";

                if (propertyNode.getAttributeValue(new QName(TEST_CASE_INPUT_PROPERTY_SCOPE)) != null) {
                    propScope = propertyNode.getAttributeValue(new QName(TEST_CASE_INPUT_PROPERTY_SCOPE));
                }

                Map<String, String> propertyMap = new HashMap<>();
                propertyMap.put(TEST_CASE_INPUT_PROPERTY_NAME, propName);
                propertyMap.put(TEST_CASE_INPUT_PROPERTY_VALUE, propValue);
                propertyMap.put(TEST_CASE_INPUT_PROPERTY_SCOPE, propScope);
                propertyMap.put(TEST_CASE_INPUT_PROPERTY_TYPE, propType);
                properties.add(propertyMap);
            }

            testCase.setPropertyMap(properties);
        }

        QName qualifiedInputVariables = new QName("", TEST_CASE_INPUT_VARIABLES, "");
        OMElement testCaseInputVariableNode = testCaseInputNode.getFirstChildWithName(qualifiedInputVariables);

        if (testCaseInputVariableNode != null) {
            Iterator<?> variableIterator = testCaseInputVariableNode.getChildElements();

            ArrayList<Map<String, String>> variables = new ArrayList<>();
            while (variableIterator.hasNext()) {
                OMElement variableNode = (OMElement) (variableIterator.next());

                String varName = variableNode.getAttributeValue(new QName(TEST_CASE_INPUT_VARIABLE_NAME));
                String varValue = variableNode.getAttributeValue(new QName(TEST_CASE_INPUT_VARIABLE_VALUE));
                String varType = variableNode.getAttributeValue(new QName(TEST_CASE_INPUT_VARIABLE_TYPE));

                Map<String, String> variableMap = new HashMap<>();
                variableMap.put(TEST_CASE_INPUT_VARIABLE_NAME, varName);
                variableMap.put(TEST_CASE_INPUT_VARIABLE_VALUE, varValue);
                variableMap.put(TEST_CASE_INPUT_VARIABLE_TYPE, varType);
                variables.add(variableMap);
            }

            testCase.setVariableMap(variables);
        }
    }


    /**
     * Read test case assertion data from the descriptor data.
     * Read assertEquals and assertNotNull data if exists
     *
     * @param testCaseAssertionNode node of test case assertions
     * @param assertEquals          array of assertEquals
     * @param assertNotNulls        array of assertNotNulls
     */
    private void readTestCaseAssertions(OMElement testCaseAssertionNode, ArrayList<AssertEqual> assertEquals,
                                        ArrayList<AssertNotNull> assertNotNulls) {

        //Read assertions - AssertEquals of test-case node
        Iterator<?> assertEqualsIterator =
                testCaseAssertionNode.getChildrenWithName(new QName(TEST_CASE_ASSERTION_EQUALS));

        while (assertEqualsIterator.hasNext()) {
            AssertEqual assertion = new AssertEqual();

            OMElement assertEqualNode = (OMElement) (assertEqualsIterator.next());
            QName qualifiedAssertActual = new QName("", ASSERTION_ACTUAL, "");
            OMElement assertActualNode = assertEqualNode.getFirstChildWithName(qualifiedAssertActual);
            String actual = assertActualNode.getText();
            assertion.setActual(actual);

            QName qualifiedAssertMessage = new QName("", ASSERTION_MESSAGE, "");
            OMElement assertMessageNode = assertEqualNode.getFirstChildWithName(qualifiedAssertMessage);
            String message = assertMessageNode.getText();
            assertion.setMessage(message);

            QName qualifiedExpectedMessage = new QName("", ASSERTION_EXPECTED, "");
            OMElement assertExpectedNode = assertEqualNode.getFirstChildWithName(qualifiedExpectedMessage);
            String expected = assertExpectedNode.getText();
            assertion.setExpected(expected);

            assertEquals.add(assertion);
        }

        //Read assertions - AssertNotNull of test-case node
        Iterator<?> assertNotNullIterator = testCaseAssertionNode.getChildrenWithName(
                new QName(TEST_CASE_ASSERTION_NOTNULL));
        while (assertNotNullIterator.hasNext()) {
            AssertNotNull assertion = new AssertNotNull();

            OMElement assertEqualNode = (OMElement) (assertNotNullIterator.next());
            QName qualifiedAssertActual = new QName("", ASSERTION_ACTUAL, "");
            OMElement assertActualNode = assertEqualNode.getFirstChildWithName(qualifiedAssertActual);
            String actual = assertActualNode.getText();
            assertion.setActual(actual);

            QName qualifiedAssertMessage = new QName("", ASSERTION_MESSAGE, "");
            OMElement assertMessageNode = assertEqualNode.getFirstChildWithName(qualifiedAssertMessage);
            String message = assertMessageNode.getText();
            assertion.setMessage(message);

            assertNotNulls.add(assertion);
        }
    }

    /**
     * Read mock-service data from the descriptor data.
     * Append mock-service data into the test data holder object
     *
     * @return mockServiceDataHolder object with test case data
     */
    MockServiceData readAndStoreMockServiceData() {

        MockServiceData mockServiceDataHolder = new MockServiceData();

        //Set mock service count as zero
        int mockServiceCount = 0;

        //Read mock services from descriptor data
        QName qualifiedMockServices = new QName("", MOCK_SERVICES, "");
        OMElement mockServicesNode = importXMLFile.getFirstChildWithName(qualifiedMockServices);

        //check whether descriptor data has mock services
        if (mockServicesNode != null) {
            //Iterate through mock-service in descriptor data
            Iterator<?> iterator = mockServicesNode.getChildElements();

            while (iterator.hasNext()) {
                OMElement mockServiceNode = (OMElement) (iterator.next());
                if (isDataServiceMock(mockServiceNode)) {
                    // data service mocks are applied to the deployed data service, not served as HTTP mocks
                    continue;
                }
                MockService service = new MockService();

                //Read service name child attribute from mock service node
                QName qualifiedServiceName = new QName("", SERVICE_NAME, "");
                OMElement serviceNameNode = mockServiceNode.getFirstChildWithName(qualifiedServiceName);
                String serviceName = serviceNameNode.getText();
                service.setServiceName(serviceName);

                //Read service port child attribute from mock service node
                QName qualifiedServicePort = new QName("", SERVICE_PORT, "");
                OMElement servicePortNode = mockServiceNode.getFirstChildWithName(qualifiedServicePort);
                int servicePort = Integer.parseInt(servicePortNode.getText());
                service.setPort(servicePort);

                //Read service path child attribute from mock service node
                QName qualifiedServicePath = new QName("", SERVICE_CONTEXT, "");
                OMElement servicePathNode = mockServiceNode.getFirstChildWithName(qualifiedServicePath);
                String servicePath = servicePathNode.getText();
                service.setContext(servicePath);

                //Read resources of the mock service
                QName qualifiedServiceResources = new QName("", SERVICE_RESOURCES, "");
                OMElement serviceResourcesNode = mockServiceNode.getFirstChildWithName(qualifiedServiceResources);

                //Read resource of the resources
                Iterator<?> resourceIterator = serviceResourcesNode.getChildElements();
                List<ServiceResource> resources = new ArrayList<>();

                while (resourceIterator.hasNext()) {
                    OMElement mockServiceResourceNode = (OMElement) (resourceIterator.next());
                    ServiceResource resource = new ServiceResource();

                    //Read service type child attribute from mock service node
                    QName qualifiedServiceMethod = new QName("", SERVICE_RESOURCE_METHOD, "");
                    OMElement serviceMethodNode = mockServiceResourceNode.getFirstChildWithName(qualifiedServiceMethod);
                    String serviceMethod = serviceMethodNode.getText();
                    resource.setMethod(serviceMethod);

                    //Read service sub-context child attribute from mock service node
                    QName qualifiedServiceSubContext =
                            new QName("", SERVICE_RESOURCE_SUBCONTEXT, "");
                    OMElement serviceMethodSubContextNode =
                            mockServiceResourceNode.getFirstChildWithName(qualifiedServiceSubContext);
                    String serviceSubContext = serviceMethodSubContextNode.getText();
                    resource.setSubContext(serviceSubContext);

                    //Read service request data of payload and headers
                    readMockServicesRequest(mockServiceResourceNode, resource);

                    //Read service response data of payload and headers
                    readMockServicesResponse(mockServiceResourceNode, resource);
                    resources.add(resource);
                }

                //adding resource to the service
                service.setResources(resources);

                //adding created mock service object to data holder
                mockServiceDataHolder.setServiceNameIndex(service.getServiceName(), mockServiceCount);
                mockServiceDataHolder.addMockServices(service);

                mockServiceCount++;
            }
        }

        //Set mock service count in mock service data holder
        mockServiceDataHolder.setMockServicesCount(mockServiceCount);

        log.info("Mock service data from descriptor data read successfully");
        return mockServiceDataHolder;
    }

    /**
     * Check whether a mock service entry is a data service mock, i.e. has {@code <type>dataservice</type>}.
     */
    private static boolean isDataServiceMock(OMElement mockServiceNode) {
        OMElement typeNode = mockServiceNode.getFirstChildWithName(new QName("", MOCK_SERVICE_TYPE, ""));
        return typeNode != null && MOCK_SERVICE_TYPE_DATA_SERVICE.equalsIgnoreCase(typeNode.getText().trim());
    }

    /**
     * Read data service mocks from the descriptor data. Data service mocks are given under mock-services and are
     * identified by {@code <type>dataservice</type>}. An operation can be mocked several times with different params.
     * A call is answered by the mock whose params exactly match the params of the call. A mock without a request
     * is the catch-all of the operation, used when no other mock matches.
     * <pre>
     * &lt;mock-service&gt;
     *     &lt;service-name&gt;EmployeeDS&lt;/service-name&gt;
     *     &lt;type&gt;dataservice&lt;/type&gt;
     *     &lt;operations&gt;
     *         &lt;operation&gt;
     *             &lt;name&gt;addEmployee&lt;/name&gt;
     *             &lt;request&gt;&lt;params&gt;&lt;param name="EmployeeNumber"&gt;1001&lt;/param&gt;&lt;/params&gt;&lt;/request&gt;
     *             &lt;response&gt;&lt;error&gt;Duplicate entry '1001'&lt;/error&gt;&lt;/response&gt;
     *         &lt;/operation&gt;
     *         &lt;operation&gt;
     *             &lt;name&gt;addEmployee&lt;/name&gt;
     *             &lt;response/&gt;
     *         &lt;/operation&gt;
     *         &lt;operation&gt;
     *             &lt;name&gt;getEmployee&lt;/name&gt;
     *             &lt;response&gt;&lt;payload&gt;&lt;![CDATA[...]]&gt;&lt;/payload&gt;&lt;/response&gt;
     *         &lt;/operation&gt;
     *     &lt;/operations&gt;
     * &lt;/mock-service&gt;
     * </pre>
     *
     * @return data service mocks keyed by data service name
     * @throws IOException if the mock data is invalid
     */
    Map<String, MockDataService> readAndStoreMockDataServiceData() throws IOException {
        Map<String, MockDataService> mockDataServices = new LinkedHashMap<>();

        OMElement mockServicesNode = importXMLFile.getFirstChildWithName(new QName("", MOCK_SERVICES, ""));
        if (mockServicesNode == null) {
            return mockDataServices;
        }

        Iterator<?> iterator = mockServicesNode.getChildElements();
        while (iterator.hasNext()) {
            OMElement mockDataServiceNode = (OMElement) iterator.next();
            // like the endpoint mock reader, the first type decides which reader takes the mock. Endpoint mocks
            // are read as before, so only a data service mock with a repeated type is rejected
            if (!isDataServiceMock(mockDataServiceNode)) {
                continue;
            }
            singleChild(mockDataServiceNode, MOCK_SERVICE_TYPE, "a data service mock");

            String serviceName = childText(mockDataServiceNode, SERVICE_NAME, "a data service mock");
            if (serviceName.isEmpty()) {
                throw new IOException("<" + SERVICE_NAME + "> is required in a data service mock");
            }
            if (mockDataServices.containsKey(serviceName)) {
                throw new IOException("Data service " + serviceName + " is mocked more than once");
            }
            MockDataService mockDataService = new MockDataService(serviceName);

            OMElement operationsNode = singleChild(mockDataServiceNode, MOCK_DATA_SERVICE_OPERATIONS,
                    "the mock of data service " + serviceName);
            if (operationsNode != null) {
                Iterator<?> operationIterator =
                        operationsNode.getChildrenWithName(new QName("", MOCK_DATA_SERVICE_OPERATION, ""));
                while (operationIterator.hasNext()) {
                    readMockDataServiceOperation((OMElement) operationIterator.next(), mockDataService);
                }
            }
            if (mockDataService.getOperations().isEmpty()) {
                throw new IOException("No operations or resources are mocked for data service " + serviceName);
            }
            mockDataServices.put(serviceName, mockDataService);
        }

        log.info("Data service mock data from descriptor data read successfully");
        return mockDataServices;
    }

    /**
     * Read a mocked operation entry, i.e. one request / response pair of an operation or a resource. An operation
     * is given by its name. A resource is given by its method and path, or by its request name.
     */
    private void readMockDataServiceOperation(OMElement operationNode, MockDataService mockDataService)
            throws IOException {
        String serviceName = mockDataService.getServiceName();
        String mockContext = "a mocked operation of data service " + serviceName;
        String operationName = childText(operationNode, MOCK_DATA_SERVICE_OPERATION_NAME, mockContext);
        String method = childText(operationNode, MOCK_DATA_SERVICE_RESOURCE_METHOD, mockContext);
        String path = childText(operationNode, MOCK_DATA_SERVICE_RESOURCE_PATH, mockContext);
        MockDataService.Operation mockedOperation;
        if (!operationName.isEmpty()) {
            if (!method.isEmpty() || !path.isEmpty()) {
                throw new IOException("A mocked operation of data service " + serviceName + " cannot have both <"
                        + MOCK_DATA_SERVICE_OPERATION_NAME + "> and <" + MOCK_DATA_SERVICE_RESOURCE_METHOD + ">/<"
                        + MOCK_DATA_SERVICE_RESOURCE_PATH + ">");
            }
            mockedOperation = mockDataService.getOrCreateOperation(operationName);
        } else if (!method.isEmpty() && !path.isEmpty()) {
            mockedOperation = mockDataService.getOrCreateResource(method, path);
        } else {
            throw new IOException("<" + MOCK_DATA_SERVICE_OPERATION_NAME + "> of an operation, or <"
                    + MOCK_DATA_SERVICE_RESOURCE_METHOD + "> and <" + MOCK_DATA_SERVICE_RESOURCE_PATH
                    + "> of a resource are required for the mocked operations of data service " + serviceName);
        }
        String context = mockedOperation.getLabel() + " of data service " + serviceName;

        // request: absent for the catch-all mock
        Map<String, String> params = null;
        Map<String, List<String>> arrayItems = new LinkedHashMap<>();
        OMElement requestNode = singleChild(operationNode, MOCK_DATA_SERVICE_REQUEST, "a mock of " + context);
        if (requestNode != null) {
            params = new LinkedHashMap<>();
            OMElement paramsNode = singleChild(requestNode, MOCK_DATA_SERVICE_PARAMS, "a mock of " + context);
            if (paramsNode != null) {
                Iterator<?> paramIterator =
                        paramsNode.getChildrenWithName(new QName("", MOCK_DATA_SERVICE_PARAM, ""));
                while (paramIterator.hasNext()) {
                    OMElement paramNode = (OMElement) paramIterator.next();
                    String paramName = paramNode.getAttributeValue(new QName(NAME_ATTRIBUTE));
                    if (paramName == null || paramName.trim().isEmpty()) {
                        throw new IOException("'name' attribute is required for the params of mocked " + context);
                    }
                    paramName = paramName.trim();
                    if (params.containsKey(paramName)) {
                        throw new IOException("Param " + paramName + " is given more than once in a mock of "
                                + context);
                    }
                    List<String> items = readMockArrayItems(paramNode, paramName, context);
                    if (items != null) {
                        arrayItems.put(paramName, items);
                        params.put(paramName, items.toString());
                    } else {
                        // the value is kept as written, as a case matches the params by their exact values
                        params.put(paramName, paramNode.getText());
                    }
                }
            }
        }

        // response: absent or empty for an operation which succeeds without a result
        String payload = null;
        String error = null;
        OMElement responseNode = singleChild(operationNode, MOCK_DATA_SERVICE_RESPONSE, "a mock of " + context);
        if (responseNode != null) {
            OMElement payloadNode = singleChild(responseNode, MOCK_DATA_SERVICE_PAYLOAD, "a mock of " + context);
            OMElement errorNode = singleChild(responseNode, MOCK_DATA_SERVICE_ERROR, "a mock of " + context);
            if (payloadNode != null && errorNode != null) {
                throw new IOException("A mocked response of " + context + " cannot have both <"
                        + MOCK_DATA_SERVICE_PAYLOAD + "> and <" + MOCK_DATA_SERVICE_ERROR + ">");
            }
            if (payloadNode != null) {
                payload = readMockDataServicePayload(payloadNode, context);
            }
            if (errorNode != null) {
                error = errorNode.getText().trim();
                if (error.isEmpty()) {
                    error = "Mocked error of " + context;
                }
            }
        }

        try {
            mockedOperation.addCase(new MockDataService.Case(params, arrayItems, payload, error));
        } catch (IllegalArgumentException e) {
            throw new IOException(e.getMessage() + " in data service " + serviceName, e);
        }
    }

    /**
     * Read the items of an array param given one by one, {@code <param name="names"><item>Doe, John</item>
     * <item>Smith</item></param>}, so that an item can contain ','. The items are kept as written.
     *
     * @return the items, or null if the param is given as a value, e.g. {a,b}
     * @throws IOException if the param has elements other than items, or text besides them
     */
    private static List<String> readMockArrayItems(OMElement paramNode, String paramName, String context)
            throws IOException {
        List<String> items = null;
        boolean hasText = false;
        for (Iterator<?> children = paramNode.getChildren(); children.hasNext(); ) {
            Object child = children.next();
            if (child instanceof OMElement) {
                OMElement element = (OMElement) child;
                if (!MOCK_DATA_SERVICE_PARAM_ITEM.equals(element.getLocalName())) {
                    throw new IOException("Param " + paramName + " in a mock of " + context + " has an element <"
                            + element.getLocalName() + ">. The items of an array param are given as <"
                            + MOCK_DATA_SERVICE_PARAM_ITEM + "> elements");
                }
                if (element.getFirstElement() != null) {
                    throw new IOException("An item of param " + paramName + " in a mock of " + context
                            + " has an element. An item is given as text");
                }
                if (items == null) {
                    items = new ArrayList<>();
                }
                items.add(element.getText());
            } else if (child instanceof OMText && !((OMText) child).getText().trim().isEmpty()) {
                hasText = true;
            }
        }
        if (items != null && hasText) {
            throw new IOException("Param " + paramName + " in a mock of " + context + " has both a value and <"
                    + MOCK_DATA_SERVICE_PARAM_ITEM + "> elements");
        }
        return items;
    }

    private static String childText(OMElement parent, String localName, String context) throws IOException {
        OMElement child = singleChild(parent, localName, context);
        return child != null ? child.getText().trim() : "";
    }

    /**
     * The child element with the given name, or null if there is none. A mock is read from these elements, so a
     * repeated one is an error rather than ignored.
     */
    private static OMElement singleChild(OMElement parent, String localName, String context) throws IOException {
        Iterator<?> children = parent.getChildrenWithName(new QName("", localName, ""));
        OMElement child = children.hasNext() ? (OMElement) children.next() : null;
        if (children.hasNext()) {
            throw new IOException("<" + localName + "> is given more than once in " + context);
        }
        return child;
    }

    /**
     * Read a mocked payload. The payload can be given as CDATA / escaped text or as inline XML. A data service
     * returns one element, so inline XML must have one root element and no text outside it.
     *
     * @param payloadNode mocked payload node
     * @param context     the mocked operation, for error messages
     * @return payload XML, or null if the payload is empty
     * @throws IOException if inline XML has more than one root element or text outside it
     */
    private static String readMockDataServicePayload(OMElement payloadNode, String context) throws IOException {
        OMElement inlinePayload = null;
        boolean hasText = false;
        for (Iterator<?> children = payloadNode.getChildren(); children.hasNext(); ) {
            Object child = children.next();
            if (child instanceof OMElement) {
                if (inlinePayload != null) {
                    throw new IOException("The mocked payload of " + context + " has more than one root element");
                }
                inlinePayload = (OMElement) child;
            } else if (child instanceof OMText && !((OMText) child).getText().trim().isEmpty()) {
                hasText = true;
            }
        }
        if (inlinePayload != null) {
            if (hasText) {
                throw new IOException("The mocked payload of " + context + " has text outside its root element. "
                        + "Give the payload either as XML or as text (CDATA)");
            }
            return inlinePayload.toString();
        }
        String payload = payloadNode.getText().trim();
        return payload.isEmpty() ? null : payload;
    }

    /**
     * Read mock service request
     *
     * @param mockService         object with test case data
     * @param serviceResourceNode OMElement of resource node
     */
    private void readMockServicesRequest(OMElement serviceResourceNode, ServiceResource mockService) {
        QName qualifiedServiceRequest = new QName("", SERVICE_RESOURCE_REQUEST, "");
        OMElement serviceRequestNode = serviceResourceNode.getFirstChildWithName(qualifiedServiceRequest);

        if (serviceRequestNode != null) {
            QName qualifiedServiceRequestPayload =
                    new QName("", SERVICE_RESOURCE_PAYLOAD, "");
            OMElement serviceRequestPayloadNode =
                    serviceRequestNode.getFirstChildWithName(qualifiedServiceRequestPayload);

            if (serviceRequestPayloadNode != null) {
                String serviceRequestPayload = serviceRequestPayloadNode.getText();
                mockService.setRequestPayload(serviceRequestPayload);
            }

            QName qualifiedServiceRequestHeaders =
                    new QName("", SERVICE_RESOURCE_HEADERS, "");
            OMElement serviceRequestHeaders =
                    serviceRequestNode.getFirstChildWithName(qualifiedServiceRequestHeaders);

            if (serviceRequestHeaders != null) {
                Iterator<?> iterateHeaders = serviceRequestHeaders.getChildElements();
                ArrayList<Map.Entry<String, String>> headers = new ArrayList<>();

                while (iterateHeaders.hasNext()) {
                    OMElement mockServiceRequestHeader = (OMElement) (iterateHeaders.next());
                    String headerName =
                            mockServiceRequestHeader.getAttributeValue(new QName(SERVICE_RESOURCE_HEADER_NAME));
                    String headerValue =
                            mockServiceRequestHeader.getAttributeValue(new QName(SERVICE_RESOURCE_HEADER_VALUE));

                    headers.add(new AbstractMap.SimpleEntry<>(headerName, headerValue));
                }

                mockService.setRequestHeaders(headers);
            }
        }
    }

    /**
     * Read mock service response
     *
     * @param mockService         object with test case data
     * @param serviceResourceNode OMElement of resource node
     */
    private void readMockServicesResponse(OMElement serviceResourceNode, ServiceResource mockService) {
        QName qualifiedServiceResponse = new QName("", SERVICE_RESOURCE_RESPONSE, "");
        OMElement serviceResponseNode = serviceResourceNode.getFirstChildWithName(qualifiedServiceResponse);

        if (serviceResponseNode != null) {
            QName qualifiedServiceResponseStatusCode =
                    new QName("", SERVICE_RESOURCE_RESPONSE_CODE, "");
            OMElement serviceResponseStatusCodeNode =
                    serviceResponseNode.getFirstChildWithName(qualifiedServiceResponseStatusCode);
            if (serviceResponseStatusCodeNode != null) {
                String serviceResponseStatusCode = serviceResponseStatusCodeNode.getText();
                mockService.setStatusCode(Integer.parseInt(serviceResponseStatusCode));
            }

            QName qualifiedServiceResponsePayload =
                    new QName("", SERVICE_RESOURCE_PAYLOAD, "");
            OMElement serviceResponsePayloadNode =
                    serviceResponseNode.getFirstChildWithName(qualifiedServiceResponsePayload);

            if (serviceResponsePayloadNode != null) {
                String serviceResponsePayload = serviceResponsePayloadNode.getText();
                mockService.setResponsePayload(serviceResponsePayload);
            }

            QName qualifiedServiceResponseHeaders =
                    new QName("", SERVICE_RESOURCE_HEADERS, "");
            OMElement serviceResponseHeaders =
                    serviceResponseNode.getFirstChildWithName(qualifiedServiceResponseHeaders);

            if (serviceResponseHeaders != null) {
                Iterator<?> iterateHeaders = serviceResponseHeaders.getChildElements();
                ArrayList<Map.Entry<String, String>> headers = new ArrayList<>();

                while (iterateHeaders.hasNext()) {
                    OMElement mockServiceResponseHeader = (OMElement) (iterateHeaders.next());
                    String headerName =
                            mockServiceResponseHeader.getAttributeValue(new QName(SERVICE_RESOURCE_HEADER_NAME));
                    String headerValue =
                            mockServiceResponseHeader.getAttributeValue(new QName(SERVICE_RESOURCE_HEADER_VALUE));

                    headers.add(new AbstractMap.SimpleEntry<>(headerName, headerValue));
                }

                mockService.setResponseHeaders(headers);
            }
        }
    }

    /**
     * Update call mediator as blocking=True.
     *
     * @param artifactData  synapse artifact data
     * @return updated artifact if call mediator exist
     */
    private String updateCallMediatorBlockingMode(String artifactData) {
        if (!artifactData.contains(Constants.CALL_START_TAG) && !artifactData.contains(Constants.CALL_END_TAG)) {
            return artifactData;
        }
        try {
            DocumentBuilderFactory factory = DocumentBuilderFactory.newInstance();
            factory.setNamespaceAware(true);
            DocumentBuilder builder = factory.newDocumentBuilder();
            Document document = builder.parse(new InputSource(new StringReader(artifactData.trim())));

            // Get all call mediator tags
            NodeList nodes = document.getElementsByTagName("call");
            if (nodes.getLength() == 0) {
                return artifactData;
            }

            for (int x = 0; x < nodes.getLength(); x++) {
                Node node = nodes.item(x);
                boolean isUrlPostfixPropertyRequired = false;
                Node blockingAttribute = node.getAttributes().getNamedItem(Constants.CALL_BLOCKING_ATTRIBUTE);
                if (blockingAttribute != null) {
                    if (!node.getAttributes().getNamedItem(Constants.CALL_BLOCKING_ATTRIBUTE)
                            .getNodeValue().equals(Constants.STRING_TRUE)) {
                        node.getAttributes().getNamedItem(Constants.CALL_BLOCKING_ATTRIBUTE)
                                .setNodeValue(Constants.STRING_TRUE);
                        isUrlPostfixPropertyRequired = true;
                    }
                } else {
                    ((Element) node).setAttribute(Constants.CALL_BLOCKING_ATTRIBUTE, Constants.STRING_TRUE);
                    isUrlPostfixPropertyRequired = true;
                }
                if (isUrlPostfixPropertyRequired) {
                    // Append REST_URL_POSTFIX property to remove uri-template or url-mapping path in endpoint
                    Element urlPostFixRemoveProperty = document
                            .createElementNS(Constants.SYNAPSE_NAMESPACE, Constants.TEST_CASE_INPUT_PROPERTY);
                    urlPostFixRemoveProperty.setAttribute(NAME_ATTRIBUTE, "REST_URL_POSTFIX");
                    urlPostFixRemoveProperty.setAttribute(TEST_CASE_INPUT_PROPERTY_SCOPE, Constants.INPUT_PROPERTY_SCOPE_AXIS2);
                    urlPostFixRemoveProperty.setAttribute("action", "remove");
                    urlPostFixRemoveProperty.setAttribute("metadata", "synapse.unittest.injected");
                    node.getParentNode().appendChild(urlPostFixRemoveProperty);
                    node.getParentNode().insertBefore(urlPostFixRemoveProperty, node);
                    node.getParentNode().normalize();

                    // Append setCharacterEncoding property to false
                    Element setCharacterEncodingProperty = document
                            .createElementNS(Constants.SYNAPSE_NAMESPACE, Constants.TEST_CASE_INPUT_PROPERTY);
                    setCharacterEncodingProperty.setAttribute(NAME_ATTRIBUTE, "setCharacterEncoding");
                    setCharacterEncodingProperty.setAttribute(TEST_CASE_INPUT_PROPERTY_SCOPE, Constants.INPUT_PROPERTY_SCOPE_AXIS2);
                    setCharacterEncodingProperty.setAttribute("value", "false");
                    setCharacterEncodingProperty.setAttribute("type", "STRING");
                    setCharacterEncodingProperty.setAttribute("metadata", "synapse.unittest.injected");
                    node.getParentNode().appendChild(setCharacterEncodingProperty);
                    node.getParentNode().insertBefore(setCharacterEncodingProperty, node);
                    node.getParentNode().normalize();
                }
            }
            // Transformation of document to xml string
            StringWriter stringWriter = new StringWriter();
            Transformer transformer = TransformerFactory.newInstance().newTransformer();
            transformer.transform(new DOMSource(document), new StreamResult(stringWriter));
            return stringWriter.toString();
        } catch (Exception e) {
            log.error("Error while parsing test artifact data in pre-processing stage", e);
        }
        return artifactData;
    }
}
