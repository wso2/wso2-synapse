/*
 * Copyright (c) 2026, Choreo Labs LLC. (https://choreolabs.com).
 *
 * Choreo Labs licenses this file to you under the Apache License,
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

package org.apache.synapse.message.store.impl.suspend;

import org.apache.axiom.om.OMException;
import org.apache.axiom.soap.SOAP11Constants;
import org.apache.axiom.soap.SOAP12Constants;
import org.apache.synapse.Mediator;
import org.apache.synapse.MessageContext;
import org.apache.synapse.SynapseException;
import org.apache.synapse.message.store.impl.suspend.PayloadMatrix.Flow;
import org.apache.synapse.message.store.impl.suspend.PayloadMatrix.Report;
import org.apache.synapse.message.store.impl.suspend.PayloadMatrix.Seen;
import org.junit.After;
import org.junit.AfterClass;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.junit.runners.Parameterized;
import org.w3c.dom.Attr;
import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.NamedNodeMap;
import org.w3c.dom.Node;
import org.w3c.dom.NodeList;
import org.xml.sax.InputSource;

import java.io.StringReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import javax.xml.XMLConstants;
import javax.xml.parsers.DocumentBuilderFactory;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

/**
 * XML callbacks of many shapes must reach the resumed flow and the not found sequence with the same XML
 * information. Each shape runs as plain XML and in SOAP 1.1 and 1.2 envelopes, on the local path and through
 * a recorded table. For plain XML there is no envelope, so the declarations that a shape puts on the Envelope
 * or the Body are put on the root element.
 * <p>
 * The check does not compare bytes and does not use the rule of the store. The callback as it was sent and
 * the message that the engine sends after the store are both parsed with a DOM parser, and the body element
 * of each is compared: the names of elements and attributes with their namespaces, the attribute values, the
 * text with CDATA merged into it, comments and processing instructions, in document order. For every prefix
 * that the shape uses in a value, the prefix must resolve to the same namespace on the same element in both,
 * and the xml:lang in scope on the body element must be the same.
 */
@RunWith(Parameterized.class)
public class XmlShapeMatrixTest {

    private static final Report REPORT = new Report("xml-shapes");

    enum Kind {
        PLAIN_XML("application/xml"),
        SOAP11("text/xml; charset=UTF-8"),
        SOAP12("application/soap+xml; charset=UTF-8");

        final String contentType;

        Kind(String contentType) {
            this.contentType = contentType;
        }
    }

    enum Path { RESUME_LOCAL, RESUME_TABLE, NOT_FOUND_LOCAL, NOT_FOUND_TABLE }

    private static final String EXTRA = "xmlns:x=\"urn:extra\"";

