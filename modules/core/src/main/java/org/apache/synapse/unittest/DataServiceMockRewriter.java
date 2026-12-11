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

import org.apache.axiom.om.OMAbstractFactory;
import org.apache.axiom.om.OMAttribute;
import org.apache.axiom.om.OMComment;
import org.apache.axiom.om.OMContainer;
import org.apache.axiom.om.OMElement;
import org.apache.axiom.om.OMFactory;
import org.apache.axiom.om.OMNamespace;
import org.apache.axiom.om.OMNode;
import org.apache.axiom.om.OMProcessingInstruction;
import org.apache.axiom.om.OMText;
import org.apache.axiom.om.util.AXIOMUtil;
import org.apache.commons.logging.Log;
import org.apache.commons.logging.LogFactory;
import org.apache.synapse.unittest.testcase.data.classes.MockDataService;

import java.io.IOException;
import java.io.StringWriter;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import javax.xml.namespace.QName;
import javax.xml.stream.XMLStreamException;

/**
 * Rewrites a data service configuration (.dbs) so that it returns the mocked results without accessing a database.
 * <p>
 * A mocked data service is mocked as a whole, so that it can be deployed without a datasource: every operation and
 * every resource is pointed to a new query which runs on the Echo custom query datasource shipped with the data
 * services engine, and the real configurations, queries and event triggers are removed.
 * <ul>
 * <li>An operation or resource mocked only with an empty catch-all response gets a query without a result, so it
 * behaves like a request without a result (request status SUCCESSFUL when returnRequestStatus="true").</li>
 * <li>Otherwise the query has a result with an XSLT, which outputs the mocked payload, raises the mocked error or
 * outputs the request status. When it is mocked for specific params, the result outputs the values of the params
 * of the call (query-param output elements) and the XSLT selects the mock whose params exactly match them, falling
 * back to the catch-all mock, or failing when there is none.</li>
 * <li>An operation or resource which is not mocked fails with a "not mocked" data service fault.</li>
 * </ul>
 * Resources are rewritten the same way as operations, so the mocks apply to every way of invoking them: the data
 * service call mediator, SOAP and REST.
 * <p>
 * The generated XSLTs are not written to the file system. Each one is returned as a governance registry entry, which
 * the caller adds to the unit test mock registry, and the result refers to it by its registry key.
 * <p>
 * The param values are output by the result itself rather than substituted into the Echo expression, because the
 * Echo datasource substitutes them with String.replaceAll, which treats '$' and '\' in a value as replacement syntax.
 * An array param is output one element per item, and its items are compared one by one with the mocked items.
 * The params of requests mocked for specific params are renamed to collision free names in the mock query (the
 * names of the output elements), and the request is wired to them with explicit with-params.
 * <p>
 * The engine lets a call leave out an optional param only for an SQL UPDATE query. The mock query is not an SQL query,
 * so such params get a unique marker as their default value, and the XSLT reads the marker as a param which is not part
 * of the call. Their validators are not applied, as the engine would validate the marker.
 */
final class DataServiceMockRewriter {

    private static final Log log = LogFactory.getLog(DataServiceMockRewriter.class);

    static final String MOCK_CONFIG_ID = "__unittest_mock";
    static final String MOCK_QUERY_PREFIX = "__mock_";
    private static final String ECHO_DATA_SOURCE_CLASS =
            "org.wso2.micro.integrator.dataservices.core.datasource.EchoDataSource";
    // EchoDataSource expression format is 'columns;row1;row2...'. The constant column guarantees one row
    private static final String MOCK_COLUMN = "__mock";
    private static final String MOCK_PARAM_PREFIX = "__p";
    private static final String MOCK_PARAM_SUFFIX = "__";
    // registry entries holding the generated XSLTs: gov:/synapse-unittest/dataservices/<token>/<service>/__mock_<op>.xsl.
    // The token is unique per rewrite, so a registry resource of the suite is never replaced by a generated XSLT
    private static final String XSLT_REGISTRY_PREFIX = "gov:/synapse-unittest/dataservices/";
    private static final String XSLT_EXTENSION = ".xsl";
    private static final String RESULT_ELEMENT = "MockResponse";
    private static final String RESULT_ROW = "MockRow";
    // the data services engine names the result of a request without rows like this
    private static final String EMPTY_RESULT = "result";

    private static final String XSL_NAMESPACE = "http://www.w3.org/1999/XSL/Transform";
    private static final String MOCK_ERROR_NAMESPACE = "urn:synapse-unittest";
    private static final String DATA_SERVICE_NAMESPACE = "http://ws.wso2.org/dataservice";
    private static final String REQUEST_STATUS = "REQUEST_STATUS";
    private static final String REQUEST_STATUS_SUCCESSFUL = "SUCCESSFUL";
    private static final String ABSENT = "<absent>";

    private static final String CONFIG = "config";
    private static final String PROPERTY = "property";
    private static final String QUERY = "query";
    private static final String OPERATION = "operation";
    private static final String RESOURCE = "resource";
    private static final String EVENT_TRIGGER = "event-trigger";
    private static final String CALL_QUERY = "call-query";
    private static final String WITH_PARAM = "with-param";
    private static final String PARAM = "param";
    private static final String EXPRESSION = "expression";
    private static final String RESULT = "result";
    private static final String ELEMENT = "element";

    private static final QName ID_ATTR = new QName("id");
    private static final QName NAME_ATTR = new QName("name");
    private static final QName METHOD_ATTR = new QName("method");
    private static final QName PATH_ATTR = new QName("path");
    private static final QName HREF_ATTR = new QName("href");
    private static final QName USE_CONFIG_ATTR = new QName("useConfig");
    private static final QName TYPE_ATTR = new QName("type");
    private static final QName QUERY_PARAM_ATTR = new QName("query-param");
    private static final QName COLUMN_ATTR = new QName("column");
    private static final QName ORDINAL_ATTR = new QName("ordinal");
    private static final QName PARAM_TYPE_ATTR = new QName("paramType");
    private static final String ARRAY_PARAM_TYPE = "ARRAY";
    private static final QName ENABLE_BATCH_ATTR = new QName("enableBatchRequests");
    private static final QName RETURN_REQUEST_STATUS_ATTR = new QName("returnRequestStatus");
    private static final QName RETURN_GENERATED_KEYS_ATTR = new QName("returnGeneratedKeys");
    private static final QName OPTIONAL_ATTR = new QName("optional");
    private static final QName DEFAULT_VALUE_ATTR = new QName("defaultValue");
    private static final QName DIALECT_ATTR = new QName("dialect");
    private static final String SQL = "sql";
    private static final String SQL_UPDATE = "UPDATE";
    // validators of a param: validateLength, validatePattern, validateLongRange, validateCustom ...
    private static final String VALIDATOR_PREFIX = "validate";
    private static final String BATCH_REQUEST_SUFFIX = "_batch_req";

