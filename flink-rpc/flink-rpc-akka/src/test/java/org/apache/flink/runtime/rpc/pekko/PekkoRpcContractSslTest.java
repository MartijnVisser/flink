/*
 * Licensed to the Apache Software Foundation (ASF) under one
 * or more contributor license agreements.  See the NOTICE file
 * distributed with this work for additional information
 * regarding copyright ownership.  The ASF licenses this file
 * to you under the Apache License, Version 2.0 (the
 * "License"); you may not use this file except in compliance
 * with the License.  You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package org.apache.flink.runtime.rpc.pekko;

import org.apache.flink.configuration.Configuration;
import org.apache.flink.runtime.rpc.RpcSystem;
import org.apache.flink.runtime.rpc.contract.RpcContractTestSuite;
import org.apache.flink.runtime.rpc.contract.SslTestUtils;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.Map;

/** Runs the RPC contract tests against the Pekko RPC system with internal mutual SSL. */
class PekkoRpcContractSslTest extends RpcContractTestSuite {

    private static Path keystore;

    @BeforeAll
    static void generateKeystore(@TempDir Path temporaryFolder) throws Exception {
        keystore = SslTestUtils.generateInternalKeystore(temporaryFolder, "internal.keystore");
    }

    @Override
    protected RpcSystem createRpcSystem() {
        return new PekkoRpcSystem();
    }

    @Override
    protected Map<String, String> knownGaps() {
        return PekkoContractGaps.GAPS;
    }

    @Override
    protected Configuration baseConfiguration() {
        return SslTestUtils.internalSslConfiguration(keystore, keystore);
    }
}