    /**
     * A shape: the declarations on the Envelope and on the Body, the body element, and the values to resolve,
     * each as the local name of the element that holds the value and the prefix, with "" for the default
     * namespace.
     */
    enum Shape {
        PREFIX_IN_TEXT_ON_ENVELOPE("xmlns:t=\"urn:reasons\"", "", "<reason>t:Rejected</reason>", "reason t"),
        XSI_TYPE_ON_ENVELOPE("xmlns:xsi=\"http://www.w3.org/2001/XMLSchema-instance\" "
                + "xmlns:xsd=\"http://www.w3.org/2001/XMLSchema\"", "",
                "<value xsi:type=\"xsd:string\">abc</value>", "value xsd", "value xsi"),
        PREFIX_ON_BODY("", "xmlns:b=\"urn:body\"", "<status>b:Done</status>", "status b"),
        PREFIX_REDECLARED_ON_ELEMENT("xmlns:t=\"urn:outer\"", "",
                "<r xmlns:t=\"urn:inner\"><code>t:Inner</code></r>", "code t"),
        DEFAULT_ON_ENVELOPE("xmlns=\"urn:default\"", "", "<order><item>Book</item></order>", "item "),
        DEFAULT_ON_ENVELOPE_PREFIXED_ELEMENT("xmlns=\"urn:default\"", "",
                "<x:order xmlns:x=\"urn:x\"><item>Book</item></x:order>", "order ", "item "),
        UNDECLARED_DEFAULT_ON_CHILD("xmlns=\"urn:doc\"", "",
                "<doc><plain xmlns=\"\"><leaf>x</leaf></plain><kept>y</kept></doc>", "leaf ", "kept "),
        // The shapes of content get one declaration on the Envelope, so that the store copies the element.
        CDATA(EXTRA, "", "<note><![CDATA[a < b & \"c\" ]]> and <![CDATA[]]]]><![CDATA[>]]></note>"),
        COMMENTS(EXTRA, "", "<doc><!-- a comment --><v>1</v><!--last--></doc>"),
        PROCESSING_INSTRUCTION(EXTRA, "", "<doc><?target some data?><v>1</v></doc>"),
        ESCAPED(EXTRA, "", "<e a=\"x &amp; &lt; &gt; &quot; '\" b='y &quot; &apos; \"'>"
                + "&lt;tag&gt; &amp; &quot;q&quot; &apos;s&apos;</e>"),
        WHITESPACE(EXTRA, "", "<m xml:space=\"preserve\">  lead <b>bold</b> tail  <w>   </w><s> both </s>\n"
                + "<t>\ttab\t</t></m>"),
        XML_LANG_ON_ENVELOPE("xml:lang=\"de\"", "", "<text>Guten Tag</text>"),
        XML_LANG_ON_BODY("", "xml:lang=\"fr\"", "<text>Bonjour</text>"),
        EMPTY_ELEMENTS(EXTRA, "", "<root><empty></empty><closed a=\"1\" b=\"two\"/><also/></root>"),
        SAME_PREFIX_AT_DEPTHS("xmlns:p=\"urn:envelope\"", "",
                "<p:l1 xmlns:p=\"urn:one\"><p:l2 xmlns:p=\"urn:two\"><p:l3 xmlns:p=\"urn:three\"><v>p:x</v>"
                        + "</p:l3><w>p:y</w></p:l2><z>p:z</z></p:l1>", "v p", "w p", "z p");

        final String envelope;
        final String body;
        final String element;
        final String[] values;

        Shape(String envelope, String body, String element, String... values) {
            this.envelope = envelope;
            this.body = body;
            this.element = element;
            this.values = values;
        }

        String document(Kind kind) {
            if (kind == Kind.PLAIN_XML) {
                return onRoot(element, envelope + " " + body);
            }
            String namespace = kind == Kind.SOAP11 ? SOAP11Constants.SOAP_ENVELOPE_NAMESPACE_URI
                    : SOAP12Constants.SOAP_ENVELOPE_NAMESPACE_URI;
            return "<soapenv:Envelope xmlns:soapenv=\"" + namespace + "\"" + spaced(envelope) + "><soapenv:Header/>"
                    + "<soapenv:Body" + spaced(body) + ">" + element + "</soapenv:Body></soapenv:Envelope>";
        }

        private static String spaced(String attributes) {
            return attributes.isEmpty() ? "" : " " + attributes;
        }

        /**
         * The attributes put on the start tag of the root element, all but those the tag has already.
         */
        private static String onRoot(String element, String attributes) {
            int end = element.indexOf('>');
            String tag = element.substring(0, end);
            StringBuilder added = new StringBuilder();
            Matcher matcher = Pattern.compile("(\\S+)=\"([^\"]*)\"").matcher(attributes);
            while (matcher.find()) {
                if (!tag.contains(" " + matcher.group(1) + "=")) {
                    added.append(' ').append(matcher.group());
                }
            }
            boolean closed = tag.endsWith("/");
            String open = closed ? tag.substring(0, tag.length() - 1) : tag;
            return open + added + (closed ? "/" : "") + element.substring(end);
        }
    }

