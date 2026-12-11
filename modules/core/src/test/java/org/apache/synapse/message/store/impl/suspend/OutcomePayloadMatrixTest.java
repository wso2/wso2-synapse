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

import org.apache.synapse.Mediator;
import org.apache.synapse.MessageContext;
import org.apache.synapse.SynapseException;
import org.apache.synapse.message.store.impl.suspend.CallbackPayloadMatrixTest.Form;
import org.apache.synapse.message.store.impl.suspend.ParkedPayloadMatrixTest.Before;
import org.apache.synapse.message.store.impl.suspend.ParkedPayloadMatrixTest.Parked;
import org.apache.synapse.message.store.impl.suspend.PayloadMatrix.Backend;
import org.apache.synapse.message.store.impl.suspend.PayloadMatrix.Expected;
import org.apache.synapse.message.store.impl.suspend.PayloadMatrix.Flow;
import org.apache.synapse.message.store.impl.suspend.PayloadMatrix.Report;
import org.apache.synapse.message.store.impl.suspend.PayloadMatrix.Result;
import org.apache.synapse.message.store.impl.suspend.PayloadMatrix.Seen;
import org.junit.After;
import org.junit.AfterClass;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.junit.runners.Parameterized;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.List;
import java.util.Objects;

import static org.junit.Assert.assertTrue;

/**
 * The outcome side of the payload matrix. The timeout sequence and the destroy sequence run on the parked
 * message of every parked form. They must see the message as it was at the store, with the status of the
 * flow cleared. The not found sequence runs on every callback form and must see the callback payload.
 */
@RunWith(Parameterized.class)
public class OutcomePayloadMatrixTest {

    private static final Report REPORT = new Report("outcome");

    enum Outcome { TIMEOUT, DESTROY, NOT_FOUND }

    private final String name;
    private final Outcome outcome;
    private final Before before;
    private final Parked parked;
    private final Form form;

    private Flow flow;

    public OutcomePayloadMatrixTest(String name, Outcome outcome, Before before, Parked parked, Form form) {
        this.name = name;
        this.outcome = outcome;
        this.before = before;
        this.parked = parked;
        this.form = form;
    }

    @Parameterized.Parameters(name = "{0}")
    public static Collection<Object[]> cells() {
        List<Object[]> cells = new ArrayList<>();
        for (Outcome outcome : new Outcome[]{Outcome.TIMEOUT, Outcome.DESTROY}) {
            for (Before before : Before.values()) {
                for (Parked parked : before.parkedForms()) {
                    String name = ParkedPayloadMatrixTest.label(outcome) + " | "
                            + ParkedPayloadMatrixTest.label(before) + " | parked "
                            + ParkedPayloadMatrixTest.label(parked);
                    cells.add(new Object[]{name, outcome, before, parked, null});
                }
            }
        }
        for (Form form : Form.all()) {
            cells.add(new Object[]{"not found | " + form.name(), Outcome.NOT_FOUND, null, null, form});
        }
        return cells;
    }

    // Qualified, the enum Before of the parked matrix has the same simple name.
    @org.junit.Before
    public void needsUtf8Default() {
        PayloadMatrix.assumeUtf8Default();
    }

    @After
    public void cleanUp() {
        if (flow != null) {
            flow.destroy();
        }
    }

    @AfterClass
    public static void writeReport() throws Exception {
        REPORT.write();
    }

    @Test
    public void outcomeSequenceSeesTheRightMessage() throws Exception {
        if (outcome == Outcome.NOT_FOUND) {
            notFound();
        } else {
            parkedOutcome();
        }
    }