    private final OMElement data;
    private final MockDataService mock;
    private final Map<String, String> xslts;
    private final OMFactory factory = OMAbstractFactory.getOMFactory();
    private final OMNamespace namespace;
    private final OMNamespace xsl;
    private final String registryToken = UUID.randomUUID().toString();
    // default value marking an optional param which is not part of the call, see markOmittableParam
    private final String absentMarker = "__unittest_absent_" + UUID.randomUUID();

    private DataServiceMockRewriter(OMElement data, MockDataService mock, Map<String, String> xslts) {
        this.data = data;
        this.mock = mock;
        this.xslts = xslts;
        this.namespace = data.getNamespace();
        this.xsl = factory.createOMNamespace(XSL_NAMESPACE, "xsl");
    }

    /**
     * Apply the mocks to a copy of the given data service configuration.
     *
     * @param dbs     data service configuration
     * @param mock    mocked operations and resources of the data service
     * @param xslts   receives the generated XSLTs as registry key (gov:...) -> stylesheet. The entries must be
     *                available in the registry when the data service is deployed
     * @return the rewritten data service configuration
     * @throws IOException if the mocks cannot be applied
     */
    static OMElement rewrite(OMElement dbs, MockDataService mock, Map<String, String> xslts) throws IOException {
        DataServiceMockRewriter rewriter = new DataServiceMockRewriter(dbs.cloneOMElement(), mock, xslts);
        rewriter.apply();
        return rewriter.data;
    }

    /**
     * An operation or a resource of the data service, i.e. something callable that calls a query.
     */
    private static final class Callable {

        private final OMElement element;
        // request name used by the data services engine. For a resource: _<method><path with / as _>, lowercased
        private final String requestName;
        // e.g. "operation getStudents" or "resource GET students/{id}"
        private final String label;
        private final String method;
        private final String path;

        private Callable(OMElement element, String requestName, String label, String method, String path) {
            this.element = element;
            this.requestName = requestName;
            this.label = label;
            this.method = method;
            this.path = path;
        }
    }

    private void apply() throws IOException {
        Map<String, OMElement> queries = childrenById(QUERY, ID_ATTR);
        if (childrenById(CONFIG, ID_ATTR).containsKey(MOCK_CONFIG_ID)) {
            throw new IOException("Config id " + MOCK_CONFIG_ID + " is reserved for unit test mocks");
        }
        List<Callable> callables = callables();
        Map<Callable, MockDataService.Operation> mocked = assignMocks(callables);

        Set<String> usedQueryIds = new HashSet<>(queries.keySet());
        Set<String> requestNames = new HashSet<>();
        for (Callable callable : callables) {
            requestNames.add(callable.requestName);
        }
        for (Callable callable : callables) {
            OMElement callQuery = callable.element.getFirstChildWithName(qName(CALL_QUERY));
            if (callQuery == null) {
                // nothing is executed for a request without a query
                continue;
            }
            String queryId = callQuery.getAttributeValue(HREF_ATTR);
            OMElement query = queryId != null ? queries.get(queryId) : null;
            if (query == null) {
                throw new IOException("Cannot find the query called by " + callable.label + " of data service '"
                        + mock.getServiceName() + "'");
            }
            String mockQueryId = uniqueId(MOCK_QUERY_PREFIX + callable.requestName, usedQueryIds);
            // read before the mock wires the params of the request with with-params of its own
            boolean declaresWithParams = !children(callQuery, WITH_PARAM).isEmpty();
            MockDataService.Operation mockedOperation = mocked.get(callable);
            OMElement mockQuery;
            if (mockedOperation == null) {
                mockQuery = createCatchAllMockQuery(mockQueryId, query, callable, new MockDataService.Case(null, null,
                        capitalize(callable.label) + " of data service " + mock.getServiceName()
                                + " is not mocked"));
            } else {
                mockQuery = mockedOperation.getCases().isEmpty()
                        ? createCatchAllMockQuery(mockQueryId, query, callable, mockedOperation.getCatchAll())
                        : createMatchingMockQuery(mockQueryId, query, callQuery, callable, mockedOperation);
                log.info(capitalize(callable.label) + " of data service " + mock.getServiceName() + " is mocked");
            }
            query.insertSiblingAfter(mockQuery);
            callQuery.addAttribute(HREF_ATTR.getLocalPart(), mockQueryId, null);
            keepBatchRequest(callable, query, mockQuery, declaresWithParams, requestNames);
        }
        addMockConfig();
        removeRealConfigurations();
    }

    /**
     * Operations and resources of the data service, in document order.
     */
    private List<Callable> callables() throws IOException {
        List<Callable> callables = new ArrayList<>();
        for (OMElement operation : children(data, OPERATION)) {
            String name = operation.getAttributeValue(NAME_ATTR);
            if (name == null || name.trim().isEmpty()) {
                throw new IOException("Data service " + mock.getServiceName() + " has an operation without a name");
            }
            callables.add(new Callable(operation, name, "operation " + name, null, null));
        }
        for (OMElement resource : children(data, RESOURCE)) {
            String method = resource.getAttributeValue(METHOD_ATTR);
            String path = resource.getAttributeValue(PATH_ATTR);
            if (method == null || path == null) {
                continue;
            }
            callables.add(new Callable(resource, resourceRequestName(path, method),
                    "resource " + method.toUpperCase(Locale.ROOT) + " " + path, method, path));
        }
        return callables;
    }

