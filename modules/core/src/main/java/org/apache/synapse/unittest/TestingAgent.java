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
import org.apache.axis2.AxisFault;
import org.apache.axis2.context.ConfigurationContext;
import org.apache.axis2.description.Parameter;
import org.apache.axis2.engine.AxisConfiguration;
import org.apache.http.HttpResponse;
import org.apache.commons.logging.Log;
import org.apache.commons.logging.LogFactory;
import org.apache.synapse.MessageContext;
import org.apache.synapse.SynapseConstants;
import org.apache.synapse.api.API;
import org.apache.synapse.config.SynapseConfiguration;
import org.apache.synapse.core.SynapseEnvironment;
import org.apache.synapse.core.axis2.Axis2SynapseEnvironment;
import org.apache.synapse.deployers.APIDeployer;
import org.apache.synapse.deployers.EndpointDeployer;
import org.apache.synapse.deployers.LocalEntryDeployer;
import org.apache.synapse.deployers.ProxyServiceDeployer;
import org.apache.synapse.deployers.SequenceDeployer;
import org.apache.synapse.deployers.TemplateDeployer;
import org.apache.synapse.mediators.base.SequenceMediator;
import org.apache.synapse.mediators.template.TemplateMediator;
import org.apache.synapse.unittest.testcase.data.classes.Artifact;
import org.apache.synapse.unittest.testcase.data.classes.MediatorCoverage;
import org.apache.synapse.unittest.testcase.data.classes.SynapseTestCase;
import org.apache.synapse.unittest.testcase.data.classes.TestCase;
import org.apache.synapse.unittest.testcase.data.classes.TestCaseSummary;
import org.apache.synapse.unittest.testcase.data.classes.TestSuiteSummary;
import org.jaxen.JaxenException;

import java.io.IOException;
import java.util.AbstractMap;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.ListIterator;
import java.util.Map;
import java.util.Set;
import javax.xml.namespace.QName;

import static org.apache.synapse.unittest.Constants.API_CONTEXT;
import static org.apache.synapse.unittest.Constants.HTTP_KEY;
import static org.apache.synapse.unittest.Constants.TYPE_API;
import static org.apache.synapse.unittest.Constants.TYPE_DATASOURCE;
import static org.apache.synapse.unittest.Constants.TYPE_DATA_SERVICE;
import static org.apache.synapse.unittest.Constants.TYPE_ENDPOINT;
import static org.apache.synapse.unittest.Constants.TYPE_LOCAL_ENTRY;
import static org.apache.synapse.unittest.Constants.TYPE_PROXY;
import static org.apache.synapse.unittest.Constants.TYPE_SEQUENCE;
import static org.apache.synapse.unittest.Constants.TYPE_TEMPLATE;

/**
 * Testing agent deploy receiving artifact data in relevant deployer and mediate test cases on it.
 * Returns the results of artifact deployment and test case mediation to the RequestHandler
 */
class TestingAgent {

    private Log log = LogFactory.getLog(TestingAgent.class.getName());
    private SynapseConfiguration synapseConfiguration = new SynapseConfiguration();
    private String mainTestArtifactType = null;
    private String proxyTransportMethod = null;
    private String key = null;
    private String primaryArtifactKey = null;
    private OMElement artifactNode = null;
    private String exception = null;
    private Map<String, String> deploymentStats = new HashMap<>();
    // artifacts deployed through UnitTestArtifactDeployerRegistry, in deployment order
    private List<ExternalDeployment> externalDeployments = new ArrayList<>();
    /**
     * Externally deployed artifacts whose undeploy failed, by type and name. An agent is created per test suite, so
     * they are kept here for the later suites, which retry the undeploy before they deploy external artifacts and
     * when they finish. Guarded by {@link #EXTERNAL_DEPLOYMENT_LOCK}, which suites also hold while they deploy and
     * undeploy external artifacts, so that a retry never undeploys an artifact another suite is deploying. A slow
     * deployment, e.g. a datasource whose pool cannot connect, therefore delays the others. The datasource
     * repository registers one datasource at a time anyway.
     */
    private static final Map<String, ExternalDeployment> FAILED_EXTERNAL_UNDEPLOYMENTS = new LinkedHashMap<>();
    private static final Object EXTERNAL_DEPLOYMENT_LOCK = new Object();
    private DataServiceArtifactDeployer dataServiceDeployer = null;