    /**
     * What differs after the store for a shape in a SOAP envelope, where it does not come through. An
     * xml:lang on the Envelope or the Body is an attribute of an ancestor, not a namespace, so the body element
     * arrives with no language in scope. Every other cell must come through.
     */
    private static final Map<Shape, String> NOT_CARRIED_IN_SOAP = new EnumMap<>(Shape.class);

    static {
        NOT_CARRIED_IN_SOAP.put(Shape.XML_LANG_ON_ENVELOPE, "xml:lang in scope is (none), was de");
        NOT_CARRIED_IN_SOAP.put(Shape.XML_LANG_ON_BODY, "xml:lang in scope is (none), was fr");
    }

    private final String name;
    private final Shape shape;
    private final Kind kind;
    private final Path path;

    private Flow flow;
    private CallbackWriter writer;

    public XmlShapeMatrixTest(String name, Shape shape, Kind kind, Path path) {
        this.name = name;
        this.shape = shape;
        this.kind = kind;
        this.path = path;
    }

    @Parameterized.Parameters(name = "{0}")
    public static Collection<Object[]> cells() {
        List<Object[]> cells = new ArrayList<>();
        for (Shape shape : Shape.values()) {
            for (Kind kind : Kind.values()) {
                for (Path path : Path.values()) {
                    String name = label(shape) + " | " + label(kind) + " | " + label(path);
                    cells.add(new Object[]{name, shape, kind, path});
                }
            }
        }
        return cells;
    }

    private static String label(Enum<?> value) {
        return value.name().toLowerCase(Locale.ROOT).replace('_', ' ');
    }

    @Before
    public void needsUtf8Default() {
        PayloadMatrix.assumeUtf8Default();
    }

    @After
    public void cleanUp() {
        if (flow != null) {
            flow.destroy();
        }
        if (writer != null) {
            writer.stop();
        }
        SuspendServices.withdraw();
    }

    @AfterClass
    public static void writeReport() throws Exception {
        REPORT.write();
    }

