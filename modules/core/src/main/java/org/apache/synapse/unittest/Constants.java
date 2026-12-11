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

/**
 * Constants for unit testing framework for synapse.
 */
public class Constants {

    private Constants() {
    }

    //deployer constants
    static final String TYPE_SEQUENCE = "sequence";
    static final String TYPE_PROXY = "proxy";
    static final String TYPE_API = "api";
    static final String TYPE_ENDPOINT = "endpoint";
    static final String TYPE_LOCAL_ENTRY = "localEntry";
    static final String TYPE_TEMPLATE = "template";
    // root element of a data service configuration (.dbs)
    static final String TYPE_DATA_SERVICE = "data";
    static final String TYPE_DATASOURCE = "datasource";

    //data service deployer registered by the runtime in the axis2 deployment engine
    static final String DATA_SERVICE_DEPLOYER_DIRECTORY = "dataservices";
    static final String DATA_SERVICE_DEPLOYER_EXTENSION = "dbs";

    //artifact key word constants
    static final String API_CONTEXT = "context";
    static final String NAME_ATTRIBUTE = "name";
    static final String ARTIFACT_TRANSPORTS_ATTRIBUTE = "transports";
    static final String ARTIFACT_KEY_ATTRIBUTE = "key";
    // datasource artifacts carry their name in a child element instead of an attribute
    static final String DATASOURCE_NAME_ELEMENT = "name";
    static final String ARTIFACT = "artifact";
    static final String TEST_ARTIFACT = "test-artifact";
    static final String SUPPORTIVE_ARTIFACTS = "supportive-artifacts";
    static final String ARTIFACTS = "artifacts";

    //registry resources key word constants
    static final String REGISTRY_RESOURCES = "registry-resources";
    static final String REGISTRY_NAME = "file-name";
    static final String REGISTRY_PATH = "registry-path";
    static final String REGISTRY_MEDIA_TYPE = "media-type";
    static final String LOCAL_REGISTRY_TYPE = "local";
    static final String GOVERNANCE_REGISTRY_TYPE = "gov";
    static final String CONFIGURATION_REGISTRY_TYPE = "conf";
    static final String RESOURCES_REGISTRY_TYPE = "resources";

    //connector resource key word constants
    static final String CONNECTOR_RESOURCES = "connector-resources";
    static final String CONNECTOR_TEST_FOLDER = "test";

    //test case key word constants
    static final String TEST_CASES = "test-cases";
    static final String TEST_CASE_REQUEST_PATH = "request-path";
    static final String TEST_CASE_REQUEST_METHOD = "request-method";
    static final String TEST_CASE_PROTOCOL_TYPE = "request-protocol";
    static final String TEST_CASE_INPUT = "input";
    static final String TEST_CASE_INPUT_PAYLOAD = "payload";
    static final String TEST_CASE_INPUT_PROPERTIES = "properties";
    static final String TEST_CASE_INPUT_PROPERTY = "property";
    static final String TEST_CASE_INPUT_PROPERTY_NAME = "name";
    static final String TEST_CASE_INPUT_PROPERTY_VALUE = "value";
    static final String TEST_CASE_INPUT_PROPERTY_SCOPE = "scope";
    static final String TEST_CASE_INPUT_PROPERTY_TYPE = "type";
    static final String TEST_CASE_INPUT_VARIABLES = "variables";
    static final String TEST_CASE_INPUT_VARIABLE_NAME = "name";
    static final String TEST_CASE_INPUT_VARIABLE_VALUE = "value";
    static final String TEST_CASE_INPUT_VARIABLE_TYPE = "type";
    static final String TEST_CASE_ASSERTIONS = "assertions";
    static final String TEST_CASE_ASSERTION_EQUALS = "assertEquals";
    static final String TEST_CASE_ASSERTION_NOTNULL = "assertNotNull";
    static final String ASSERTION_ACTUAL = "actual";
    static final String ASSERTION_EXPECTED = "expected";
    static final String ASSERTION_MESSAGE = "message";
    static final String INPUT_PROPERTY_SCOPE_DEFAULT = "default";
    static final String INPUT_PROPERTY_SCOPE_AXIS2 = "axis2";
    static final String INPUT_PROPERTY_SCOPE_TRANSPORT = "transport";
    static final String INPUT_PROPERTY_BODY = "$body";
    static final String INPUT_PROPERTY_CONTEXT = "$ctx";
    static final String INPUT_PROPERTY_AXIS2 = "$axis2";
    static final String INPUT_PROPERTY_TRANSPORT = "$trp";
    static final String RESPONSE_PROPERTY_STATUS_CODE = "$statusCode";
    static final String RESPONSE_PROPERTY_HTTP_VERSION = "$httpVersion";

    //mock service key word constants
    static final String MOCK_SERVICES = "mock-services";