    /**
     * Check artifact type and pass the test-artifact data to the relevant deployment mechanism.
     *
     * @param synapseTestCase test cases data received from client
     * @return Result of the deployment and exception status
     */
    Map.Entry<Boolean, TestSuiteSummary> processTestArtifact(SynapseTestCase synapseTestCase,
                                                             TestSuiteSummary testSuiteSummary) {
        mainTestArtifactType = synapseTestCase.getArtifacts().getTestArtifact().getArtifactType();
        proxyTransportMethod = synapseTestCase.getArtifacts().getTestArtifact().getTransportMethod();
        String artifactNameOrKey = synapseTestCase.getArtifacts().getTestArtifact().getArtifactNameOrKey();
        OMElement artifact = synapseTestCase.getArtifacts().getTestArtifact().getArtifact();
        boolean isArtifactDeployed = false;
        ConfigurationDeployer config = new ConfigurationDeployer();

        try {
            //check artifact type and pass the artifact to the relevant deployment
            switch (mainTestArtifactType) {

                case TYPE_SEQUENCE:
                    Map.Entry<SynapseConfiguration, String> pairOfSequenceDeployment =
                            config.deploySequenceArtifact(artifact, artifactNameOrKey);
                    synapseConfiguration = pairOfSequenceDeployment.getKey();
                    key = pairOfSequenceDeployment.getValue();

                    if (key.contains(artifactNameOrKey)) {
                        isArtifactDeployed = true;
                        deploymentStats.put(key, TYPE_SEQUENCE);
                        testSuiteSummary.setDeploymentStatus(Constants.PASSED_KEY);
                        log.info("Primary test Sequence artifact deployed successfully");
                        
                        // Register sequence for coverage tracking
                        registerSequenceForCoverage(synapseConfiguration, key);
                        primaryArtifactKey = "Sequence:" + key;
                    } else {
                        String errorMessage = "Sequence " + artifactNameOrKey + " deployment failed";
                        log.error(errorMessage);
                        testSuiteSummary.setDeploymentStatus(Constants.FAILED_KEY);
                        testSuiteSummary.setDeploymentException(errorMessage);
                    }
                    break;

                case TYPE_PROXY:
                    Map.Entry<SynapseConfiguration, String> pairOfProxyDeployment =
                            config.deployProxyArtifact(artifact, artifactNameOrKey);
                    synapseConfiguration = pairOfProxyDeployment.getKey();
                    key = pairOfProxyDeployment.getValue();

                    if (key.contains(artifactNameOrKey)) {
                        isArtifactDeployed = true;
                        deploymentStats.put(key, TYPE_PROXY);
                        testSuiteSummary.setDeploymentStatus(Constants.PASSED_KEY);
                        log.info("Primary test Proxy artifact deployed successfully");
                    } else {
                        String errorMessage = "Proxy " + artifactNameOrKey + " deployment failed";
                        log.error(errorMessage);
                        testSuiteSummary.setDeploymentStatus(Constants.FAILED_KEY);
                        testSuiteSummary.setDeploymentException(errorMessage);
                    }
                    break;

                case TYPE_API:
                    Map.Entry<SynapseConfiguration, String> pairofApiDeployment =
                            config.deployApiArtifact(artifact, artifactNameOrKey);
                    synapseConfiguration = pairofApiDeployment.getKey();
                    key = pairofApiDeployment.getValue();
                    artifactNode = artifact;

                    if (key.contains(artifactNameOrKey)) {
                        isArtifactDeployed = true;
                        deploymentStats.put(key, TYPE_API);
                        testSuiteSummary.setDeploymentStatus(Constants.PASSED_KEY);
                        log.info("Primary test API artifact deployed successfully");
                        
                        // Register API for coverage tracking
                        registerAPIForCoverage(synapseConfiguration, key);
                        primaryArtifactKey = "API:" + key;
                    } else {
                        String errorMessage = "API " + artifactNameOrKey + " deployment failed";
                        log.error(errorMessage);
                        testSuiteSummary.setDeploymentStatus(Constants.FAILED_KEY);
                        testSuiteSummary.setDeploymentException(errorMessage);
                    }
                    break;

                default:
                    throw new IOException("Undefined operation type for <test-artifact> given in unit testing agent");

            }
        } catch (Exception e) {
            log.error("Primary test artifact " + mainTestArtifactType + " deployment failed", e);
            exception = CommonUtils.stackTraceToString(e);
            testSuiteSummary.setDeploymentStatus(Constants.FAILED_KEY);
            testSuiteSummary.setDeploymentException(exception);
        }

        return new AbstractMap.SimpleEntry<>(isArtifactDeployed, testSuiteSummary);
    }

