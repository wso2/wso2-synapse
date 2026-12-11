/*
 * Copyright (c) 2026, WSO2 LLC. (http://www.wso2.org) All Rights Reserved.
 *
 * WSO2 LLC. licenses this file to you under the Apache License,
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
import org.apache.axis2.deployment.Deployer;
import org.apache.axis2.deployment.DeploymentEngine;
import org.apache.axis2.deployment.repository.util.DeploymentFileData;
import org.apache.axis2.engine.AxisConfiguration;
import org.apache.axis2.engine.AxisConfigurator;
import org.apache.commons.logging.Log;
import org.apache.commons.logging.LogFactory;
import org.apache.synapse.registry.Registry;
import org.apache.synapse.unittest.testcase.data.classes.MockDataService;

import java.io.File;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.LinkedHashMap;
import java.util.Map;
import javax.xml.stream.XMLStreamException;

import static org.apache.synapse.unittest.Constants.DATA_SERVICE_DEPLOYER_DIRECTORY;
import static org.apache.synapse.unittest.Constants.DATA_SERVICE_DEPLOYER_EXTENSION;

/**
 * Deploys data service (.dbs) supportive artifacts for unit tests.
 * <p>
 * The data service deployer is provided by the hosting runtime (Micro Integrator) and registered in
 * the Axis2 {@link DeploymentEngine}. It is looked up at deployment time, so synapse has no compile
 * time dependency on it. The deployer reads the configuration from a file, hence the artifact is written to
 * a temporary .dbs file which only the owner can read. The file is deleted as soon as the deployment completes;
 * its path is kept only to identify the service on undeploy. The XSLTs generated for mocked
 * operations are not written to files. They are added to the in memory unit test registry while the
 * data service is deployed.
 */
class DataServiceArtifactDeployer {

    private static final Log log = LogFactory.getLog(DataServiceArtifactDeployer.class);

    private static final String XSLT_MEDIA_TYPE = "application/xslt+xml";

    private final AxisConfiguration axisConfiguration;
    private final Registry registry;

    /**
     * data services deployed through this deployer, by name.
     */
    private final Map<String, Deployment> deployments = new LinkedHashMap<>();

    /**
     * A deployed data service: the path its .dbs was deployed from (the file itself is already deleted) and the
     * registry paths of the mock XSLTs added for it.
     */
    private static final class Deployment {

        private final String dbsPath;
        private final List<String> registryEntries;

        private Deployment(String dbsPath, List<String> registryEntries) {
            this.dbsPath = dbsPath;
            this.registryEntries = registryEntries;
        }
    }

    DataServiceArtifactDeployer(AxisConfiguration axisConfiguration, Registry registry) {
        this.axisConfiguration = axisConfiguration;
        this.registry = registry;
    }

    /**
     * Deploy the given data service configuration.
     *
     * @param artifact    data service configuration (root element of the .dbs)
     * @param serviceName data service name, i.e. the name attribute of the root element
     * @param mock        mocked operations of the data service, or null if nothing is mocked
     * @return name of the deployed data service
     * @throws IOException if the data service could not be deployed
     */
    String deploy(OMElement artifact, String serviceName, MockDataService mock) throws IOException {
        if (serviceName == null || serviceName.isEmpty()) {
            throw new IOException("Data service artifact does not have a 'name' attribute");
        }
        Deployer deployer = getDataServiceDeployer();
        Map<String, String> xslts = new LinkedHashMap<>();
        OMElement dataService =
            mock != null ? DataServiceMockRewriter.rewrite(artifact, mock, xslts) : artifact;
        // the data services engine loads the XSLTs while deploying, so they must be in the registry by then
        List<String> addedEntries = addToRegistry(xslts, serviceName);
        File dbsFile = null;
        boolean deployed = false;
        try {
            // the deployer reads the configuration from a file and takes the service name from its contents. The
            // file is created readable by the owner only
            dbsFile = Files.createTempFile("synapse-unittest-", "." + DATA_SERVICE_DEPLOYER_EXTENSION).toFile();
            try (OutputStream out = Files.newOutputStream(dbsFile.toPath())) {
                dataService.serialize(out);
            } catch (XMLStreamException e) {
                throw new IOException("Error while writing data service '" + serviceName + "' to a file", e);
            }
            try {
                // a data service of the same name, e.g. one of the server, is rejected by the deployer and is not
                // touched
                deployer.deploy(new DeploymentFileData(dbsFile, deployer));
                // getService rejects an inactive service (serviceStatus="inactive"), which is still deployed
                if (axisConfiguration.getServiceForActivation(serviceName) == null) {
                    throw new IOException("Data service '" + serviceName + "' is not available after deployment");
                }
            } catch (IOException e) {
                // DeploymentException is an IOException
                rollback(deployer, dbsFile);
                // the deployer's own message does not say why (e.g. "... which is not valid, caused {1}")
                String cause = rootCauseMessage(e);
                throw cause != null && !cause.equals(e.getMessage())
                    ? new IOException("Error while deploying data service '" + serviceName + "': " + cause, e) : e;
            } catch (RuntimeException e) {
                rollback(deployer, dbsFile);
                throw new IOException("Error while deploying data service '" + serviceName + "'", e);
            }
            deployments.put(serviceName, new Deployment(dbsFile.getAbsolutePath(), addedEntries));
            deployed = true;
        } finally {
            if (!deployed) {
                removeFromRegistry(addedEntries);
            }
            // the deployer reads the file only while deploying. Afterwards the path only identifies the service on
            // undeploy, so the file is not kept on disk while the tests run
            if (dbsFile != null) {
                try {
                    Files.deleteIfExists(dbsFile.toPath());
                } catch (IOException e) {
                    log.warn("Could not delete temporary data service file " + dbsFile, e);
                }
            }
        }
        log.info("Data service " + serviceName + " deployed for unit testing");
        return serviceName;
    }

