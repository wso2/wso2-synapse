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

package org.apache.synapse.unittest.testcase.data.classes;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Mocked operations and resources of a data service deployed as a unit test supportive artifact.
 * A mocked data service is mocked as a whole: operations and resources which are not mocked fail with a
 * "not mocked" error, and the real datasource is not used.
 */
public class MockDataService {

    private final String serviceName;

    /** operation name, resource request name, or resource method and path -> mocked operation or resource. */
    private final Map<String, Operation> operations = new LinkedHashMap<>();

    public MockDataService(String serviceName) {
        this.serviceName = serviceName;
    }

    /**
     * Get the data service name.
     *
     * @return data service name
     */
    public String getServiceName() {
        return serviceName;
    }

    /**
     * Get the mocked operation with the given name, creating it if it does not exist.
     *
     * @param operationName operation name in the data service
     * @return mocked operation
     */
    public Operation getOrCreateOperation(String operationName) {
        return operations.computeIfAbsent(operationName, name -> new Operation(name, null, null));
    }

    /**
     * Get the mocked resource with the given method and path, creating it if it does not exist.
     *
     * @param method HTTP method of the resource
     * @param path   path of the resource, as in the data service. Leading and trailing '/' are ignored
     * @return mocked resource
     */
    public Operation getOrCreateResource(String method, String path) {
        String upperCaseMethod = method.toUpperCase(Locale.ROOT);
        String normalizedPath = normalizeResourcePath(path);
        return operations.computeIfAbsent(upperCaseMethod + " " + normalizedPath,
                key -> new Operation(null, upperCaseMethod, normalizedPath));
    }

    /**
     * Normalize a resource path for comparison.
     *
     * @param path resource path
     * @return the path without surrounding white spaces and leading or trailing '/'
     */
    public static String normalizeResourcePath(String path) {
        String normalized = path.trim();
        while (normalized.startsWith("/")) {
            normalized = normalized.substring(1);
        }
        while (normalized.endsWith("/")) {
            normalized = normalized.substring(0, normalized.length() - 1);
        }
        return normalized;
    }

    /**
     * Get mocked operations and resources.
     *
     * @return key -> mocked operation or resource
     */
    public Map<String, Operation> getOperations() {
        return Collections.unmodifiableMap(operations);
    }

    /**
     * A mocked operation or resource. A call is answered by the case whose params exactly match the params of the
     * call (same names and values). When no case matches, the catch-all case is used, if available.
     * <p>
     * An operation, or a resource referred to by its request name, has a name. A resource referred to by its method
     * and path has those instead.
     */
    public static class Operation {

        private final String name;
        private final String method;
        private final String path;
        private final List<Case> cases = new ArrayList<>();
        private Case catchAll;

        Operation(String name, String method, String path) {
            this.name = name;
            this.method = method;
            this.path = path;
        }

        /**
         * @return operation name or resource request name, or null for a resource given by method and path
         */
        public String getName() {
            return name;
        }

        /**
         * @return HTTP method in upper case, or null if this is not a resource given by method and path
         */
        public String getMethod() {
            return method;
        }

        /**
         * @return normalized resource path, or null if this is not a resource given by method and path
         */
        public String getPath() {
            return path;
        }

        /**
         * @return true if this is a resource given by method and path
         */
        public boolean isResource() {
            return method != null;
        }

        /**
         * @return description used in messages, e.g. "operation getStudents" or "resource GET students/{id}"
         */
        public String getLabel() {
            return isResource() ? "resource " + method + " " + path : "operation " + name;
        }

        /**
         * Cases matched against the params of the call.
         *
         * @return cases with params, in the order they were defined
         */
        public List<Case> getCases() {
            return Collections.unmodifiableList(cases);
        }

        /**
         * Case used when no other case matches.
         *
         * @return catch-all case, or null when calls not matching any case should fail
         */
        public Case getCatchAll() {
            return catchAll;
        }

        /**
         * Add a case. A case without params is the catch-all case.
         *
         * @param mockCase case to add
         * @throws IllegalArgumentException if the case duplicates an existing case
         */
        public void addCase(Case mockCase) {
            if (mockCase.getParams() == null) {
                if (catchAll != null) {
                    throw new IllegalArgumentException(capitalizedLabel() + " has more than one mock without a "
                            + "request. Only one catch-all mock is allowed per operation or resource");
                }
                catchAll = mockCase;
                return;
            }
            for (Case existing : cases) {
                if (existing.getParams().equals(mockCase.getParams())
                        && existing.arrayItems.equals(mockCase.arrayItems)) {
                    throw new IllegalArgumentException(capitalizedLabel() + " is mocked more than once for params "
                            + mockCase.getParams());
                }
            }
            cases.add(mockCase);
        }

        private String capitalizedLabel() {
            String label = getLabel();
            return Character.toUpperCase(label.charAt(0)) + label.substring(1);
        }
    }

    /**
     * A mocked response of an operation for a given set of params.
     */
    public static class Case {

        private final Map<String, String> params;
        private final Map<String, List<String>> arrayItems;
        private final String payload;
        private final String error;

        /**
         * @param params  operation param name -> value the call must have. Null for the catch-all case
         * @param payload mocked response XML, or null
         * @param error   mocked error message, or null. Payload and error cannot be given together
         */
        public Case(Map<String, String> params, String payload, String error) {
            this(params, null, payload, error);
        }

        /**
         * @param params     operation param name -> value the call must have. Null for the catch-all case
         * @param arrayItems param name -> the items an array param must have, for the params of {@code params} whose
         *                   items are given one by one, so that an item can contain ','. Null if there are none
         * @param payload    mocked response XML, or null
         * @param error      mocked error message, or null. Payload and error cannot be given together
         */
        public Case(Map<String, String> params, Map<String, List<String>> arrayItems, String payload, String error) {
            if (payload != null && error != null) {
                throw new IllegalArgumentException("A mocked response cannot have both a payload and an error");
            }
            this.params = params != null ? Collections.unmodifiableMap(new LinkedHashMap<>(params)) : null;
            Map<String, List<String>> items = new LinkedHashMap<>();
            if (arrayItems != null) {
                for (Map.Entry<String, List<String>> entry : arrayItems.entrySet()) {
                    if (this.params == null || !this.params.containsKey(entry.getKey())) {
                        throw new IllegalArgumentException("Array items are given for param " + entry.getKey()
                                + " which is not a param of the mock");
                    }
                    items.put(entry.getKey(), Collections.unmodifiableList(new ArrayList<>(entry.getValue())));
                }
            }
            this.arrayItems = Collections.unmodifiableMap(items);
            this.payload = payload;
            this.error = error;
        }

        /**
         * @param param param name
         * @return the items of an array param given one by one, or null if the param is not given that way
         */
        public List<String> getArrayItems(String param) {
            return arrayItems.get(param);
        }

        /**
         * @return operation param name -> expected value, or null for the catch-all case
         */
        public Map<String, String> getParams() {
            return params;
        }

        /**
         * @return mocked response XML, or null
         */
        public String getPayload() {
            return payload;
        }

        /**
         * @return mocked error message, or null
         */
        public String getError() {
            return error;
        }

        /**
         * @return true if the operation fails with the mocked error
         */
        public boolean isError() {
            return error != null;
        }

        /**
         * @return true if the operation succeeds without a result
         */
        public boolean isEmpty() {
            return payload == null && error == null;
        }
    }
}