    /**
     * Check artifact type and pass the supportive-artifact data to the relevant deployment mechanism.
     *
     * @param synapseTestCase test cases data received from client
     * @return Result of the deployment and exception status
     */
    Map.Entry<Boolean, TestSuiteSummary> processSupportiveArtifacts(SynapseTestCase synapseTestCase,
                                                                    TestSuiteSummary testSuiteSummary) {
        boolean isArtifactDeployed = true;

        try {
            validateMockDataServices(synapseTestCase);
        } catch (IOException e) {
            log.error("Invalid data service mocks", e);
            exception = CommonUtils.stackTraceToString(e);
            testSuiteSummary.setDeploymentStatus(Constants.FAILED_KEY);
            testSuiteSummary.setDeploymentException(exception);
            return new AbstractMap.SimpleEntry<>(false, testSuiteSummary);
        }

        for (int x : getSupportiveArtifactDeploymentOrder(synapseTestCase)) {
            if (isArtifactDeployed) {
                try {
                    //check artifact type and pass the artifact to the relevant deployment
                    isArtifactDeployed = processForArtifactTypes(synapseTestCase, x);

                } catch (Exception e) {
                    log.error("Supportive test artifact deployment failed", e);
                    exception = CommonUtils.stackTraceToString(e);
                    testSuiteSummary.setDeploymentStatus(Constants.FAILED_KEY);
                    testSuiteSummary.setDeploymentException(exception);
                    isArtifactDeployed = false;
                }
            } else {
                log.error(synapseTestCase.getArtifacts().getSupportiveArtifact(x).getArtifactType()
                        + " primary test artifact deployment failed");
                break;
            }
        }

        return new AbstractMap.SimpleEntry<>(isArtifactDeployed, testSuiteSummary);
    }

    /**
     * Every mocked data service must be deployed as a supportive artifact in the same test suite.
     *
     * @param synapseTestCase test cases data received from client
     * @throws IOException if a mock refers to a data service which is not a supportive artifact
     */
    private void validateMockDataServices(SynapseTestCase synapseTestCase) throws IOException {
        Set<String> dataServices = new HashSet<>();
        for (int x = 0; x < synapseTestCase.getArtifacts().getSupportiveArtifactCount(); x++) {
            Artifact supportiveArtifact = synapseTestCase.getArtifacts().getSupportiveArtifact(x);
            if (TYPE_DATA_SERVICE.equals(supportiveArtifact.getArtifactType())) {
                dataServices.add(supportiveArtifact.getArtifactNameOrKey());
            }
        }
        for (String mockedService : synapseTestCase.getMockDataServices().keySet()) {
            if (!dataServices.contains(mockedService)) {
                throw new IOException("Mocked data service '" + mockedService
                        + "' is not deployed as a supportive artifact");
            }
        }
    }

    /**
     * Supportive artifacts are deployed in the order they are defined, except datasources which are deployed
     * first since data services depend on them.
     *
     * @param synapseTestCase test cases data received from client
     * @return indexes of the supportive artifacts in deployment order
     */
    private List<Integer> getSupportiveArtifactDeploymentOrder(SynapseTestCase synapseTestCase) {
        List<Integer> dataSources = new ArrayList<>();
        List<Integer> others = new ArrayList<>();
        for (int x = 0; x < synapseTestCase.getArtifacts().getSupportiveArtifactCount(); x++) {
            if (TYPE_DATASOURCE.equals(synapseTestCase.getArtifacts().getSupportiveArtifact(x).getArtifactType())) {
                dataSources.add(x);
            } else {
                others.add(x);
            }
        }
        dataSources.addAll(others);
        return dataSources;
    }