    //data service mock key word constants
    static final String MOCK_SERVICE_TYPE = "type";
    static final String MOCK_SERVICE_TYPE_DATA_SERVICE = "dataservice";
    static final String MOCK_DATA_SERVICE_OPERATIONS = "operations";
    static final String MOCK_DATA_SERVICE_OPERATION = "operation";
    static final String MOCK_DATA_SERVICE_OPERATION_NAME = "name";
    static final String MOCK_DATA_SERVICE_RESOURCE_METHOD = "method";
    static final String MOCK_DATA_SERVICE_RESOURCE_PATH = "path";
    static final String MOCK_DATA_SERVICE_REQUEST = "request";
    static final String MOCK_DATA_SERVICE_PARAMS = "params";
    static final String MOCK_DATA_SERVICE_PARAM = "param";
    static final String MOCK_DATA_SERVICE_PARAM_ITEM = "item";
    static final String MOCK_DATA_SERVICE_PAYLOAD = "payload";
    static final String MOCK_DATA_SERVICE_ERROR = "error";
    static final String MOCK_DATA_SERVICE_RESPONSE = "response";
    static final String SERVICE_NAME = "service-name";
    static final String SERVICE_HOST = "localhost";
    static final String SERVICE_PORT = "port";
    static final String SERVICE_CONTEXT = "context";
    static final String SERVICE_RESOURCES = "resources";
    static final String SERVICE_RESOURCE_SUBCONTEXT = "sub-context";
    static final String SERVICE_RESOURCE_METHOD = "method";
    static final String SERVICE_RESOURCE_REQUEST = "request";
    static final String SERVICE_RESOURCE_RESPONSE = "response";
    static final String SERVICE_RESOURCE_PAYLOAD = "payload";
    static final String SERVICE_RESOURCE_RESPONSE_CODE = "status-code";
    static final String SERVICE_RESOURCE_HEADERS = "headers";
    static final String SERVICE_RESOURCE_HEADER_NAME = "name";
    static final String SERVICE_RESOURCE_HEADER_VALUE = "value";
    static final String END_POINT = "endpoint";
    public static final String URI = "uri";
    static final String URI_TEMPLATE = "uri-template";
    public static final String HTTP = "http://";
    static final String GET_METHOD = "GET";
    static final String POST_METHOD = "POST";
    static final String PUT_METHOD = "PUT";
    static final String DELETE_METHOD = "DELETE";
    static final String PATCH_METHOD = "PATCH";
    static final String OPTIONS_METHOD = "OPTIONS";
    static final String HEAD_METHOD = "HEAD";

    //api/proxy invoke constants
    static final String HTTP_LOCALHOST_URL = "http://localhost:";
    static final String HTTP_KEY = "http";
    static final String HTTPS_KEY = "https";
    static final String HTTPS_LOCALHOST_URL = "https://localhost:";
    static final String PROXY_INVOKE_PREFIX_URL = "/services/";

    //test summary report constants
    static final String PASSED_KEY = "PASSED";
    static final String FAILED_KEY = "FAILED";
    static final String SKIPPED_KEY = "SKIPPED";
    static final String DEPLOYMENT_STATUS = "deploymentStatus";
    static final String DEPLOYMENT_EXCEPTION = "deploymentException";
    static final String DEPLOYMENT_DESCRIPTION = "deploymentDescription";
    static final String TEST_CASE_NAME = "testCaseName";
    static final String MEDIATION_STATUS = "mediationStatus";
    static final String MEDIATION_EXCEPTION = "mediationException";
    static final String CURRENT_TESTCASE = "currentTestCase";
    static final String ASSERTION_EXCEPTION = "exception";
    static final String ASSERTION_STATUS = "assertionStatus";
    static final String ASSERTION_EXPRESSION = "assertionExpression";
    static final String ASSERTION_TYPE = "assertionType";
    static final String FAILURE_ASSERTIONS = "failureAssertions";
    static final String ASSERTION_DESCRIPTION = "assertionDescription";

    //parameter constants
    static final String PRAM_TEMP_DIR = "java.io.tmpdir";
    static final String CALL_START_TAG = "<call";
    static final String CALL_END_TAG = "</call>";
    static final String CALL_BLOCKING_ATTRIBUTE = "blocking";

    //common constants
    static final String NEW_LINE = "\n";
    static final String EMPTY_VALUE = "";
    static final String BACK_SLASH = "/";
    static final String STRING_NULL = "null";
    static final String STRING_COLON = ":";
    static final String STRING_UTF8 = "UTF-8";
    static final String STRING_TRUE = "true";

    //input data formats
    static final String XML_FORMAT = "XML";
    static final String JSON_FORMAT = "JSON";
    static final String TEXT_FORMAT = "TEXT";
    static final String TEXT_NAMESPACE = "http://ws.apache.org/commons/ns/payload";
    static final String SYNAPSE_NAMESPACE = "http://ws.apache.org/ns/synapse";

    //synapse property constants
    public static final String IS_RUNNING_AS_UNIT_TEST = "IS_RUNNING_AS_UNIT_TEST";
    public static final String COVERAGE_ARTIFACT_KEY = "COVERAGE_ARTIFACT_KEY";
}