    /**
     * Find the operation or resource of each mock. A resource can be mocked by its method and path, or by its
     * request name.
     */
    private Map<Callable, MockDataService.Operation> assignMocks(List<Callable> callables) throws IOException {
        Map<Callable, MockDataService.Operation> mocked = new HashMap<>();
        for (MockDataService.Operation mockedOperation : mock.getOperations().values()) {
            Callable target = null;
            for (Callable callable : callables) {
                boolean matches = mockedOperation.isResource()
                        ? callable.method != null && callable.method.equalsIgnoreCase(mockedOperation.getMethod())
                        && MockDataService.normalizeResourcePath(callable.path).equals(
                        MockDataService.normalizeResourcePath(mockedOperation.getPath()))
                        : callable.requestName.equals(mockedOperation.getName());
                if (matches) {
                    target = callable;
                    break;
                }
            }
            if (target == null) {
                String batchParent = batchParentName(mockedOperation, callables);
                if (batchParent != null) {
                    // batch requests are generated by the engine from their operation, with the same query and
                    // param mapping, so they cannot behave differently from it
                    throw new IOException("Batch request " + mockedOperation.getName() + " of data service "
                            + mock.getServiceName() + " cannot be mocked. Mock operation " + batchParent
                            + " instead: each row of a batch call is matched against its mocks");
                }
                throw new IOException("Mocked " + mockedOperation.getLabel() + " is not defined in data service '"
                        + mock.getServiceName() + "'");
            }
            if (mocked.put(target, mockedOperation) != null) {
                throw new IOException(capitalize(target.label) + " of data service " + mock.getServiceName()
                        + " is mocked more than once. Mock a resource either by its method and path, or by its "
                        + "request name " + target.requestName);
            }
        }
        return mocked;
    }

    /**
     * The operation whose batch request (operationName_batch_req) the given mock names, or null if it does not
     * name a batch request.
     */
    private static String batchParentName(MockDataService.Operation mockedOperation, List<Callable> callables) {
        String name = mockedOperation.getName();
        if (mockedOperation.isResource() || name == null || !name.endsWith(BATCH_REQUEST_SUFFIX)) {
            return null;
        }
        String parent = name.substring(0, name.length() - BATCH_REQUEST_SUFFIX.length());
        for (Callable callable : callables) {
            if (callable.method == null && callable.requestName.equals(parent)) {
                return parent;
            }
        }
        return null;
    }

    /**
     * Request name of a resource, generated the same way as the data services engine does.
     */
    private static String resourceRequestName(String path, String method) {
        String name = "_" + method + path.replaceAll("/", "_").replaceAll("\\{", "").replaceAll("\\}", "");
        return name.toLowerCase(Locale.ROOT);
    }

    private static String uniqueId(String id, Set<String> usedIds) {
        String unique = id;
        for (int i = 1; !usedIds.add(unique); i++) {
            unique = id + "_" + i;
        }
        return unique;
    }

    private static String capitalize(String text) {
        return text.isEmpty() ? text : Character.toUpperCase(text.charAt(0)) + text.substring(1);
    }

    /**
     * Mock query answering every call with the given response. The params of the call are not needed.
     */
    private OMElement createCatchAllMockQuery(String mockQueryId, OMElement query, Callable callable,
                                              MockDataService.Case catchAll) throws IOException {
        OMElement mockQuery = createQuery(mockQueryId, MOCK_COLUMN + ";1");
        // keep the input params so that the request's with-param mappings and input validations still apply
        boolean sqlUpdate = isSqlUpdate(query);
        for (OMElement param : inputParams(query)) {
            OMElement mockParam = param.cloneOMElement();
            if (sqlUpdate) {
                markOmittableParam(mockParam, trimmedName(param), query.getAttributeValue(ID_ATTR));
            }
            mockQuery.addChild(mockParam);
        }
        if (!catchAll.isEmpty()) {
            OMElement template = createTemplate();
            addCaseOutput(template, catchAll, "c", callable.label, returnsRequestStatus(callable));
            List<String> columns = new ArrayList<>();
            columns.add(MOCK_COLUMN);
            mockQuery.addChild(createResult(addXslt(callable.requestName, template), columns));
        }
        return mockQuery;
    }