    /**
     * Check artifact type and pass the supportive-artifact data to the relevant deployment mechanism.
     *
     * @param synapseTestCase test cases data received from client
     * @param index           index of supportive artifact
     * @return true if supportive artifact deployed else return false
     */
    private boolean processForArtifactTypes(SynapseTestCase synapseTestCase, int index) throws IOException {

        String supportiveArtifactType = synapseTestCase.getArtifacts().getSupportiveArtifact(index).getArtifactType();
        String artifactNameOrKey = synapseTestCase.getArtifacts().getSupportiveArtifact(index).getArtifactNameOrKey();
        OMElement artifact = synapseTestCase.getArtifacts().getSupportiveArtifact(index).getArtifact();
        ConfigurationDeployer config = new ConfigurationDeployer();

        switch (supportiveArtifactType) {
            case TYPE_SEQUENCE:
                Map.Entry<SynapseConfiguration, String> pairOfSequenceDeployment =
                        config.deploySequenceArtifact(artifact, artifactNameOrKey);
                synapseConfiguration = pairOfSequenceDeployment.getKey();
                key = pairOfSequenceDeployment.getValue();
                
                // Register supporting sequences for coverage tracking
                registerSequenceForCoverage(synapseConfiguration, key);
                break;

            case TYPE_PROXY:
                Map.Entry<SynapseConfiguration, String> pairofProxyDeployment =
                        config.deployProxyArtifact(artifact, artifactNameOrKey);
                synapseConfiguration = pairofProxyDeployment.getKey();
                key = pairofProxyDeployment.getValue();
                break;

            case TYPE_API:
                Map.Entry<SynapseConfiguration, String> pairofApiDeployment =
                        config.deployApiArtifact(artifact, artifactNameOrKey);
                synapseConfiguration = pairofApiDeployment.getKey();
                key = pairofApiDeployment.getValue();
                break;

            case TYPE_ENDPOINT:
                Map.Entry<SynapseConfiguration, String> pairOfEndpointDeployment =
                        config.deployEndpointArtifact(artifact, artifactNameOrKey);
                synapseConfiguration = pairOfEndpointDeployment.getKey();
                key = pairOfEndpointDeployment.getValue();
                break;

            case TYPE_LOCAL_ENTRY:
                Map.Entry<SynapseConfiguration, String> pairOfLocalEntryDeployment =
                        config.deployLocalEntryArtifact(artifact, artifactNameOrKey);
                synapseConfiguration = pairOfLocalEntryDeployment.getKey();
                key = pairOfLocalEntryDeployment.getValue();
                break;
            case TYPE_TEMPLATE:
                Map.Entry<SynapseConfiguration, String> pairOfTemplateDeployment =
                        config.deployTemplateArtifact(artifact, artifactNameOrKey);
                synapseConfiguration = pairOfTemplateDeployment.getKey();
                key = pairOfTemplateDeployment.getValue();
                // Register template for coverage tracking
                registerTemplateForCoverage(synapseConfiguration, key);
                break;
            case TYPE_DATA_SERVICE:
                // data services are tracked and undeployed by the data service deployer, not in deploymentStats
                key = getDataServiceDeployer().deploy(artifact, artifactNameOrKey,
                        synapseTestCase.getMockDataServices().get(artifactNameOrKey));
                return true;
            default:
                UnitTestArtifactDeployer externalDeployer =
                        UnitTestArtifactDeployerRegistry.getDeployer(supportiveArtifactType);
                if (externalDeployer == null) {
                    throw new IOException("Undefined artifact type '" + supportiveArtifactType
                            + "' for <supportive-artifacts> given in unit testing agent");
                }
                synchronized (EXTERNAL_DEPLOYMENT_LOCK) {
                    // an artifact an earlier suite could not undeploy may have the name of this one
                    retryFailedExternalUndeployments();
                    try {
                        key = externalDeployer.deploy(artifact, artifactNameOrKey);
                    } catch (Exception e) {
                        // the suite result shows only this message, so it carries the reason
                        throw new IOException(supportiveArtifactType + " " + artifactNameOrKey + " deployment failed: "
                                + e.getMessage() + leftoverHint(supportiveArtifactType), e);
                    }
                    ExternalDeployment deployment =
                            new ExternalDeployment(externalDeployer, supportiveArtifactType, key);
                    // this suite owns the artifact now, so an earlier record of the same name is stale
                    FAILED_EXTERNAL_UNDEPLOYMENTS.remove(deployment.id());
                    externalDeployments.add(deployment);
                }
                log.info(key + " - " + supportiveArtifactType + " supportive artifact deployed successfully");
                return true;
        }

        if (key.contains(artifactNameOrKey)) {
            log.info(key + " - " + supportiveArtifactType + " supportive artifact deployed successfully");
            deploymentStats.put(key, supportiveArtifactType);
            return true;
        } else {
            log.info(key + " - " + supportiveArtifactType + " supportive artifact deployment failed");
            return false;
        }
    }

