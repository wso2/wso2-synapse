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

import org.apache.commons.logging.Log;
import org.apache.commons.logging.LogFactory;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Registry of {@link UnitTestArtifactDeployer}s keyed by unit test artifact type.
 * The runtime hosting synapse (e.g. the Micro Integrator) registers deployers for artifact types that
 * synapse cannot deploy on its own.
 */
public final class UnitTestArtifactDeployerRegistry {

    private static final Log log = LogFactory.getLog(UnitTestArtifactDeployerRegistry.class);

    private static final Map<String, UnitTestArtifactDeployer> DEPLOYERS = new ConcurrentHashMap<>();

    static {
        // built-in default, can be replaced by the runtime
        DEPLOYERS.put(Constants.TYPE_DATASOURCE, new DataSourceArtifactDeployer());
    }

    private UnitTestArtifactDeployerRegistry() {
    }

    /**
     * Register a deployer for the given artifact type. Replaces any deployer already registered for the type.
     *
     * @param artifactType local name of the artifact root element in the unit test descriptor
     * @param deployer     deployer for the artifact type
     */
    public static void register(String artifactType, UnitTestArtifactDeployer deployer) {
        if (artifactType == null || deployer == null) {
            throw new IllegalArgumentException("Artifact type and deployer are required");
        }
        DEPLOYERS.put(artifactType, deployer);
        log.info("Registered unit test artifact deployer for type: " + artifactType);
    }

    /**
     * Remove the deployer registered for the given artifact type.
     *
     * @param artifactType artifact type
     */
    public static void unregister(String artifactType) {
        if (artifactType != null) {
            DEPLOYERS.remove(artifactType);
        }
    }

    /**
     * Get the deployer registered for the given artifact type.
     *
     * @param artifactType artifact type
     * @return the deployer, or null if none is registered
     */
    public static UnitTestArtifactDeployer getDeployer(String artifactType) {
        return artifactType == null ? null : DEPLOYERS.get(artifactType);
    }
}