    /**
     * Undeploy a data service deployed through {@link #deploy(OMElement, String, MockDataService)} and remove its mock
     * XSLTs. A failure is logged.
     *
     * @param serviceName deployed data service name
     */
    void undeploy(String serviceName) {
        Deployment deployment = deployments.remove(serviceName);
        if (deployment == null) {
            return;
        }
        try {
            // the .dbs was deleted right after deployment. The deployer only matches this path against the
            // location of the deployed service and does not read the file
            getDataServiceDeployer().undeploy(deployment.dbsPath);
            log.info("Data service " + serviceName + " undeployed");
        } catch (Exception e) {
            log.error("Error while undeploying data service " + serviceName, e);
        } finally {
            removeFromRegistry(deployment.registryEntries);
        }
    }

    /**
     * Message of the innermost cause of the given exception which has a message.
     */
    private static String rootCauseMessage(Throwable e) {
        String message = null;
        for (Throwable t = e; t != null && t.getCause() != t; t = t.getCause()) {
            if (t.getMessage() != null && !t.getMessage().trim().isEmpty()) {
                message = t.getMessage().trim();
            } else if (t.getCause() == null) {
                // e.g. a NullPointerException without a message
                message = t.getClass().getName();
            }
        }
        return message;
    }

    private List<String> addToRegistry(Map<String, String> xslts, String serviceName)
        throws IOException {
        if (xslts.isEmpty()) {
            return Collections.emptyList();
        }
        if (!(registry instanceof UnitTestMockRegistry)) {
            throw new IOException(
                "Cannot mock data service '" + serviceName + "': the unit test registry is not "
                    + "available. Start the server in unit testing mode (-DsynapseTest)");
        }
        UnitTestMockRegistry mockRegistry = (UnitTestMockRegistry) registry;
        List<String> added = new ArrayList<>();
        for (Map.Entry<String, String> xslt : xslts.entrySet()) {
            added.add(
                mockRegistry.addResourceByKey(xslt.getKey(), xslt.getValue(), XSLT_MEDIA_TYPE));
        }
        return added;
    }

    private void removeFromRegistry(List<String> resourcePaths) {
        if (resourcePaths == null || resourcePaths.isEmpty()) {
            return;
        }
        UnitTestMockRegistry mockRegistry = (UnitTestMockRegistry) registry;
        for (String resourcePath : resourcePaths) {
            mockRegistry.removeResource(resourcePath);
        }
    }

    /**
     * Undeploy all the data services deployed through this deployer.
     */
    void undeployAll() {
        for (String serviceName : new ArrayList<>(deployments.keySet())) {
            undeploy(serviceName);
        }
    }

    private Deployer getDataServiceDeployer() throws AxisFault {
        AxisConfigurator configurator = axisConfiguration.getConfigurator();
        Deployer deployer = null;
        if (configurator instanceof DeploymentEngine) {
            deployer = ((DeploymentEngine) configurator).getDeployer(
                DATA_SERVICE_DEPLOYER_DIRECTORY,
                DATA_SERVICE_DEPLOYER_EXTENSION);
        }
        if (deployer == null) {
            throw new AxisFault(
                "Data service deployer is not available in the runtime. Data service artifacts "
                    + "can only be deployed when unit tests run on the Micro Integrator");
        }
        return deployer;
    }

    /**
     * Roll back a failed deployment: remove whatever the deployer registered for the file, e.g. a faulty service
     * entry.
     */
    private void rollback(Deployer deployer, File dbsFile) {
        try {
            deployer.undeploy(dbsFile.getAbsolutePath());
        } catch (Exception e) {
            log.error("Error while undeploying data service file " + dbsFile.getAbsolutePath(), e);
        }
    }
}