    /**
     * Check artifact type and pass the test case data to the relevant mediation.
     *
     * @param synapseTestCase test cases data received from client
     */
    void processTestCases(SynapseTestCase synapseTestCase, TestSuiteSummary testSuiteSummary) {
        int testCaseCount = synapseTestCase.getTestCases().getTestCaseCount();
        log.info(testCaseCount + " Test case(s) ready to execute");
        String currentTestCaseName = null;

        try {
            //execute test cases with synapse configurations and test data
            for (int i = 0; i < testCaseCount; i++) {
                TestCaseSummary testSummary = new TestCaseSummary();
                TestCase currentTestCase = synapseTestCase.getTestCases().getTestCase(i);
                currentTestCaseName = currentTestCase.getTestCaseName();
                testSummary.setTestCaseName(currentTestCaseName);
                testSuiteSummary.setRecentTestCaseName(currentTestCaseName);

                if (!TYPE_SEQUENCE.equals(mainTestArtifactType) && !currentTestCase.getVariableMap().isEmpty()) {
                    log.warn("Input variables are supported only for sequence test cases. Ignoring variables " +
                            "defined in the test case - " + currentTestCaseName);
                }

                switch (mainTestArtifactType) {
                    case TYPE_SEQUENCE:
                        String inputVariableError =
                                TestCasesMediator.validateInputVariables(currentTestCase.getVariableMap());
                        if (inputVariableError != null) {
                            String errorMessage = "Invalid input variables - " + inputVariableError;
                            log.error("Skipping the test case - " + currentTestCaseName + ". " + errorMessage);
                            testSuiteSummary.setMediationStatus(Constants.PASSED_KEY);
                            testSummary.setMediationStatus(Constants.FAILED_KEY);
                            testSummary.setTestException(errorMessage);
                            break;
                        }

                        Map.Entry<Boolean, MessageContext> mediateResult =
                                TestCasesMediator.sequenceMediate(currentTestCase, synapseConfiguration, key);

                        testSuiteSummary.setMediationStatus(Constants.PASSED_KEY);
                        Boolean mediationResult = mediateResult.getKey();
                        MessageContext resultedMessageContext = mediateResult.getValue();

                        //check whether mediation is success or not
                        checkAssertionWithSequenceMediation
                                (mediationResult, resultedMessageContext, currentTestCase, testSummary);
                        break;

                    case TYPE_PROXY:
                        Map.Entry<String, HttpResponse> invokedProxyResult = TestCasesMediator
                                .proxyServiceExecutor(currentTestCase, proxyTransportMethod, key);

                        testSuiteSummary.setMediationStatus(Constants.PASSED_KEY);
                        checkAssertionWithProxyMediation(invokedProxyResult, currentTestCase, testSummary);
                        break;

                    case TYPE_API:
                        String context = artifactNode.getAttributeValue(new QName(API_CONTEXT));
                        String resourceMethod = currentTestCase.getRequestMethod();
                        String protocolType = currentTestCase.getProtocolType();
                        if (protocolType == null || protocolType.isEmpty()) {
                            protocolType = HTTP_KEY;
                        }
                        Map.Entry<String, HttpResponse> invokedApiResult = TestCasesMediator.apiResourceExecutor
                                (currentTestCase, context, resourceMethod, protocolType);

                        testSuiteSummary.setMediationStatus(Constants.PASSED_KEY);
                        checkAssertionWithAPIMediation(invokedApiResult, currentTestCase, testSummary);
                        break;

                    default:
                        break;
                }

                testSuiteSummary.addTestCaseSumamry(testSummary);
            }
        } catch (Exception e) {
            log.error("Error occurred while running test cases", e);
            exception = CommonUtils.stackTraceToString(e);
            testSuiteSummary.setRecentTestCaseName(currentTestCaseName);
            testSuiteSummary.setMediationStatus(Constants.FAILED_KEY);
            testSuiteSummary.setMediationException(exception);
        }
    }