    @Test
    public void xmlShapeComesThrough() throws Exception {
        boolean table = path == Path.RESUME_TABLE || path == Path.NOT_FOUND_TABLE;
        boolean notFound = path == Path.NOT_FOUND_LOCAL || path == Path.NOT_FOUND_TABLE;
        RecordingTable recording = null;
        String registry = SuspendConstants.REGISTRY_NONE;
        if (table) {
            recording = new RecordingTable();
            writer = new CallbackWriter(recording);
            writer.start();
            SuspendServices.publish(new SuspendServices.Services(recording, writer, PayloadMatrix.GROUP));
            registry = SuspendConstants.REGISTRY_DATABASE;
        }
        flow = new Flow(Collections.<Mediator>emptyList(), SuspendConstants.HEADERS_KEEP, registry, 60000,
                notFound ? 0 : 2000);
        if (path == Path.RESUME_LOCAL) {
            CallbackPayloadMatrixTest.park(flow);
        }

        String sent = shape.document(kind);
        MessageContext callback = flow.message(PayloadMatrix.KEY);
        Map<String, String> headers = new HashMap<>();
        if (kind == Kind.SOAP11) {
            headers.put("SOAPAction", PayloadMatrix.SOAP_ACTION);
        }
        PayloadMatrix.arrive(PayloadMatrix.axis2(callback), kind.contentType, sent.getBytes(StandardCharsets.UTF_8),
                headers);
        // A SOAP message must not hold a processing instruction. The engine fails to build such a body with no
        // store in the flow, at the first mediator or formatter that reads it.
        try {
            callback.getEnvelope().build();
        } catch (OMException e) {
            REPORT.add(name, "N/A", true, "not reached", PayloadMatrix.ENGINE_CAN_NOT_BUILD, String.valueOf(e));
            assertTrue(name + ": only a processing instruction in SOAP fails the build, " + e,
                    shape == Shape.PROCESSING_INSTRUCTION && kind != Kind.PLAIN_XML);
            return;
        }
        try {
            Flow.storeMediator(SuspendConstants.ACTION_RESUME).mediate(callback);
        } catch (SynapseException e) {
            REPORT.add(name, "REFUSED", false, "REFUSED " + e.getMessage(), sent, "");
            assertTrue(name + ": refused, " + e.getMessage(), false);
            return;
        }
        if (table) {
            List<Long> ids = new ArrayList<>();
            for (OpenEntry open : recording.readOpen(0)) {
                ids.add(open.id());
            }
            List<TriggerRecord> records = recording.readContent(ids);
            assertEquals("one callback row", 1, records.size());
            assertTrue(flow.store.dispatcher.tryReserve());
            if (notFound) {
                flow.store.expire(records.get(0));
            } else {
                CallbackPayloadMatrixTest.park(flow);
                ParkedEntry entry = flow.store.claimForPoll(PayloadMatrix.KEY);
                assertNotNull("the poll claims the parked entry", entry);
                flow.store.resumeClaimed(entry, records.get(0).toTrigger());
            }
        } else if (notFound) {
            Thread.sleep(5);
            flow.store.sweep();
        }

        List<Seen> ran = notFound ? flow.notFound : flow.resumed;
        assertEquals(name + ": the flow runs once", 1, ran.size());
        Seen seen = ran.get(0);
        String expected = describe(sent);
        String arrived;
        String difference;
        if (seen.sendFailed) {
            arrived = "(the engine send failed: " + seen.sent + ")";
            difference = "the engine can not send the message";
        } else {
            arrived = describe(seen.sent);
            difference = difference(sent, seen.sent);
        }
        String grade = difference.isEmpty() ? "PASS" : "RED";
        String known = kind == Kind.PLAIN_XML ? null : NOT_CARRIED_IN_SOAP.get(shape);
        boolean asExpected = known == null ? difference.isEmpty() : known.equals(difference);
        REPORT.add(name, grade, asExpected, arrived, expected, difference);
        assertTrue(name + ": " + grade + ", " + difference + ", arrived " + arrived + ", sent " + expected,
                asExpected);
    }

    /**
     * The XML information of the body element and the values of the shape, as text for the report.
     */
    private String describe(String xml) throws Exception {
        Element element = bodyElement(xml);
        StringBuilder out = new StringBuilder();
        information(element, out);
        for (String value : shape.values) {
            out.append(" | ").append(value).append(" -> ").append(resolve(element, value));
        }
        out.append(" | xml:lang -> ").append(language(element));
        return out.toString();
    }

    private String difference(String callback, String resumed) throws Exception {
        Element before = bodyElement(callback);
        Element after = bodyElement(resumed);
        List<String> differences = new ArrayList<>();
        StringBuilder sent = new StringBuilder();
        StringBuilder arrived = new StringBuilder();
        information(before, sent);
        information(after, arrived);
        if (!sent.toString().equals(arrived.toString())) {
            differences.add("the element information differs");
        }
        for (String value : shape.values) {
            String was = resolve(before, value);
            String is = resolve(after, value);
            if (!was.equals(is)) {
                differences.add("the value prefix " + value + " resolves to " + is + ", was " + was);
            }
        }
        String was = language(before);
        String is = language(after);
        if (!was.equals(is)) {
            differences.add("xml:lang in scope is " + is + ", was " + was);
        }
        return String.join(", ", differences);
    }

