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
import org.apache.commons.logging.Log;
import org.apache.commons.logging.LogFactory;

import java.lang.reflect.Array;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Hashtable;
import java.util.Iterator;
import java.util.List;
import javax.naming.Context;
import javax.naming.InitialContext;
import javax.naming.NameNotFoundException;
import javax.naming.NamingException;
import javax.xml.namespace.QName;

/**
 * Default deployer for datasource (&lt;datasource&gt;) supportive artifacts.
 * <p>
 * Datasources are managed by the Micro Integrator's datasource repository, which synapse does not depend on at
 * compile time. The repository is therefore accessed reflectively (synapse-core is an OSGi bundle with
 * DynamicImport-Package, so the exported MI datasource packages are visible at runtime). The artifact is parsed the
 * same way the MI CApp datasource deployer parses datasource artifacts.
 * <p>
 * The runtime can replace this deployer by registering its own one in {@link UnitTestArtifactDeployerRegistry}.
 */
class DataSourceArtifactDeployer implements UnitTestArtifactDeployer {

    private static final Log log = LogFactory.getLog(DataSourceArtifactDeployer.class);

    private static final String NDATASOURCE_PACKAGE = "org.wso2.micro.integrator.ndatasource.core.";
    private static final String DATA_SOURCE_MANAGER = NDATASOURCE_PACKAGE + "DataSourceManager";
    private static final String DATA_SOURCE_META_INFO = NDATASOURCE_PACKAGE + "DataSourceMetaInfo";
    private static final String DATA_SOURCE_DEFINITION = DATA_SOURCE_META_INFO + "$DataSourceDefinition";
    private static final String JNDI_CONFIG = NDATASOURCE_PACKAGE + "JNDIConfig";
    private static final String JNDI_ENV_ENTRY = JNDI_CONFIG + "$EnvEntry";
    private static final String DATA_SOURCE_UTILS = NDATASOURCE_PACKAGE + "utils.DataSourceUtils";

    private static final String ELEMENT_NAME = "name";
    private static final String ELEMENT_DESCRIPTION = "description";
    private static final String ELEMENT_JNDI_CONFIG = "jndiConfig";
    private static final String ELEMENT_DEFINITION = "definition";
    private static final String ELEMENT_ENVIRONMENT = "environment";
    private static final String ELEMENT_PROPERTY = "property";
    private static final QName ATTR_TYPE = new QName("type");
    private static final QName ATTR_NAME = new QName("name");
    private static final QName ATTR_ENCRYPTED = new QName("encrypted");
    private static final QName ATTR_USE_DATA_SOURCE_FACTORY = new QName("useDataSourceFactory");

    @Override
    public String deploy(OMElement artifact, String artifactName) throws Exception {
        OMElement dataSourceElement = artifact.cloneOMElement();
        // resolve secure vault aliases (e.g. passwords) as done for CApp deployed datasources
        try {
            invokeStatic(DATA_SOURCE_UTILS, "secureResolveOMElement", new Class[]{OMElement.class},
                    dataSourceElement);
        } catch (NoSuchMethodException e) {
            log.debug("Secure vault resolution is not supported for datasources in this runtime");
        }

        Object metaInfo = buildMetaInfo(dataSourceElement);
        String name = (String) invoke(metaInfo, "getName");
        if (name == null || name.trim().isEmpty()) {
            throw new IllegalArgumentException("Datasource artifact does not have a <name> element");
        }

        Object repository = getRepository();
        if (invoke(repository, "getDataSource", new Class[]{String.class}, name) != null) {
            throw new IllegalStateException("A datasource named '" + name + "' already exists in the server");
        }
        // the repository binds the JNDI name with rebind and unbinds it on undeploy. A name bound by the server
        // would be replaced and then removed, so the datasource is deployed only if the name is free
        checkJndiNameIsFree(metaInfo, name);
        invoke(repository, "addDataSource", new Class[]{metaInfo.getClass()}, metaInfo);
        log.info("Datasource " + name + " deployed for unit testing");
        return name;
    }