    /**
     * Check assertion results with results of sequence mediation.
     *
     * @param mediationResult        result of mediation of sequence
     * @param resultedMessageContext message context of mediation of sequence
     * @param currentTestCase        current running test case data
     * @param testSummary            data storing object for test summary
     */
    private void checkAssertionWithSequenceMediation(boolean mediationResult, MessageContext resultedMessageContext,
                                                     TestCase currentTestCase, TestCaseSummary testSummary) throws JaxenException {
        if (mediationResult) {
            testSummary.setMediationStatus(Constants.PASSED_KEY);
            Assertor.doAssertionSequence(currentTestCase, resultedMessageContext, testSummary);
        } else {
            String assertMessage = "Sequence mediation failed, check the server logs for more details";
            log.error(assertMessage);
            testSummary.setMediationStatus(Constants.FAILED_KEY);
            testSummary.setTestException(assertMessage);
        }
    }

    /**
     * Check assertion results with results of sequence mediation.
     *
     * @param invokedProxyResult result of proxy invoke
     * @param currentTestCase    current running test case data
     * @param testSummary        data storing object for test summary
     */
    private void checkAssertionWithProxyMediation(Map.Entry<String, HttpResponse> invokedProxyResult,
                                                  TestCase currentTestCase, TestCaseSummary testSummary) {

        if (invokedProxyResult.getValue() != null) {
            testSummary.setMediationStatus(Constants.PASSED_KEY);
            Assertor.doAssertionService(currentTestCase, invokedProxyResult, testSummary);
        } else {
            String assertMessage = "Proxy service invoked URL - " + invokedProxyResult.getKey() + "\nProxy service " +
                    "mediation phase failed due to respond of the proxy service was null, " +
                    "check the server logs for more details";
            log.error(assertMessage);
            testSummary.setMediationStatus(Constants.FAILED_KEY);
            testSummary.setTestException(assertMessage);
        }
    }

    /**
     * Check assertion results with results of sequence mediation.
     *
     * @param invokedApiResult result of API invoke
     * @param currentTestCase  current running test case data
     * @param testSummary      data storing object for test summary
     */
    private void checkAssertionWithAPIMediation(Map.Entry<String, HttpResponse> invokedApiResult,
                                                TestCase currentTestCase, TestCaseSummary testSummary) {
        if (invokedApiResult.getValue() != null) {
            testSummary.setMediationStatus(Constants.PASSED_KEY);
            Assertor.doAssertionService(currentTestCase, invokedApiResult, testSummary);
        } else {
            String assertMessage = "API invoked URL - " + invokedApiResult.getKey() + "\nAPI mediation phase failed " +
                    "due to respond of the API resource was null, check the server logs for more details";
            log.error(assertMessage);
            testSummary.setMediationStatus(Constants.FAILED_KEY);
            testSummary.setTestException(assertMessage);
        }
    }

    /**
     * Undeploy all the artifacts used in the recent unit test.
     */
    void artifactUndeployer() {
        try {
            //create a synapse configuration and set all axis2 configuration to it
            SynapseConfiguration synapseConfig = UnitTestingExecutor.getExecuteInstance().getSynapseConfiguration();
            AxisConfiguration axisConfiguration = synapseConfig.getAxisConfiguration();
            ConfigurationContext configurationContext = new ConfigurationContext(axisConfiguration);
            SynapseEnvironment synapseEnvironment = new Axis2SynapseEnvironment(configurationContext, synapseConfig);

            axisConfiguration.addParameter(new Parameter(SynapseConstants.SYNAPSE_ENV, synapseEnvironment));
            axisConfiguration.addParameter(new Parameter(SynapseConstants.SYNAPSE_CONFIG, synapseConfig));
            configurationContext.setAxisConfiguration(axisConfiguration);

            for (Map.Entry<String, String> unDeployEntry : deploymentStats.entrySet()) {
                String artifactName = unDeployEntry.getKey();
                String unDeployableArtifactType = unDeployEntry.getValue();

                switch (unDeployableArtifactType) {
                    case TYPE_SEQUENCE:
                        SequenceDeployer sequenceDeployer = new SequenceDeployer();
                        sequenceDeployer.init(configurationContext);
                        sequenceDeployer.undeploySynapseArtifact(artifactName);
                        break;

                    case TYPE_PROXY:
                        ProxyServiceDeployer proxyDeployer = new ProxyServiceDeployer();
                        proxyDeployer.init(configurationContext);
                        proxyDeployer.undeploySynapseArtifact(artifactName);
                        break;

                    case TYPE_API:
                        APIDeployer apiDeployer = new APIDeployer();
                        apiDeployer.init(configurationContext);
                        apiDeployer.undeploySynapseArtifact(artifactName);
                        break;

                    case TYPE_ENDPOINT:
                        EndpointDeployer endpointDeployer = new EndpointDeployer();
                        endpointDeployer.init(configurationContext);
                        endpointDeployer.undeploySynapseArtifact(artifactName);
                        break;

                    case TYPE_LOCAL_ENTRY:
                        LocalEntryDeployer localEntryDeployer = new LocalEntryDeployer();
                        localEntryDeployer.init(configurationContext);
                        localEntryDeployer.undeploySynapseArtifact(artifactName);
                        break;

                    case TYPE_TEMPLATE:
                        TemplateDeployer templateDeployer = new TemplateDeployer();
                        templateDeployer.init(configurationContext);
                        templateDeployer.undeploySynapseArtifact(artifactName);
                        break;

                    default:
                        break;
                }
            }
            log.info("Undeployed all the deployed test and supportive artifacts");

        } catch (AxisFault e) {
            log.error("Error while undeploying the artifacts", e);
        } finally {
            undeployDataServicesAndExternalArtifacts();
        }
    }