    private void parkedOutcome() throws Exception {
        Backend backend = new Backend(parked.answer());
        long timeout = outcome == Outcome.TIMEOUT ? 1 : 60000;
        flow = new Flow(before.mediators(backend), SuspendConstants.HEADERS_KEEP, SuspendConstants.REGISTRY_NONE,
                timeout, 2000);
        String notParked = ParkedPayloadMatrixTest.park(flow, before, parked, backend);
        if (notParked != null) {
            REPORT.add(name, notParked.startsWith("N/A") ? "N/A" : "ERROR", notParked.startsWith("N/A"),
                    "not parked", "the request is parked", notParked);
            assertTrue(name + ": " + notParked, notParked.startsWith("N/A"));
            return;
        }
        List<Seen> ran;
        if (outcome == Outcome.TIMEOUT) {
            Thread.sleep(5);
            flow.store.sweep();
            ran = flow.timedOut;
        } else {
            flow.store.destroy();
            ran = flow.destroyed;
        }
        Seen atStore = flow.atStore.get(0);
        String expected = "the message as at the store, status cleared: " + atStore.describe();
        if (ran.size() != 1) {
            REPORT.add(name, "ERROR", false, "the outcome sequence ran " + ran.size() + " times", expected, "");
            assertTrue(name + ": the outcome sequence ran " + ran.size() + " times", false);
            return;
        }
        Seen seen = ran.get(0);
        String problem = null;
        String grade = "PASS";
        if (seen.elements != atStore.elements || !Objects.equals(seen.element, atStore.element)
                || !Objects.equals(seen.sent, atStore.sent)) {
            grade = "WRONG PAYLOAD";
            problem = "at store " + atStore.elements + " elements, first " + atStore.element + ", sent " + atStore.sent
                    + ", in the sequence " + seen.elements + " elements, first " + seen.element + ", sent " + seen.sent;
        } else if (!Objects.equals(seen.messageType, atStore.messageType)
                || !Objects.equals(seen.contentType, atStore.contentType) || !seen.soap.equals(atStore.soap)) {
            grade = "WRONG TYPE";
            problem = "at store " + atStore.describe();
        } else if (seen.status != null || Boolean.TRUE.equals(seen.accepted)) {
            grade = "ERROR";
            problem = "status left on the message: HTTP_SC=" + seen.status + " accepted=" + seen.accepted;
        }
        REPORT.add(name, grade, problem == null, "RAN " + seen.describe(), expected, problem == null ? "" : problem);
        assertTrue(name + ": " + grade + ", " + seen.describe() + ", " + problem, problem == null);
    }

    private void notFound() throws Exception {
        flow = new Flow(Collections.<Mediator>emptyList(), SuspendConstants.HEADERS_KEEP,
                SuspendConstants.REGISTRY_NONE, 60000, 0);
        MessageContext callback = flow.message(PayloadMatrix.KEY);
        String unbuilt = form.build(callback);
        if (unbuilt != null) {
            REPORT.add(name, "N/A", true, "not reached", PayloadMatrix.ENGINE_CAN_NOT_BUILD, unbuilt);
            return;
        }
        Throwable refusal = null;
        try {
            Flow.storeMediator(SuspendConstants.ACTION_RESUME).mediate(callback);
        } catch (SynapseException e) {
            refusal = e;
        }
        if (refusal == null) {
            Thread.sleep(5);
            flow.store.sweep();
        }
        Expected expected = form.expected(name, callback, REPORT);
        // An accepted callback runs the not found sequence once, a refused one runs nothing.
        int runs = refusal == null ? 1 : 0;
        if (flow.notFound.size() != runs) {
            REPORT.add(name, "ERROR", false, "the not found sequence ran " + flow.notFound.size() + " times",
                    expected.describe(), "");
            assertTrue(name + ": the not found sequence ran " + flow.notFound.size() + " times, expected " + runs,
                    false);
            return;
        }
        Seen seen = flow.notFound.isEmpty() ? null : flow.notFound.get(0);
        Result result = PayloadMatrix.grade(expected, refusal, seen, null, null, null);
        REPORT.add(name, result, expected, null);
        assertTrue(name + ": " + result.grade + ", " + result.did + ", " + result.detail + ", expected "
                + expected.describe(), result.matches);
    }
}
