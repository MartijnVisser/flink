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

import java.util.Map;

import static java.util.Map.entry;

/**
 * Tests of the RPC contract suite that the Pekko RPC system fails, with how it fails. {@code M-NN}
 * names the entry of the catalogue of RPC failure modes that the test covers.
 */
final class PekkoContractGaps {

    static final Map<String, String> GAPS =
            Map.ofEntries(
                    entry(
                            "Connection.failedConnectIsNotCached",
                            "a connect right after a failed connect to the same address fails as well"),
                    entry(
                            "Connection.connectAfterPeerRestartSucceeds",
                            "a connect to a peer that restarted on the same address fails for a while"),
                    entry(
                            "FrameSize.oversizedRequestFailsExplicitlyWithinOneSecond",
                            "an oversized request is dropped; the caller sees its ask time out"),
                    entry(
                            "Addresses.dialledAddressDiffersFromAdvertisedAddress",
                            "M-53, the dialled address must equal the server's own address"),
                    entry(
                            "Addresses.unusualHostNameRoundTripsThroughRpcUrl",
                            "M-54, the address parser rejects some valid host names"),
                    entry(
                            "ErrorReporting.oversizedFireAndForgetCallIsReported",
                            "M-68, an oversized fire-and-forget call is lost without a signal"),
                    entry(
                            "ErrorReporting.undeserializableArgumentFailsTheCallExplicitly",
                            "M-17, an undeserializable request is dropped; the caller sees a timeout"),
                    entry(
                            "ErrorReporting.undeserializableFailureCauseFailsTheCallExplicitly",
                            "M-17, an undeserializable failure cause is dropped; the caller sees a timeout"),
                    entry(
                            "Isolation.connectToBlockedEndpointCompletes",
                            "M-50, a connect waits for an endpoint whose main thread is blocked"),
                    entry(
                            "Isolation.servicesConnectingToEachOtherAtTheSameInstantBothSucceed",
                            "M-24, fails in some runs when both services connect at once"),
                    entry(
                            "Isolation.slowArgumentSerializationDoesNotDelayOtherCalls",
                            "M-49, slow serialization of one call's arguments delays other calls"),
                    entry(
                            "Shutdown.endpointClosedRightBeforeItsServiceTerminates",
                            "times out; not analysed"),
                    entry(
                            "TransportSecurity.disjointProtocolsFailWithHandshakeException",
                            "M-62, a failed TLS handshake is not reported as a HandshakeException"),
                    entry(
                            "TransportSecurity.keystorePasswordWithSpecialCharactersWorks",
                            "M-63, special characters in the keystore password break the SSL setup"));

    private PekkoContractGaps() {}
}