    /**
     * Register API for mediator coverage tracking.
     *
     * @param synapseConfig synapse configuration
     * @param apiName       API name
     */
    private void registerAPIForCoverage(SynapseConfiguration synapseConfig, String apiName) {
        try {
            API api = synapseConfig.getAPI(apiName);
            if (api != null) {
                MediatorRegistry.getInstance().registerAPI(api);
            }
        } catch (Exception e) {
            log.warn("Failed to register API for coverage tracking: " + apiName, e);
        }
    }

    /**
     * Register Sequence for mediator coverage tracking.
     *
     * @param synapseConfig synapse configuration
     * @param sequenceName  Sequence name
     */
    private void registerSequenceForCoverage(SynapseConfiguration synapseConfig, String sequenceName) {
        try {
            SequenceMediator sequence = (SequenceMediator) synapseConfig.getSequence(sequenceName);
            if (sequence != null) {
                MediatorRegistry.getInstance().registerSequence(sequence, null);
            }
        } catch (Exception e) {
            log.warn("Failed to register Sequence for coverage tracking: " + sequenceName, e);
        }
    }

    /**
     * Register Template for mediator coverage tracking.
     *
     * @param synapseConfig synapse configuration
     * @param templateName  Template name
     */
    private void registerTemplateForCoverage(SynapseConfiguration synapseConfig, String templateName) {
        try {
            TemplateMediator template = synapseConfig.getSequenceTemplate(templateName);
            if (template != null) {
                MediatorRegistry.getInstance().registerTemplate(template);
            }
        } catch (Exception e) {
            log.warn("Failed to register Template for coverage tracking: " + templateName, e);
        }
    }

    /**
     * Generate coverage report and add to test suite summary.
     *
     * @param testSuiteSummary test suite summary object
     */
    void generateCoverageReport(TestSuiteSummary testSuiteSummary) {
        try {
            MediatorRegistry tracker = MediatorRegistry.getInstance();

            for (String artifactKey : tracker.getRegisteredArtifacts()) {
                String[] parts = artifactKey.split(":", 2);
                if (parts.length == 2) {
                    String artifactType = parts[0];
                    String artifactName = parts[1];

                    MediatorCoverage coverage = new MediatorCoverage(artifactType, artifactName);

                    // Check if artifact has any referenced artifacts (sequences or templates)
                    Set<String> referencedArtifacts = tracker.getReferencedArtifacts(artifactKey);
                    boolean hasReferences = !referencedArtifacts.isEmpty();

                    // Use includeReferences parameter to control aggregation for counts (for coverage %)
                    coverage.setTotalMediators(tracker.getTotalMediatorCount(artifactKey, hasReferences));
                    coverage.setExecutedMediators(tracker.getExecutedMediatorCount(artifactKey, hasReferences));

                    // Get only own mediator IDs for mediatorDetails (not aggregated)
                    Set<String> allMediatorIds = tracker.getAllMediatorIds(artifactKey);
                    Set<String> executedMediatorIds = tracker.getExecutedMediatorIds(artifactKey);

                    // Add all mediators with execution status
                    for (String mediatorId : allMediatorIds) {
                        boolean isExecuted = executedMediatorIds.contains(mediatorId);
                        coverage.addMediatorExecutionStatus(mediatorId, isExecuted);
                    }

                    // Add referenced artifact keys if any
                    if (hasReferences) {
                        for (String refArtifactKey : referencedArtifacts) {
                            coverage.addReferencedArtifact(refArtifactKey);
                        }
                    }

                    coverage.calculateCoveragePercentage();

                    // Set as primary or add as supporting artifact
                    if (artifactKey.equals(primaryArtifactKey)) {
                        testSuiteSummary.setPrimaryCoverage(coverage);
                    } else {
                        testSuiteSummary.addMediatorCoverage(coverage);
                    }
                }
            }

            // Generate JSON report
            testSuiteSummary.generateCoverageReportJson();

            log.info("Coverage report generated successfully");

        } catch (Exception e) {
            log.error("Error generating coverage report", e);
        }
    }

