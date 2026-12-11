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

import java.util.regex.Pattern;

public final class SuspendConstants {

    public static final String PARAM_CORRELATION_PROPERTY = "correlation.property";
    public static final String PARAM_TIMEOUT = "timeout";
    public static final String PARAM_ON_TIMEOUT = "onTimeout.sequence";
    public static final String PARAM_ON_NOT_FOUND = "onNotFound.sequence";
    public static final String PARAM_ON_DESTROY = "onDestroy.sequence";
    public static final String PARAM_MAX_ENTRIES = "max.entries";
    public static final String PARAM_GRACE = "grace";
    public static final String PARAM_HEADERS = "headers";
    public static final String PARAM_REGISTRY = "registry";

    public static final String HEADERS_KEEP = "keep";
    public static final String HEADERS_REPLACE = "replace";

    public static final String REGISTRY_DATABASE = "database";
    public static final String REGISTRY_NONE = "none";

    public static final String ACTION_RESUME = "resume";

    public static final String REASON_NOT_FOUND = "NOT_FOUND";
    public static final String REASON_EXPIRED_EVENT = "EXPIRED_EVENT";
    public static final String REASON_DUPLICATE = "DUPLICATE";
    public static final String REASON_STORE_GONE = "STORE_GONE";

    public static final String PROP_SUSPEND_STORE = "SUSPEND_STORE";
    public static final String PROP_SUSPEND_REASON = "SUSPEND_REASON";

    public static final Pattern IDENTIFIER_PATTERN = Pattern.compile("[A-Za-z0-9._:@/-]{1,255}");

    public static final String JSON_SELECTOR = "application/json";
    public static final String XML_SELECTOR = "application/xml";

    public static final long SETTLE_POLL_MILLIS = 10;
    public static final long SETTLE_MARGIN_MILLIS = 1000;
    public static final long SWEEP_FLOOR_MILLIS = 500;
    public static final long SWEEP_CEILING_MILLIS = 5000;
    public static final long SWEEP_DIVISOR = 10;
    public static final long DRAIN_POLL_MILLIS = 200;
    public static final int STRIPES = 64;

    public static final long DEFAULT_POLL_INTERVAL_MILLIS = 200;
    public static final long MIN_POLL_INTERVAL_MILLIS = 10;
    public static final long MAX_POLL_INTERVAL_MILLIS = 60000;

    public static final long DEFAULT_MAX_TRIGGER_BYTES = 1048576;
    public static final long MIN_MAX_TRIGGER_BYTES = 1024;
    public static final long MAX_MAX_TRIGGER_BYTES = 8388608;

    public static final long MAX_STORED_COLUMN_BYTES = 16777215;

    public static final long DEFAULT_DRAIN_TIMEOUT_MILLIS = 60000;
    public static final long MIN_DRAIN_TIMEOUT_MILLIS = 0;
    public static final long MAX_DRAIN_TIMEOUT_MILLIS = 3600000;

    public static final int DEFAULT_DISPATCH_PERMITS = 100;

    public static final int POLL_PAGE = 500;
    public static final int CONTENT_CHUNK = 100;
    public static final int WRITER_BATCH = 500;
    public static final long BATCH_BYTES = 67108864;
    public static final int FOREIGN_TAKES_PER_PASS = 100;
    public static final int STATEMENT_TIMEOUT_SECONDS = 5;
    public static final int NETWORK_TIMEOUT_MILLIS = 10000;
    public static final long CLAIM_WAIT_MILLIS = 10000;
    public static final long WRITER_PAUSE_MILLIS = 1000;
    public static final long POLL_PAUSE_MILLIS = 1000;
    public static final long PROBE_RETRY_MILLIS = 5000;
    public static final long FOREIGN_ENTRY_KEEP_MILLIS = 600000;
    public static final long DEFAULT_WRITE_WAIT_MILLIS = 2000;
    public static final long MIN_WRITE_WAIT_MILLIS = 100;
    public static final long MAX_WRITE_WAIT_MILLIS = 60000;

