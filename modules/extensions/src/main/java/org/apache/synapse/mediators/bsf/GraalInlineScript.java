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

package org.apache.synapse.mediators.bsf;

import org.apache.synapse.mediators.bsf.access.control.AccessControlUtils;
import org.apache.synapse.script.access.AccessControlConfig;
import org.graalvm.polyglot.Context;
import org.graalvm.polyglot.Engine;
import org.graalvm.polyglot.PolyglotException;
import org.graalvm.polyglot.Source;

import javax.script.ScriptException;

import static org.apache.synapse.mediators.bsf.ScriptMediatorConstants.MC_VAR_NAME;

/**
 * The source, engine and context configuration used to run an inline GraalJS script.
 * <p/>
 * The GraalVM polyglot types are kept in this class, and out of {@link ScriptMediator}, so that the script mediator
 * still loads in a runtime that does not ship GraalVM, such as one that runs JavaScript with Rhino. This class is
 * only loaded when an inline GraalJS script is initialised.
 */
final class GraalInlineScript {

    private final Source source;
    /**
     * Contexts sharing an engine must share the same host access configuration, so the builder is created once.
     */
    private final Engine engine;
    private final Context.Builder contextBuilder;

    GraalInlineScript(String scriptSourceCode, AccessControlConfig classAccessControlConfig) {
        this.source = Source.create("js", scriptSourceCode);
        this.engine = Engine.newBuilder().allowExperimentalOptions(true).build();
        this.contextBuilder = AccessControlUtils.createSecureGraalContext(classAccessControlConfig).engine(engine);
    }

    /**
     * Creates a fresh polyglot context on the engine of this script.
     *
     * @return a new context
     */
    Context newContext() {
        return contextBuilder.build();
    }

    /**
     * Runs the script in the given context with mc bound to the given value.
     *
     * @param context    context created by {@link #newContext()}
     * @param mcVariable value bound to mc
     * @return the script return value
     * @throws ScriptException for any errors when running the script
     */
    Object eval(Context context, Object mcVariable) throws ScriptException {
        try {
            context.eval("js", "this").putMember(MC_VAR_NAME, mcVariable);
            return context.eval(source).as(Object.class);
        } catch (PolyglotException e) {
            throw new ScriptException(e);
        }
    }
}