    private DataServiceArtifactDeployer getDataServiceDeployer() {
        if (dataServiceDeployer == null) {
            SynapseConfiguration configuration = UnitTestingExecutor.getExecuteInstance().getSynapseConfiguration();
            dataServiceDeployer = new DataServiceArtifactDeployer(configuration.getAxisConfiguration(),
                    configuration.getRegistry());
        }
        return dataServiceDeployer;
    }

    /**
     * Undeploy data services first and then the externally deployed artifacts (e.g. datasources) in the reverse
     * order of deployment, since data services depend on datasources.
     */
    private void undeployDataServicesAndExternalArtifacts() {
        // a suite without data services still retries the ones earlier suites could not undeploy
        if (dataServiceDeployer != null || DataServiceArtifactDeployer.hasFailedUndeployments()) {
            try {
                getDataServiceDeployer().undeployAll();
            } catch (RuntimeException e) {
                // the external artifacts, e.g. datasources, are server wide, so they are undeployed in any case
                log.error("Error while undeploying the data services", e);
            }
        }
        synchronized (EXTERNAL_DEPLOYMENT_LOCK) {
            retryFailedExternalUndeployments();
            ListIterator<ExternalDeployment> iterator =
                    externalDeployments.listIterator(externalDeployments.size());
            while (iterator.hasPrevious()) {
                undeployExternal(iterator.previous());
            }
            externalDeployments.clear();
        }
    }

    /**
     * Undeploy the external artifacts which earlier test suites could not undeploy. Must hold
     * {@link #EXTERNAL_DEPLOYMENT_LOCK}.
     */
    private void retryFailedExternalUndeployments() {
        for (ExternalDeployment deployment : new ArrayList<>(FAILED_EXTERNAL_UNDEPLOYMENTS.values())) {
            undeployExternal(deployment);
        }
    }

    /**
     * Undeploy an external artifact with the deployer that deployed it, even if the registry changed since. If it
     * fails, the artifact is kept as a failed undeployment, which a later test suite retries. Must hold
     * {@link #EXTERNAL_DEPLOYMENT_LOCK}.
     */
    private void undeployExternal(ExternalDeployment deployment) {
        try {
            deployment.deployer.undeploy(deployment.name);
        } catch (Exception e) {
            FAILED_EXTERNAL_UNDEPLOYMENTS.put(deployment.id(), deployment);
            log.error("Error while undeploying " + deployment.type + " " + deployment.name
                    + ". It is undeployed again by the next test suite", e);
            return;
        }
        FAILED_EXTERNAL_UNDEPLOYMENTS.remove(deployment.id(), deployment);
    }

    /**
     * Names the artifacts of the given type which earlier test suites could not undeploy, as one of them may be why
     * the deployment failed. Must hold {@link #EXTERNAL_DEPLOYMENT_LOCK}.
     */
    private static String leftoverHint(String type) {
        StringBuilder names = new StringBuilder();
        for (ExternalDeployment deployment : FAILED_EXTERNAL_UNDEPLOYMENTS.values()) {
            if (deployment.type.equals(type)) {
                names.append(names.length() == 0 ? "" : ", ").append(deployment.name);
            }
        }
        return names.length() == 0 ? "" : ". The " + type + " artifacts " + names + " deployed by earlier test "
                + "suites could not be undeployed. Restart the server if this " + type + " is one of them";
    }

    /**
     * An artifact deployed through the deployer registered for its type, with the deployer that deployed it.
     */
    private static final class ExternalDeployment {

        private final UnitTestArtifactDeployer deployer;
        private final String type;
        private final String name;

        private ExternalDeployment(UnitTestArtifactDeployer deployer, String type, String name) {
            this.deployer = deployer;
            this.type = type;
            this.name = name;
        }

        private String id() {
            return type + ":" + name;
        }
    }
}