    public static final String LOG_STORE_INITIALISED =
            "Suspending store [%s] initialised, registry %s, timeout %d ms";
    public static final String MSG_REQUIRED_PARAMETER =
            "Suspending store [%s] parameter [%s] is missing";
    public static final String MSG_POSITIVE_PARAMETER =
            "Suspending store [%s] parameter [%s] must be a positive integer, got [%s]";
    public static final String MSG_NONNEGATIVE_PARAMETER =
            "Suspending store [%s] parameter [%s] must be zero or a positive integer, got [%s]";
    public static final String MSG_INVALID_PARAMETER_VALUE =
            "Suspending store [%s] parameter [%s] must be one of %s, got [%s]";
    public static final String MSG_UNSUPPORTED_PARAMETER =
            "Suspending store [%s] parameter [%s] is not supported on a suspending store";
    public static final String MSG_INVALID_STORE_IDENTIFIER =
            "Suspending store [%s] identifier [%s] with value [%s] is outside the allowed alphabet";
    public static final String MSG_REGISTRY_UNAVAILABLE =
            "Suspending store [%s] cannot use the database registry, %s. The operation is refused";
    public static final String MSG_DUPLICATE_KEY =
            "Suspending store [%s] already holds a flow for key [%s]";
    public static final String LOG_SUSPEND_REFUSED =
            "Suspending store [%s] refused key [%s], %s";
    public static final String MSG_STORE_FULL =
            "Suspending store [%s] is at capacity, %d flows are parked";
    public static final String MSG_STORE_DRAINING =
            "Suspending store [%s] is draining and parks no new flow";
    public static final String MSG_CONTINUATION_REQUIRED =
            "Suspending store [%s] cannot park key [%s], the message has no continuation state";
    public static final String MSG_INVALID_CORRELATION_KEY =
            "Suspending store [%s] cannot read a valid key from property [%s]";
    public static final String LOG_ORPHAN_SEQUENCE =
            "Suspending store [%s] no parked flow for key [%s], reason %s, running %s";
    public static final String LOG_ORPHAN_NO_SEQUENCE =
            "Suspending store [%s] no parked flow for key [%s], reason %s, no sequence to run";
    public static final String LOG_TIMEOUT_SEQUENCE =
            "Suspending store [%s] timed out key [%s] after %d ms, running %s";
    public static final String LOG_DESTROY_SEQUENCE =
            "Suspending store [%s] destroying key [%s], running %s";
    public static final String LOG_DESTROY_FALLBACK =
            "Suspending store [%s] destroying key [%s], no outcome sequence deployed, answering 503";
    public static final String LOG_TIMEOUT_FALLBACK =
            "Suspending store [%s] timed out key [%s], no outcome sequence deployed, answering 503";
    public static final String LOG_DESTROY_CALL_PENDING =
            "Suspending store [%s] outcome sequence [%s] left a non blocking call pending for key [%s], the client may not be answered";
    public static final String LOG_OUTCOME_FAILED =
            "Suspending store [%s] outcome sequence [%s] failed for key [%s]";
    public static final String LOG_RESUME_NO_FAULT_HANDLER =
            "Suspending store [%s] resume of key [%s] failed and no fault handler was found, answering 500";
    public static final String LOG_DISPATCH_INLINE =
            "Suspending store [%s] has no free dispatch permit for key [%s], running inline";
    public static final String LOG_DISPATCH_RETRY =
            "Suspending store [%s] has no free dispatch permit for key [%s], claim put back";
    public static final String LOG_DISPATCH_RETRY_COUNT =
            "Suspending store [%s] put back %d claims, no free dispatch permit";
    public static final String LOG_DESTROY_HANDOFF =
            "Suspending store [%s] handed key [%s] to the destroy path";
    public static final String LOG_CLAIM_UNKNOWN =
            "Suspending store [%s] does not know the outcome of the claim of the callback entry of key [%s], %s, nothing runs without a confirmed claim";
    public static final String LOG_ENTRY_ALREADY_TAKEN =
            "Suspending store [%s] found the callback entry of key [%s] already taken, the flow keeps waiting";
    public static final String LOG_LATE_DESTROY_HANDOFF =
            "Suspending store [%s] handed key [%s] off after the store was destroyed, entry cleaned, no outcome sequence runs";
    public static final String LOG_STORE_DRAINING =
            "Suspending store [%s] draining with %d active flows";
    public static final String LOG_STORE_DRAINED =
            "Suspending store [%s] drain complete";
    public static final String MSG_PROCESSORS_UNSUPPORTED =
            "Suspending store [%s] does not support message producers or consumers, a message processor cannot be attached to it";
    public static final String MSG_ADMIN_OPERATION_UNSUPPORTED =
            "Suspending store [%s] does not support the administrative operation [%s]";
    public static final String LOG_SWEEP_FAILED =
            "Suspending store [%s] sweep failed, %s";
    public static final String LOG_ENTRY_STORE_MISSING =
            "Suspending store [%s] named by a callback entry for key [%s] is not deployed on this node, entry removed";
    public static final String LOG_SEQUENCE_LOOKUP_FAILED =
            "Suspending store [%s] could not look up the sequence [%s] for key [%s], it is treated as not deployed";
    public static final String MSG_PAYLOAD_INSTALL_FAILED =
            "Suspending store could not install the trigger payload for key [%s], %s";
    public static final String LOG_RESPONSE_SEND_FAILED =
            "Suspending store could not send the answer %d to the client, %s";
    public static final String LOG_SERVICES_REGISTERED =
            "Suspend store services registered in group [%s], poll interval %d ms, write wait %d ms";
    public static final String LOG_TABLES_UNAVAILABLE =
            "Suspend store table is missing or unreachable, %s, retrying every %d ms";
    public static final String LOG_INVALID_IDENTITY =
            "Suspend store identifier [%s] with value [%s] is outside the allowed alphabet, the feature stays off";
    public static final String MSG_DATABASE_OPERATION_FAILED =
            "Suspend store database operation failed, %s";
    public static final String LOG_DATABASE_CLEANUP_FAILED =
            "Suspend store could not clean up a database resource after an operation, %s";
    public static final String MSG_STORED_VALUE_TOO_LARGE =
            "Suspend store cannot store a callback of %d bytes in its %s column, the limit is %d bytes";
    public static final String LOG_POLL_FAILED =
            "Suspend store poll failed, %s";
    public static final String LOG_SETUP_FAILED =
            "Suspend store feature setup failed, %s";
    public static final String LOG_SETTING_NOT_NUMERIC =
            "Suspend store key [%s] is not a number, using the default %d";
    public static final String LOG_SETTING_OUT_OF_RANGE =
            "Suspend store key [%s] with value %d is outside %d to %d, using the default %d";
    public static final String MSG_UNSUPPORTED_STORE_ACTION =
            "Store mediator action [%s] is not supported, only resume";
    public static final String MSG_RESUME_REQUIRES_SUSPEND_STORE =
            "Store mediator action resume needs a suspending store, [%s] is not one";
    public static final String MSG_STORE_SEQUENCE_UNSUPPORTED =
            "Store mediator sequence attribute is not supported with the suspending store [%s]";
    public static final String MSG_TRIGGER_CONTENT_TYPE =
            "Callback trigger for key [%s] refused, content type [%s] is not JSON or XML";
    public static final String MSG_TRIGGER_BODY_EMPTY =
            "Callback trigger for key [%s] refused, the body is empty";
    public static final String MSG_TRIGGER_MULTIPLE_ELEMENTS =
            "Callback trigger for key [%s] refused, the body has more than one element";
    public static final String MSG_TRIGGER_READ_FAILED =
            "Callback trigger for key [%s] refused, the body could not be read, %s";
    public static final String MSG_TRIGGER_CHARSET_UNKNOWN =
            "Callback trigger for key [%s] refused, charset [%s] is not known";
    public static final String MSG_TRIGGER_CHARSET_INVALID =
            "Callback trigger for key [%s] refused, the body is not valid in charset [%s]";
    public static final String MSG_TRIGGER_CHARSET_LOST =
            "Callback trigger for key [%s] refused, the text of charset [%s] is lost in the XML form of the JSON body";
    public static final String MSG_TRIGGER_CHARSET_AMBIGUOUS =
            "Callback trigger for key [%s] refused, the content type names charset [%s] but the body reads as UTF-8";
    public static final String MSG_TRIGGER_TOO_LARGE =
            "Callback trigger for key [%s] refused, %d bytes exceed the limit of %d bytes";
    public static final String MSG_TRIGGER_SOAP_FAULT =
            "Callback trigger for key [%s] refused, the body is a SOAP fault";
    public static final String LOG_SHUTDOWN_DRAIN_STARTED =
            "Starting to drain suspended flows before shutdown, bound %d ms";
    public static final String LOG_SHUTDOWN_DRAIN_COMPLETE =
            "Drain of suspended flows complete";
    public static final String LOG_SHUTDOWN_DRAIN_TIMEOUT =
            "Drain of suspended flows ended at the bound";
    public static final String LOG_DRAIN_OBSERVER_FAILED =
            "Drain observer [%s] failed in %s, %s";
    public static final String MSG_WRITE_WAIT_PASSED =
            "the entry was not written within %d ms";
    public static final String MSG_WRITER_STOPPED =
            "the writer is stopped";
    public static final String MSG_CLAIM_WAIT_PASSED =
            "the delete was not confirmed within %d ms";
    public static final String LOG_WRITER_RERUN =
            "Suspend store writer rolled back a transaction of %d statements, %s, running each alone";
    public static final String LOG_WRITER_FAILED =
            "Suspend store writer could not write %d statements, %s";
    public static final String LOG_WRITER_BATCH_OFF =
            "Suspend store writer got the count %d for a delete in a batch, deletes run one by one from now on";
    public static final String MSG_CALLBACK_NOT_KEPT =
            "Suspending store [%s] could not keep the callback for key [%s], %s. The callback is refused";
    public static final String LOG_POLL_NO_PERMIT =
            "Suspend store poll left %d callbacks for the next tick, no free dispatch permit";
    public static final String LOG_CALLBACK_LOST =
            "Suspending store [%s] executor refused the job for key [%s] after its callback entry was deleted, the callback is lost";

    private SuspendConstants() {
    }
}
