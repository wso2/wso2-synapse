/*
 *  Copyright (c) 2026, WSO2 LLC. (http://www.wso2.org) All Rights Reserved.
 *
 *  WSO2 LLC. licenses this file to you under the Apache License,
 *  Version 2.0 (the "License"); you may not use this file except
 *  in compliance with the License.
 *  You may obtain a copy of the License at
 *
 *  http://www.apache.org/licenses/LICENSE-2.0
 *
 *  Unless required by applicable law or agreed to in writing,
 *  software distributed under the License is distributed on an
 *  "AS IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY
 *  KIND, either express or implied. See the License for the
 *  specific language governing permissions and limitations
 *  under the License.
 */

package org.apache.synapse.message.store.impl.suspend;

import java.util.List;

public interface CallbackTable {

    Transaction begin() throws SuspendRegistryException;

    long highestId() throws SuspendRegistryException;

    List<OpenEntry> readOpen(long afterId) throws SuspendRegistryException;

    List<TriggerRecord> readContent(List<Long> ids) throws SuspendRegistryException;

    interface Transaction {

        void insertAll(List<TriggerRecord> records) throws SuspendRegistryException;

        int delete(long id) throws SuspendRegistryException;

        int[] deleteAll(List<Long> ids) throws SuspendRegistryException;

        void commit() throws SuspendRegistryException;

        /**
         * Ends the transaction and gives its connection back. It is called once, after a commit or after a
         * failure. It returns true only when the outcome is known: the commit went through, or the rollback
         * of a failed transaction is confirmed. It returns false when the outcome is not known. The writer
         * runs the statements of a failed transaction again only when this returns true, and counts an
         * unchecked exception from it as false.
         *
         * @return true after a commit or a confirmed rollback, false when the outcome is not known
         */
        boolean end();
    }
}