    /**
     * Mock query for a request mocked for specific params. The result outputs the values of the params of the call
     * and its XSLT selects the matching mock.
     */
    private OMElement createMatchingMockQuery(String mockQueryId, OMElement query, OMElement callQuery,
                                              Callable callable, MockDataService.Operation mockedOperation)
            throws IOException {
        // query param name -> collision free name used in the mock query
        Map<String, String> renamedQueryParams = new LinkedHashMap<>();
        List<OMElement> queryParams = inputParams(query);
        for (OMElement param : queryParams) {
            renamedQueryParams.put(trimmedName(param),
                    MOCK_PARAM_PREFIX + renamedQueryParams.size() + MOCK_PARAM_SUFFIX);
        }

        // request param name -> mock query param name, rewiring the request to the renamed params.
        // In a with-param, 'name' is the param of the called query and 'column' or 'query-param' is the request
        // param supplying its value. As in the engine, 'column' is used when both are given
        Map<String, String> operationParams = new LinkedHashMap<>();
        List<OMElement> withParams = children(callQuery, WITH_PARAM);
        if (withParams.isEmpty()) {
            // the request params are the query params. Wire them explicitly to the renamed params
            for (Map.Entry<String, String> param : renamedQueryParams.entrySet()) {
                OMElement withParam = factory.createOMElement(WITH_PARAM, namespace);
                withParam.addAttribute(NAME_ATTR.getLocalPart(), param.getValue(), null);
                withParam.addAttribute(QUERY_PARAM_ATTR.getLocalPart(), param.getKey(), null);
                callQuery.addChild(withParam);
                operationParams.put(param.getKey(), param.getValue());
            }
        } else {
            for (OMElement withParam : withParams) {
                String name = trimmedName(withParam);
                String renamed = name != null ? renamedQueryParams.get(name) : null;
                if (renamed == null) {
                    continue;
                }
                String operationParam = trim(withParam.getAttributeValue(COLUMN_ATTR));
                if (operationParam == null) {
                    operationParam = trim(withParam.getAttributeValue(QUERY_PARAM_ATTR));
                }
                withParam.addAttribute(NAME_ATTR.getLocalPart(), renamed, null);
                operationParams.put(operationParam != null ? operationParam : name, renamed);
            }
        }

        for (MockDataService.Case mockCase : mockedOperation.getCases()) {
            for (String param : mockCase.getParams().keySet()) {
                if (!operationParams.containsKey(param)) {
                    throw new IOException("Param '" + param + "' in a mock of " + callable.label
                            + " of data service '" + mock.getServiceName() + "' is not a param of the "
                            + (callable.method != null ? "resource" : "operation") + ". Available params: "
                            + operationParams.keySet());
                }
            }
        }

        // Array params are output one element per item (arrayName), so the items reach the XSLT unchanged. They are
        // not substituted into the Echo expression, which would break on '$' and '\' in an item
        Set<String> arrayColumns = new HashSet<>();
        for (OMElement param : queryParams) {
            if (ARRAY_PARAM_TYPE.equalsIgnoreCase(param.getAttributeValue(PARAM_TYPE_ATTR))) {
                arrayColumns.add(renamedQueryParams.get(trimmedName(param)));
            }
        }
        OMElement mockQuery = createQuery(mockQueryId, MOCK_COLUMN + ";1");
        // columns of omittable optional params, which hold the absent marker when the param is not part of the call
        Set<String> markedColumns = new HashSet<>();
        boolean sqlUpdate = isSqlUpdate(query);
        for (OMElement param : queryParams) {
            OMElement mockParam = param.cloneOMElement();
            String renamed = renamedQueryParams.get(trimmedName(param));
            mockParam.addAttribute(NAME_ATTR.getLocalPart(), renamed, null);
            if (sqlUpdate && markOmittableParam(mockParam, trimmedName(param),
                    query.getAttributeValue(ID_ATTR))) {
                markedColumns.add(renamed);
            }
            // ordinals are only meaningful for SQL
            OMAttribute ordinal = mockParam.getAttribute(ORDINAL_ATTR);
            if (ordinal != null) {
                mockParam.removeAttribute(ordinal);
            }
            mockQuery.addChild(mockParam);
        }
        List<String> resultColumns = new ArrayList<>();
        resultColumns.add(MOCK_COLUMN);
        OMElement result = createResult(addXslt(callable.requestName,
                createMatchingTemplate(callable, mockedOperation, operationParams, arrayColumns, markedColumns)),
                resultColumns);
        for (String renamed : renamedQueryParams.values()) {
            // a param which is not part of the call (an optional one) is left out of the row
            OMElement element = factory.createOMElement(ELEMENT, namespace);
            element.addAttribute("name", renamed, null);
            element.addAttribute(QUERY_PARAM_ATTR.getLocalPart(), renamed, null);
            element.addAttribute("xsdType", "xs:string", null);
            element.addAttribute("optional", "true", null);
            if (arrayColumns.contains(renamed)) {
                // one element per item of the array
                element.addAttribute("arrayName", renamed, null);
            }
            result.addChild(element);
        }
        mockQuery.addChild(result);
        return mockQuery;
    }

    private OMElement createQuery(String id, String expressionText) {
        OMElement mockQuery = factory.createOMElement(QUERY, namespace);
        mockQuery.addAttribute(ID_ATTR.getLocalPart(), id, null);
        mockQuery.addAttribute(USE_CONFIG_ATTR.getLocalPart(), MOCK_CONFIG_ID, null);
        OMElement expression = factory.createOMElement(EXPRESSION, namespace);
        expression.setText(expressionText);
        mockQuery.addChild(expression);
        return mockQuery;
    }

    private OMElement createResult(String xsltKey, List<String> columns) {
        OMElement result = factory.createOMElement(RESULT, namespace);
        result.addAttribute("element", RESULT_ELEMENT, null);
        result.addAttribute("rowName", RESULT_ROW, null);
        result.addAttribute("xsltPath", xsltKey, null);
        for (String column : columns) {
            OMElement element = factory.createOMElement(ELEMENT, namespace);
            element.addAttribute("column", column, null);
            element.addAttribute("name", column, null);
            element.addAttribute("xsdType", "xs:string", null);
            result.addChild(element);
        }
        return result;
    }

    /**
     * The name of a param or with-param, trimmed as the data services engine reads it.
     */
    private static String trimmedName(OMElement element) {
        return trim(element.getAttributeValue(NAME_ATTR));
    }

    private static String trim(String value) {
        return value == null ? null : value.trim();
    }

    private List<OMElement> inputParams(OMElement query) {
        List<OMElement> params = new ArrayList<>();
        for (OMElement param : children(query, PARAM)) {
            if (!"OUT".equalsIgnoreCase(param.getAttributeValue(TYPE_ATTR))) {
                params.add(param);
            }
        }
        return params;
    }

    /**
     * Whether the data services engine runs the query as an SQL UPDATE. The engine reads the type from the first word
     * of the SQL, as written, and allows an optional param of an UPDATE query to be left out of the call. The mock
     * query is not an SQL query, so its omittable params are marked with a default value instead.
     */
    private boolean isSqlUpdate(OMElement query) {
        OMElement sql = null;
        for (OMElement candidate : children(query, SQL)) {
            if (candidate.getAttributeValue(DIALECT_ATTR) == null) {
                sql = candidate;
                break;
            }
            if (sql == null) {
                sql = candidate;
            }
        }
        if (sql == null) {
            return false;
        }
        // same as the engine: the text up to the first space, not trimmed
        String text = sql.getText();
        int space = text.indexOf(' ');
        return space > 0 && SQL_UPDATE.equals(text.substring(0, space).toUpperCase(Locale.ROOT));
    }