    @Override
    public void undeploy(String deployedName) throws Exception {
        Object repository = getRepository();
        if (invoke(repository, "getDataSource", new Class[]{String.class}, deployedName) != null) {
            invoke(repository, "deleteDataSource", new Class[]{String.class}, deployedName);
            log.info("Datasource " + deployedName + " undeployed");
        }
    }

    /**
     * Fail if the JNDI name of the datasource is already bound, e.g. by a datasource of the server. The name is
     * looked up in the same context the repository binds it in.
     */
    private void checkJndiNameIsFree(Object metaInfo, String dataSourceName) throws Exception {
        Object jndiConfig = invoke(metaInfo, "getJndiConfig");
        if (jndiConfig == null) {
            return;
        }
        String jndiName = (String) invoke(jndiConfig, "getName");
        if (jndiName == null || jndiName.trim().isEmpty()) {
            return;
        }
        Hashtable<?, ?> environment = (Hashtable<?, ?>) invoke(jndiConfig, "extractHashtableEnv");
        Context context = null;
        try {
            context = new InitialContext(environment);
            context.lookup(jndiName);
        } catch (NameNotFoundException e) {
            // the name is free
            return;
        } catch (NamingException e) {
            // the repository binds the name in the same context, and reports it if it cannot
            log.debug("Could not look up JNDI name " + jndiName + " of datasource " + dataSourceName, e);
            return;
        } finally {
            if (context != null) {
                try {
                    context.close();
                } catch (NamingException e) {
                    log.debug("Error while closing the JNDI context", e);
                }
            }
        }
        throw new IllegalStateException("The JNDI name '" + jndiName + "' of datasource '" + dataSourceName
                + "' is already bound in the server. Use a JNDI name which only the test uses");
    }

    private Object getRepository() throws Exception {
        Object manager = invokeStatic(DATA_SOURCE_MANAGER, "getInstance", new Class[0]);
        return invoke(manager, "getDataSourceRepository");
    }

    private Object buildMetaInfo(OMElement dataSourceElement) throws Exception {
        Object metaInfo = newInstance(DATA_SOURCE_META_INFO);
        Iterator<?> children = dataSourceElement.getChildElements();
        while (children.hasNext()) {
            OMElement child = (OMElement) children.next();
            String localName = child.getLocalName();
            if (ELEMENT_NAME.equals(localName)) {
                invoke(metaInfo, "setName", new Class[]{String.class}, child.getText().trim());
            } else if (ELEMENT_DESCRIPTION.equals(localName)) {
                invoke(metaInfo, "setDescription", new Class[]{String.class}, child.getText());
            } else if (ELEMENT_JNDI_CONFIG.equals(localName)) {
                Object jndiConfig = buildJndiConfig(child);
                invoke(metaInfo, "setJndiConfig", new Class[]{jndiConfig.getClass()}, jndiConfig);
            } else if (ELEMENT_DEFINITION.equals(localName)) {
                Object definition = buildDefinition(child);
                invoke(metaInfo, "setDefinition", new Class[]{definition.getClass()}, definition);
            }
        }
        // marks the datasource as non persistable, same as CApp deployed datasources
        try {
            invoke(metaInfo, "setCarbonApplicationDeployed", new Class[]{boolean.class}, true);
        } catch (NoSuchMethodException e) {
            log.debug("Datasource meta info does not support the carbon application deployed flag");
        }
        return metaInfo;
    }

    private Object buildDefinition(OMElement definitionElement) throws Exception {
        Object definition = newInstance(DATA_SOURCE_DEFINITION);
        String type = definitionElement.getAttributeValue(ATTR_TYPE);
        if (type != null) {
            invoke(definition, "setType", new Class[]{String.class}, type);
        }
        OMElement configuration = definitionElement.getFirstElement();
        if (configuration != null) {
            Object domElement = invokeStatic(DATA_SOURCE_UTILS, "stringToElement", new Class[]{String.class},
                    configuration.toString());
            invoke(definition, "setDsXMLConfiguration", new Class[]{Object.class}, domElement);
        }
        return definition;
    }