    /**
     * The body element of a SOAP envelope, else the root element.
     */
    private static Element bodyElement(String xml) throws Exception {
        DocumentBuilderFactory factory = DocumentBuilderFactory.newInstance();
        factory.setNamespaceAware(true);
        factory.setCoalescing(true);
        factory.setIgnoringComments(false);
        Document document = factory.newDocumentBuilder().parse(new InputSource(new StringReader(xml)));
        Element root = document.getDocumentElement();
        String namespace = root.getNamespaceURI();
        if (!"Envelope".equals(root.getLocalName())
                || !(SOAP11Constants.SOAP_ENVELOPE_NAMESPACE_URI.equals(namespace)
                || SOAP12Constants.SOAP_ENVELOPE_NAMESPACE_URI.equals(namespace))) {
            return root;
        }
        Element body = firstElement(root, "Body");
        assertNotNull("the envelope has a body", body);
        return firstElement(body, null);
    }

    private static Element firstElement(Element parent, String localName) {
        for (Node child = parent.getFirstChild(); child != null; child = child.getNextSibling()) {
            if (child.getNodeType() == Node.ELEMENT_NODE
                    && (localName == null || localName.equals(child.getLocalName()))) {
                return (Element) child;
            }
        }
        return null;
    }

    private static void information(Node node, StringBuilder out) {
        if (node.getNodeType() == Node.ELEMENT_NODE) {
            Element element = (Element) node;
            out.append("<{").append(nullToEmpty(element.getNamespaceURI())).append('}').append(element.getLocalName());
            List<String> attributes = new ArrayList<>();
            NamedNodeMap map = element.getAttributes();
            for (int i = 0; i < map.getLength(); i++) {
                Attr attribute = (Attr) map.item(i);
                if (!XMLConstants.XMLNS_ATTRIBUTE_NS_URI.equals(attribute.getNamespaceURI())) {
                    attributes.add(" {" + nullToEmpty(attribute.getNamespaceURI()) + "}" + attribute.getLocalName()
                            + "=[" + attribute.getValue() + "]");
                }
            }
            Collections.sort(attributes);
            for (String attribute : attributes) {
                out.append(attribute);
            }
            out.append('>');
            StringBuilder text = new StringBuilder();
            for (Node child = node.getFirstChild(); child != null; child = child.getNextSibling()) {
                if (child.getNodeType() == Node.TEXT_NODE || child.getNodeType() == Node.CDATA_SECTION_NODE) {
                    text.append(child.getNodeValue());
                    continue;
                }
                if (text.length() > 0) {
                    out.append('[').append(text).append(']');
                    text.setLength(0);
                }
                information(child, out);
            }
            if (text.length() > 0) {
                out.append('[').append(text).append(']');
            }
            out.append("</>");
        } else if (node.getNodeType() == Node.COMMENT_NODE) {
            out.append("<!--").append(node.getNodeValue()).append("-->");
        } else if (node.getNodeType() == Node.PROCESSING_INSTRUCTION_NODE) {
            out.append("<?").append(node.getNodeName()).append(' ').append(node.getNodeValue()).append("?>");
        }
    }

    /**
     * The namespace that a prefix of a value resolves to on the first element of the local name, the element
     * itself included.
     */
    private static String resolve(Element element, String value) {
        String[] parts = value.split(" ", -1);
        Element holder = element.getLocalName().equals(parts[0]) ? element : null;
        if (holder == null) {
            NodeList found = element.getElementsByTagNameNS("*", parts[0]);
            holder = found.getLength() == 0 ? null : (Element) found.item(0);
        }
        if (holder == null) {
            return "(no element " + parts[0] + ")";
        }
        String namespace = holder.lookupNamespaceURI(parts[1].isEmpty() ? null : parts[1]);
        return namespace == null ? "(none)" : namespace;
    }

    private static String language(Element element) {
        for (Node node = element; node instanceof Element; node = node.getParentNode()) {
            Attr lang = ((Element) node).getAttributeNodeNS(XMLConstants.XML_NS_URI, "lang");
            if (lang != null) {
                return lang.getValue();
            }
        }
        return "(none)";
    }

    private static String nullToEmpty(String text) {
        return text == null ? "" : text;
    }
}