    /**
     * Let the call leave out a param of the mock query, as it can for an optional param of an SQL UPDATE query: the
     * param gets the absent marker as its default value. A param with a default value already has one, and an array
     * param is not marked.
     * <p>
     * The engine validates the default value of a param, while it does not validate a param left out of the call of
     * the real query. The validators of a marked param are therefore removed, so a value given for it is not
     * validated by the mock.
     *
     * @param param    param of the mock query
     * @param original name of the param in the real query
     * @param query    id of the real query
     * @return whether the param is marked
     */
    private boolean markOmittableParam(OMElement param, String original, String query) {
        if (!"true".equalsIgnoreCase(param.getAttributeValue(OPTIONAL_ATTR))
                || param.getAttributeValue(DEFAULT_VALUE_ATTR) != null
                || ARRAY_PARAM_TYPE.equalsIgnoreCase(param.getAttributeValue(PARAM_TYPE_ATTR))) {
            return false;
        }
        param.addAttribute(DEFAULT_VALUE_ATTR.getLocalPart(), absentMarker, null);
        boolean validated = false;
        for (Iterator<?> children = param.getChildElements(); children.hasNext(); ) {
            OMElement child = (OMElement) children.next();
            if (child.getLocalName().startsWith(VALIDATOR_PREFIX)) {
                children.remove();
                validated = true;
            }
        }
        if (validated) {
            log.info("The validators of optional param " + original + " of query " + query + " of data service "
                    + mock.getServiceName() + " are not applied by the mock, so that the param can be left out of "
                    + "the call as in the real UPDATE query");
        }
        return true;
    }

    /**
     * The data services engine creates a batch request (operationName_batch_req) at deploy time for each request
     * whose call query has with-params and whose query has no result. A mock query with a result (an XSLT) is not batch
     * compatible, so the engine would not create the batch request of a request which has one in the real data
     * service. Declare it explicitly instead, calling the same mock query. The engine selects batch processing by
     * the shape of the payload, so each entry of the batch is matched against the mocks like a single request.
     * <p>
     * Batch resources are not declared, so a mocked resource cannot be invoked in batch mode.
     */
    private void keepBatchRequest(Callable callable, OMElement query, OMElement mockQuery, boolean declaresWithParams,
                                  Set<String> requestNames) {
        // same rule as the engine: the call query of the request has with-params, and the query has no result
        // unless it returns generated keys
        // returnGeneratedKeys counts only for an SQL query, as in the engine
        boolean batchCompatible = declaresWithParams
                && (query.getFirstChildWithName(qName(RESULT)) == null
                || query.getFirstChildWithName(qName(SQL)) != null
                && "true".equalsIgnoreCase(query.getAttributeValue(RETURN_GENERATED_KEYS_ATTR)));
        if (!"true".equalsIgnoreCase(data.getAttributeValue(ENABLE_BATCH_ATTR)) || !batchCompatible
                || mockQuery.getFirstChildWithName(qName(RESULT)) == null) {
            // no batch request in the real data service, or the engine still creates it for the mock query
            return;
        }
        if (callable.method != null) {
            // batch resources are not declared
            return;
        }
        String batchName = callable.requestName + BATCH_REQUEST_SUFFIX;
        if (!requestNames.add(batchName)) {
            log.warn("Cannot declare batch request " + batchName + " of data service " + mock.getServiceName()
                    + ", a request with that name already exists");
            return;
        }
        OMElement batchOperation = callable.element.cloneOMElement();
        batchOperation.addAttribute(NAME_ATTR.getLocalPart(), batchName, null);
        callable.element.insertSiblingAfter(batchOperation);
    }

    // ---------------------------------------------------------------------------------------------------------------
    // XSLT generation
    // ---------------------------------------------------------------------------------------------------------------

    /**
     * Template selecting the mock whose params exactly match the params of the call. A param which is not part of
     * the call has no element in the row. An array param has one element per item in the row, and its items are
     * compared one by one with the items of the mock.
     * <p>
     * Every XPath expression is kept small whatever the number of params: XSLTC (the JDK processor used when Saxon
     * is not available) rejects expressions with more than 100 operators under secure processing. Each param is read
     * once into variables, and each case is matched by nested single-param tests.
     */
    private OMElement createMatchingTemplate(Callable callable, MockDataService.Operation mockedOperation,
                                             Map<String, String> operationParams, Set<String> arrayColumns,
                                             Set<String> markedColumns) throws IOException {
        String label = callable.label;
        OMElement template = createTemplate();
        OMElement row = xslElement("variable", template);
        row.addAttribute("name", "row", null);
        row.addAttribute("select", "/*/*[local-name()='" + RESULT_ROW + "'][1]", null);
        if (!markedColumns.isEmpty()) {
            OMElement marker = xslElement("variable", template);
            marker.addAttribute("name", "absent", null);
            addText(marker, absentMarker);
        }
        // v<n>: value of the param in the call, a<n>: whether the param is not part of the call
        int paramIndex = 0;
        for (String column : operationParams.values()) {
            OMElement value = xslElement("variable", template);
            value.addAttribute("name", "v" + paramIndex, null);
            value.addAttribute("select", columnValue(column), null);
            OMElement absent = xslElement("variable", template);
            absent.addAttribute("name", "a" + paramIndex, null);
            // an omitted optional param of an SQL UPDATE query holds the absent marker (its default value)
            absent.addAttribute("select", "not($row/*[local-name()='" + column + "'])"
                    + (markedColumns.contains(column) ? " or " + columnValue(column) + "=string($absent)" : ""), null);
            paramIndex++;
        }

        OMElement choose = factory.createOMElement("choose", xsl);
        List<MockDataService.Case> cases = mockedOperation.getCases();
        rejectEquivalentCases(cases, operationParams, arrayColumns, label);
        for (int i = 0; i < cases.size(); i++) {
            MockDataService.Case mockCase = cases.get(i);
            // m<i> is 'true' when every param of the call matches case i
            OMElement match = xslElement("variable", template);
            match.addAttribute("name", "m" + i, null);
            OMElement parent = match;
            paramIndex = 0;
            for (Map.Entry<String, String> operationParam : operationParams.entrySet()) {
                String param = operationParam.getKey();
                String column = operationParam.getValue();
                if (!mockCase.getParams().containsKey(param)) {
                    OMElement test = xslElement("if", parent);
                    test.addAttribute("test", "$a" + paramIndex, null);
                    parent = test;
                } else if (arrayColumns.contains(column)) {
                    List<String> items = mockCase.getArrayItems(param);
                    if (items == null) {
                        items = arrayItems(mockCase.getParams().get(param), param, label);
                    }
                    parent = addArrayTests(parent, match, column, items, i, paramIndex);
                } else if (mockCase.getArrayItems(param) != null) {
                    throw new IOException("Param '" + param + "' in a mock of " + label + " of data service '"
                            + mock.getServiceName() + "' is not an array param, so it cannot be given as items");
                } else {
                    OMElement test = xslElement("if", parent);
                    // compare through a variable, so that any value can be used without XPath quoting issues
                    String variable = "c" + i + "p" + paramIndex;
                    OMElement expected = factory.createOMElement("variable", xsl);
                    expected.addAttribute("name", variable, null);
                    addText(expected, mockCase.getParams().get(param));
                    match.insertSiblingBefore(expected);
                    test.addAttribute("test", "not($a" + paramIndex + ") and $v" + paramIndex + "=string($"
                            + variable + ")", null);
                    parent = test;
                }
                paramIndex++;
            }
            addText(parent, "true");
            OMElement when = xslElement("when", choose);
            when.addAttribute("test", "$m" + i + "='true'", null);
            addCaseOutput(when, mockCase, "c" + i, label, returnsRequestStatus(callable));
        }

        OMElement otherwise = xslElement("otherwise", choose);
        if (mockedOperation.getCatchAll() != null) {
            addCaseOutput(otherwise, mockedOperation.getCatchAll(), "c", label, returnsRequestStatus(callable));
        } else {
            // No mock matched operation op (or resource GET path) of data service ds for params {a=1, b=<absent>}
            OMElement message = xslElement("variable", otherwise);
            message.addAttribute("name", "message", null);
            addText(message, "No mock matched " + label + " of data service "
                    + mock.getServiceName() + " for params {");
            paramIndex = 0;
            for (Map.Entry<String, String> operationParam : operationParams.entrySet()) {
                String param = operationParam.getKey();
                addText(message, (paramIndex == 0 ? "" : ", ") + param + "=");
                if (arrayColumns.contains(operationParam.getValue())) {
                    addText(message, "{");
                    OMElement items = xslElement("for-each", message);
                    items.addAttribute("select", "$row/*[local-name()='" + operationParam.getValue() + "']", null);
                    OMElement separator = xslElement("if", items);
                    separator.addAttribute("test", "position() > 1", null);
                    addText(separator, ",");
                    xslElement("value-of", items).addAttribute("select", ".", null);
                    addText(message, "}");
                    paramIndex++;
                    continue;
                }
                OMElement valueChoose = xslElement("choose", message);
                OMElement absent = xslElement("when", valueChoose);
                absent.addAttribute("test", "$a" + paramIndex, null);
                addText(absent, ABSENT);
                OMElement present = xslElement("otherwise", valueChoose);
                xslElement("value-of", present).addAttribute("select", "$v" + paramIndex, null);
                paramIndex++;
            }
            addText(message, "}");
            addError(otherwise, "string($message)");
        }
        template.addChild(choose);
        return template;
    }