    private Object buildJndiConfig(OMElement jndiElement) throws Exception {
        Object jndiConfig = newInstance(JNDI_CONFIG);
        String useDataSourceFactory = jndiElement.getAttributeValue(ATTR_USE_DATA_SOURCE_FACTORY);
        if (useDataSourceFactory != null) {
            invoke(jndiConfig, "setUseDataSourceFactory", new Class[]{boolean.class},
                    Boolean.parseBoolean(useDataSourceFactory));
        }
        Class<?> envEntryClass = loadClass(JNDI_ENV_ENTRY);
        List<Object> envEntries = new ArrayList<>();
        Iterator<?> children = jndiElement.getChildElements();
        while (children.hasNext()) {
            OMElement child = (OMElement) children.next();
            if (ELEMENT_NAME.equals(child.getLocalName())) {
                invoke(jndiConfig, "setName", new Class[]{String.class}, child.getText());
            } else if (ELEMENT_ENVIRONMENT.equals(child.getLocalName())) {
                Iterator<?> properties = child.getChildElements();
                while (properties.hasNext()) {
                    OMElement property = (OMElement) properties.next();
                    if (ELEMENT_PROPERTY.equals(property.getLocalName())) {
                        envEntries.add(buildEnvEntry(envEntryClass, property));
                    }
                }
            }
        }
        if (!envEntries.isEmpty()) {
            Object entries = Array.newInstance(envEntryClass, envEntries.size());
            for (int i = 0; i < envEntries.size(); i++) {
                Array.set(entries, i, envEntries.get(i));
            }
            invoke(jndiConfig, "setEnvironment", new Class[]{entries.getClass()}, entries);
        }
        return jndiConfig;
    }

    private Object buildEnvEntry(Class<?> envEntryClass, OMElement property) throws Exception {
        Object envEntry = envEntryClass.getConstructor().newInstance();
        String name = property.getAttributeValue(ATTR_NAME);
        if (name != null) {
            invoke(envEntry, "setName", new Class[]{String.class}, name);
        }
        String encrypted = property.getAttributeValue(ATTR_ENCRYPTED);
        if (encrypted != null) {
            invoke(envEntry, "setEncrypted", new Class[]{boolean.class}, Boolean.parseBoolean(encrypted));
        }
        invoke(envEntry, "setValue", new Class[]{String.class}, property.getText());
        return envEntry;
    }

    private static Class<?> loadClass(String className) throws ClassNotFoundException {
        try {
            return Class.forName(className, true, DataSourceArtifactDeployer.class.getClassLoader());
        } catch (ClassNotFoundException e) {
            ClassLoader contextClassLoader = Thread.currentThread().getContextClassLoader();
            if (contextClassLoader == null) {
                throw notAvailable(e);
            }
            try {
                return Class.forName(className, true, contextClassLoader);
            } catch (ClassNotFoundException e2) {
                throw notAvailable(e2);
            }
        }
    }

    private static ClassNotFoundException notAvailable(ClassNotFoundException cause) {
        return new ClassNotFoundException("Datasource support is not available in the runtime. Datasource "
                + "artifacts can only be deployed when unit tests run on the Micro Integrator", cause);
    }

    private static Object newInstance(String className) throws Exception {
        return loadClass(className).getConstructor().newInstance();
    }

    private static Object invoke(Object target, String methodName) throws Exception {
        return invoke(target, methodName, new Class[0]);
    }

    private static Object invoke(Object target, String methodName, Class<?>[] parameterTypes, Object... args)
            throws Exception {
        Method method = target.getClass().getMethod(methodName, parameterTypes);
        return unwrap(method, target, args);
    }

    private static Object invokeStatic(String className, String methodName, Class<?>[] parameterTypes,
                                       Object... args) throws Exception {
        Method method = loadClass(className).getMethod(methodName, parameterTypes);
        return unwrap(method, null, args);
    }

    private static Object unwrap(Method method, Object target, Object[] args) throws Exception {
        try {
            return method.invoke(target, args);
        } catch (InvocationTargetException e) {
            Throwable cause = e.getCause();
            if (cause instanceof Exception) {
                throw (Exception) cause;
            }
            throw e;
        }
    }
}
