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

/**
 * Extension point for deploying unit test supportive artifacts whose deployers live outside synapse
 * (e.g. datasources, which are handled by the Micro Integrator).
 * <p>
 * Implementations are registered in {@link UnitTestArtifactDeployerRegistry} against the artifact type, which is
 * the local name of the artifact's root element in the unit test descriptor (e.g. {@code datasource}).
 */
public interface UnitTestArtifactDeployer {

    /**
     * Deploy the given artifact.
     *
     * @param artifact     artifact configuration as received in the unit test descriptor
     * @param artifactName name of the artifact as read from the descriptor
     * @return the name/key the artifact was deployed with. This is passed back to {@link #undeploy(String)}
     * @throws Exception if the artifact could not be deployed
     */
    String deploy(OMElement artifact, String artifactName) throws Exception;

    /**
     * Undeploy an artifact previously deployed through {@link #deploy(OMElement, String)}.
     *
     * @param deployedName name/key returned from {@link #deploy(OMElement, String)}
     * @throws Exception if the artifact could not be undeployed
     */
    void undeploy(String deployedName) throws Exception;
}