    /**
     * Add the output of a mocked response: the payload, the error, or the request status for an empty response of
     * a callable which returns its request status. An empty response of any other callable is an empty result.
     */
    private void addCaseOutput(OMElement parent, MockDataService.Case mockCase, String variablePrefix,
                               String label, boolean requestStatus) throws IOException {
        if (mockCase.isError()) {
            OMElement message = xslElement("variable", parent);
            message.addAttribute("name", variablePrefix + "error", null);
            message.setText(mockCase.getError());
            addError(parent, "string($" + variablePrefix + "error)");
        } else if (mockCase.getPayload() != null) {
            parent.addChild(parsePayload(mockCase.getPayload(), label));
        } else if (requestStatus) {
            OMElement status = factory.createOMElement(REQUEST_STATUS,
                    factory.createOMNamespace(DATA_SERVICE_NAMESPACE, ""));
            status.setText(REQUEST_STATUS_SUCCESSFUL);
            parent.addChild(status);
        } else {
            // the transformation must produce a document, so an empty response is the empty result element of the
            // data service. Without a result the data service returns no payload, but this query has a result
            parent.addChild(factory.createOMElement(EMPTY_RESULT, null));
        }
    }

    /**
     * Fail the transformation with the given message. The data services engine reports it as a data service fault.
     * XSLT 2.0+ processors (Saxon) report the message of error(), while XSLT 1.0 processors (the JDK's XSLTC) report
     * the invalid element name. Both include the full message in the exception.
     */
    private void addError(OMElement parent, String messageExpression) {
        OMElement choose = xslElement("choose", parent);
        OMElement when = xslElement("when", choose);
        when.addAttribute("test", "function-available('error')", null);
        xslElement("value-of", when).addAttribute("select", "error(QName('" + MOCK_ERROR_NAMESPACE
                + "', 'MockError'), " + messageExpression + ")", null);
        OMElement otherwise = xslElement("otherwise", choose);
        xslElement("element", otherwise).addAttribute("name", "{concat('MockError: ', " + messageExpression + ")}",
                null);
    }

    private OMElement parsePayload(String payload, String label) throws IOException {
        OMElement element;
        try {
            element = AXIOMUtil.stringToOM(payload);
            // the payload is parsed lazily. Build the whole document so that malformed XML, and content after the
            // root element such as a second root, are reported here and not ignored
            OMContainer document = element.getParent();
            (document != null ? document : element).build();
        } catch (XMLStreamException | RuntimeException e) {
            throw new IOException("Mocked payload of " + label + " of data service '"
                    + mock.getServiceName() + "' is not valid XML: " + e.getMessage(), e);
        }
        return toLiteralResult(element);
    }

    /**
     * Whether the data service returns the request status of the callable (returnRequestStatus="true").
     */
    private static boolean returnsRequestStatus(Callable callable) {
        return "true".equalsIgnoreCase(callable.element.getAttributeValue(RETURN_REQUEST_STATUS_ATTR));
    }

