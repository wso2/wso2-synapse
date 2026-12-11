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
 * Deployer for datasource (&lt;datasource&gt;) supportive artifacts.
 * <p>
 * Datasources are managed by the Micro Integrator's datasource repository, which synapse does not depend on at
 * compile time. The repository is therefore accessed reflectively (synapse-core is an OSGi bundle with
 * DynamicImport-Package, so the exported MI datasource packages are visible at runtime). The artifact is parsed the
 * same way the MI CApp datasource deployer parses datasource artifacts.
 */
class DataSourceArtifactDeployer {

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

    /** Status mode of a datasource which the repository could not create or bind (DataSourceStatusModes.ERROR). */
    private static final String STATUS_ERROR = "ERROR";

    /** Class of the connection pool the repository creates for an RDBMS datasource. */
    private static final String TOMCAT_POOL_DATASOURCE = "org.apache.tomcat.jdbc.pool.DataSource";

    /**
     * Deploy a datasource. A datasource or JNDI name which already exists in the server is rejected.
     *
     * @param artifact datasource configuration (root element of the datasource artifact)
     * @return name of the deployed datasource
     * @throws Exception if the datasource could not be deployed
     */
    String deploy(OMElement artifact) throws Exception {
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

        // a duplicate is rejected, as synapse rejects a duplicate API or endpoint, so that a datasource of the server
        // is not replaced and then removed on undeploy. The repository itself would replace it
        Object repository = getRepository();
        if (invoke(repository, "getDataSource", new Class[]{String.class}, name) != null) {
            throw new IllegalStateException("A datasource named '" + name + "' already exists in the server");
        }
        // the repository binds the JNDI name with rebind and unbinds it on undeploy, which would do the same to a
        // name the server bound
        checkJndiNameIsFree(metaInfo, name);
        try {
            invoke(repository, "addDataSource", new Class[]{metaInfo.getClass()}, metaInfo);
        } catch (Exception e) {
            // the repository may have registered and bound the datasource before failing. The name was free, so it
            // is the test's own
            removeAfterFailure(repository, name);
            throw e;
        }
        // the repository keeps a datasource it could not create or bind with an error status, and does not report it
        Object status = invoke(invoke(repository, "getDataSource", new Class[]{String.class}, name), "getDSStatus");
        if (STATUS_ERROR.equals(invoke(status, "getMode"))) {
            Object details = invoke(status, "getDetails");
            removeAfterFailure(repository, name);
            throw new IllegalStateException("Datasource '" + name + "' could not be created: "
                    + (details != null ? details : "the datasource repository gave no reason"));
        }
        log.info("Datasource " + name + " deployed for unit testing");
        return name;
    }

    /**
     * Undeploy a datasource deployed by {@link #deploy(OMElement)}, and close its connection pool.
     *
     * @param deployedName name of the datasource
     * @throws Exception if the datasource could not be removed
     */
    void undeploy(String deployedName) throws Exception {
        if (remove(getRepository(), deployedName)) {
            log.info("Datasource " + deployedName + " undeployed");
        }
    }

    /**
     * Remove a datasource of the test which failed to deploy. A failure is logged, so that the deployment fails with
     * its own reason.
     */
    private static void removeAfterFailure(Object repository, String name) {
        try {
            remove(repository, name);
        } catch (Exception e) {
            log.error("Error while removing datasource " + name + " which failed to deploy", e);
        }
    }

    /**
     * Remove a datasource of the test from the repository, which unbinds its JNDI name, and close its connection
     * pool, which the repository does not close. The data services of the suite are undeployed by then.
     *
     * @return false if the repository does not have the datasource
     */
    private static boolean remove(Object repository, String name) throws Exception {
        Object dataSource = invoke(repository, "getDataSource", new Class[]{String.class}, name);
        if (dataSource == null) {
            return false;
        }
        Object dataSourceObject = invoke(dataSource, "getDSObject");
        invoke(repository, "deleteDataSource", new Class[]{String.class}, name);
        closePool(dataSourceObject, name);
        return true;
    }

    /**
     * Close the connection pool of a datasource the test owned and the repository no longer holds. Only the Tomcat
     * JDBC pool of the RDBMS type is closed, with close(true), which closes the busy connections too: the object of
     * another datasource type may be shared. Failures are logged, as the datasource is already undeployed.
     */
    private static void closePool(Object dataSourceObject, String name) {
        if (dataSourceObject == null || !TOMCAT_POOL_DATASOURCE.equals(dataSourceObject.getClass().getName())) {
            return;
        }
        try {
            dataSourceObject.getClass().getMethod("close", boolean.class).invoke(dataSourceObject, true);
            log.debug("Connection pool of datasource " + name + " closed");
        } catch (Exception e) {
            log.warn("Error while closing the connection pool of datasource " + name, unwrapQuietly(e));
        }
    }

    private static Throwable unwrapQuietly(Exception e) {
        return e instanceof InvocationTargetException && e.getCause() != null ? e.getCause() : e;
    }

    /**
     * Fail if the JNDI name of the datasource is already bound, e.g. by a datasource of the server, or if the lookup
     * cannot tell whether it is. The name is looked up in the same context the repository binds it in.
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
            // e.g. the name is bound to an object which cannot be created, or the naming provider is not available
            // and may be again when the repository binds the name: only a name which is not found is free
            throw new IllegalStateException("Could not verify that the JNDI name '" + jndiName + "' of datasource '"
                    + dataSourceName + "' is not bound in the server: " + e, e);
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

    private static Object getRepository() throws Exception {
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
            if (cause instanceof Error) {
                throw (Error) cause;
            }
            throw e;
        }
    }
}