    /**
     * Fail if two cases expect the same call. An array param can be written as {a,b} or as items, so the cases are
     * compared by the items they expect: the later of two such cases would never be used.
     */
    private void rejectEquivalentCases(List<MockDataService.Case> cases, Map<String, String> operationParams,
                                       Set<String> arrayColumns, String label) throws IOException {
        Set<List<Object>> expectedCalls = new HashSet<>();
        for (MockDataService.Case mockCase : cases) {
            List<Object> expectedCall = new ArrayList<>();
            for (Map.Entry<String, String> operationParam : operationParams.entrySet()) {
                String param = operationParam.getKey();
                String value = mockCase.getParams().get(param);
                List<String> items = mockCase.getArrayItems(param);
                if (value != null && items == null && arrayColumns.contains(operationParam.getValue())) {
                    items = arrayItems(value, param, label);
                }
                expectedCall.add(items != null ? items : value);
            }
            if (!expectedCalls.add(expectedCall)) {
                throw new IOException(capitalize(label) + " of data service '" + mock.getServiceName()
                        + "' is mocked more than once for params " + mockCase.getParams());
            }
        }
    }

    /**
     * Tests that the array param of the call has exactly the items of the mock, in order. Every item has its own
     * variable, so an item cannot be confused with another one, whatever characters it has.
     *
     * @return the innermost test, to which the following tests of the case are nested
     */
    private OMElement addArrayTests(OMElement parent, OMElement match, String column, List<String> items,
                                    int caseIndex, int paramIndex) {
        String itemsPath = "$row/*[local-name()='" + column + "']";
        OMElement count = xslElement("if", parent);
        count.addAttribute("test", "count(" + itemsPath + ")=" + items.size(), null);
        OMElement current = count;
        for (int j = 0; j < items.size(); j++) {
            String variable = "c" + caseIndex + "p" + paramIndex + "i" + j;
            OMElement item = factory.createOMElement("variable", xsl);
            item.addAttribute("name", variable, null);
            addText(item, items.get(j));
            match.insertSiblingBefore(item);
            OMElement test = xslElement("if", current);
            test.addAttribute("test", "string(" + itemsPath + "[" + (j + 1) + "])=string($" + variable + ")", null);
            current = test;
        }
        return current;
    }

    /**
     * The items of an array param of a mock, written as the data service prints an array: {a,b}. An item which
     * contains ',' is read as two items. Such an item is given as an item element of the param instead, which
     * {@link MockDataService.Case#getArrayItems(String)} holds.
     */
    private List<String> arrayItems(String value, String param, String label) throws IOException {
        if (!value.startsWith("{") || !value.endsWith("}")) {
            throw new IOException("The value of array param '" + param + "' in a mock of " + label
                    + " of data service '" + mock.getServiceName() + "' must be written as {a,b}");
        }
        List<String> items = new ArrayList<>();
        String inner = value.substring(1, value.length() - 1);
        if (!inner.isEmpty()) {
            items.addAll(Arrays.asList(inner.split(",", -1)));
        }
        return items;
    }

    private OMElement createTemplate() {
        OMElement template = factory.createOMElement("template", xsl);
        template.addAttribute("match", "/", null);
        return template;
    }

    /**
     * Wrap the template in a stylesheet and collect it as a registry entry.
     *
     * @return registry key of the stylesheet
     */
    private String addXslt(String requestName, OMElement template) throws IOException {
        OMElement stylesheet = factory.createOMElement("stylesheet", xsl);
        stylesheet.addAttribute("version", "2.0", null);
        OMElement output = xslElement("output", stylesheet);
        output.addAttribute("method", "xml", null);
        output.addAttribute("omit-xml-declaration", "yes", null);

        stylesheet.addChild(template);
        StringWriter writer = new StringWriter();
        try {
            stylesheet.serialize(writer);
        } catch (XMLStreamException e) {
            throw new IOException("Error while generating the mock of request '" + requestName
                    + "' of data service '" + mock.getServiceName() + "'", e);
        }
        String base = XSLT_REGISTRY_PREFIX + registryToken + "/" + registryPathSegment(mock.getServiceName()) + "/"
                + MOCK_QUERY_PREFIX
                + registryPathSegment(requestName);
        // operation names differing only in replaced characters must not share an entry
        String key = base + XSLT_EXTENSION;
        for (int i = 1; xslts.containsKey(key); i++) {
            key = base + "_" + i + XSLT_EXTENSION;
        }
        xslts.put(key, writer.toString());
        return key;
    }

    private OMElement xslElement(String localName, OMElement parent) {
        OMElement element = factory.createOMElement(localName, xsl);
        parent.addChild(element);
        return element;
    }

    private void addText(OMElement parent, String text) {
        xslElement("text", parent).setText(text);
    }

    /**
     * The registry splits keys at ':' and treats '/' as a path separator. Keep a name to a single safe segment.
     */
    private static String registryPathSegment(String name) {
        return name.replaceAll("[^A-Za-z0-9._-]", "_");
    }

    private static String columnValue(String column) {
        return "string($row/*[local-name()='" + column + "'])";
    }

    /**
     * Make a mocked payload output as written when it is used as literal result elements of the XSLT:
     * <ul>
     * <li>curly braces in attribute values are attribute value templates in XSLT, so they are escaped,</li>
     * <li>comments and processing instructions of a stylesheet are ignored, so they become xsl:comment and
     * xsl:processing-instruction instructions,</li>
     * <li>elements and attributes in the XSL namespace would be executed as instructions (or rejected), so they
     * become xsl:element and xsl:attribute instructions.</li>
     * </ul>
     *
     * @return the element to use in place of the given one
     */
    private OMElement toLiteralResult(OMElement element) {
        List<OMAttribute> attributes = new ArrayList<>();
        Iterator<?> allAttributes = element.getAllAttributes();
        while (allAttributes.hasNext()) {
            attributes.add((OMAttribute) allAttributes.next());
        }
        boolean xslElement = isXslNamespace(element.getNamespace());
        OMElement target = element;
        if (xslElement) {
            target = factory.createOMElement("element", xsl);
            target.addAttribute("name", qualifiedName(element.getNamespace().getPrefix(), element.getLocalName()), null);
            target.addAttribute("namespace", XSL_NAMESPACE, null);
        }
        // xsl:attribute instructions must precede the content of the element
        List<OMElement> attributeInstructions = new ArrayList<>();
        for (OMAttribute attribute : attributes) {
            String value = attribute.getAttributeValue() == null ? "" : attribute.getAttributeValue();
            if (xslElement || isXslNamespace(attribute.getNamespace())) {
                OMElement instruction = factory.createOMElement("attribute", xsl);
                OMNamespace attributeNamespace = attribute.getNamespace();
                instruction.addAttribute("name", qualifiedName(attributeNamespace != null
                        ? attributeNamespace.getPrefix() : null, attribute.getLocalName()), null);
                if (attributeNamespace != null && !attributeNamespace.getNamespaceURI().isEmpty()) {
                    // an attribute value template: braces in the namespace name are written as they are
                    instruction.addAttribute("namespace", escapeAvt(attributeNamespace.getNamespaceURI()), null);
                }
                // xsl:text keeps a whitespace-only value, which XSLT would strip
                addText(instruction, value);
                attributeInstructions.add(instruction);
                if (!xslElement) {
                    element.removeAttribute(attribute);
                }
            } else if (value.indexOf('{') >= 0 || value.indexOf('}') >= 0) {
                attribute.setAttributeValue(escapeAvt(value));
            }
        }

        List<OMNode> children = new ArrayList<>();
        Iterator<?> allChildren = element.getChildren();
        while (allChildren.hasNext()) {
            children.add((OMNode) allChildren.next());
        }
        List<OMNode> content = new ArrayList<>();
        for (OMNode child : children) {
            child.detach();
            if (child instanceof OMElement) {
                content.add(toLiteralResult((OMElement) child));
            } else if (child instanceof OMComment) {
                OMElement comment = factory.createOMElement("comment", xsl);
                addText(comment, ((OMComment) child).getValue());
                content.add(comment);
            } else if (child instanceof OMProcessingInstruction) {
                OMProcessingInstruction pi = (OMProcessingInstruction) child;
                OMElement instruction = factory.createOMElement("processing-instruction", xsl);
                instruction.addAttribute("name", pi.getTarget(), null);
                // the data is output as parsed, through xsl:text as the other text of the payload
                addText(instruction, pi.getValue() == null ? "" : pi.getValue());
                content.add(instruction);
            } else if (child instanceof OMText && isBlank(((OMText) child).getText())) {
                // XSLT strips whitespace-only text of a stylesheet, so xsl:text keeps the payload as written
                OMElement text = factory.createOMElement("text", xsl);
                text.setText(((OMText) child).getText());
                content.add(text);
            } else {
                content.add(child);
            }
        }
        for (OMElement instruction : attributeInstructions) {
            target.addChild(instruction);
        }
        for (OMNode node : content) {
            target.addChild(node);
        }
        return target;
    }

    /**
     * Escape a value used in an attribute value template, where '{' and '}' delimit XPath expressions.
     */
    private static String escapeAvt(String value) {
        return value.replace("{", "{{").replace("}", "}}");
    }

    private static boolean isBlank(String text) {
        return text != null && text.trim().isEmpty();
    }

    private static String qualifiedName(String prefix, String localName) {
        return prefix == null || prefix.isEmpty() ? localName : prefix + ":" + localName;
    }

    private static boolean isXslNamespace(OMNamespace ns) {
        return ns != null && XSL_NAMESPACE.equals(ns.getNamespaceURI());
    }

    // ---------------------------------------------------------------------------------------------------------------
    // Configuration handling
    // ---------------------------------------------------------------------------------------------------------------

    private void addMockConfig() {
        OMElement config = factory.createOMElement(CONFIG, namespace);
        config.addAttribute(ID_ATTR.getLocalPart(), MOCK_CONFIG_ID, null);
        config.addChild(createProperty("custom_query_datasource_class", ECHO_DATA_SOURCE_CLASS));
        OMElement props = factory.createOMElement(PROPERTY, namespace);
        props.addAttribute(NAME_ATTR.getLocalPart(), "custom_datasource_props", null);
        props.addChild(createProperty("mock", "true"));
        config.addChild(props);

        OMElement lastConfig = null;
        Iterator<?> configs = data.getChildrenWithName(qName(CONFIG));
        while (configs.hasNext()) {
            lastConfig = (OMElement) configs.next();
        }
        if (lastConfig != null) {
            lastConfig.insertSiblingAfter(config);
        } else if (data.getFirstElement() != null) {
            data.getFirstElement().insertSiblingBefore(config);
        } else {
            data.addChild(config);
        }
    }

    private OMElement createProperty(String name, String value) {
        OMElement property = factory.createOMElement(PROPERTY, namespace);
        property.addAttribute(NAME_ATTR.getLocalPart(), name, null);
        property.setText(value);
        return property;
    }

    /**
     * Remove the real configs, the real queries and the event triggers, so that the data service can be deployed
     * without a datasource. After the rewrite, every operation and resource calls a mock query.
     */
    private void removeRealConfigurations() {
        for (OMElement config : children(data, CONFIG)) {
            if (!MOCK_CONFIG_ID.equals(config.getAttributeValue(ID_ATTR))) {
                config.detach();
            }
        }
        for (OMElement query : children(data, QUERY)) {
            if (!MOCK_CONFIG_ID.equals(query.getAttributeValue(USE_CONFIG_ATTR))) {
                query.detach();
            }
        }
        // only the removed queries refer to event triggers
        for (OMElement eventTrigger : children(data, EVENT_TRIGGER)) {
            eventTrigger.detach();
        }
        log.info("Data service " + mock.getServiceName() + " is mocked. Its datasource configurations, queries "
                + "and event triggers are not deployed");
    }

    private Map<String, OMElement> childrenById(String localName, QName idAttribute) {
        Map<String, OMElement> result = new HashMap<>();
        for (OMElement child : children(data, localName)) {
            String id = child.getAttributeValue(idAttribute);
            if (id != null) {
                result.put(id, child);
            }
        }
        return result;
    }

    private List<OMElement> children(OMElement parent, String localName) {
        List<OMElement> result = new ArrayList<>();
        Iterator<?> iterator = parent.getChildrenWithName(qName(localName));
        while (iterator.hasNext()) {
            result.add((OMElement) iterator.next());
        }
        return result;
    }

    private QName qName(String localName) {
        return new QName(namespace != null ? namespace.getNamespaceURI() : "", localName);
    }
}
