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

package org.apache.flink.runtime.rpc.netty;

import org.apache.flink.runtime.rpc.exceptions.HandshakeException;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Tests for {@link ProtocolVersions}. */
class ProtocolVersionsTest {

    @ParameterizedTest
    @CsvSource({
        "1, 1, 1, 1, 1",
        "1, 3, 2, 5, 3",
        "2, 5, 1, 3, 3",
        "1, 7, 3, 4, 4",
        "3, 4, 1, 7, 4",
        "1, 2, 2, 3, 2"
    })
    void overlappingRangesUseTheHighestCommonVersion(
            int min, int max, int peerMin, int peerMax, int expected) throws Exception {
        assertThat(
                        new ProtocolVersions(min, max)
                                .negotiate(new ProtocolVersions(peerMin, peerMax), "the peer"))
                .isEqualTo(expected);
    }

    @Test
    void disjointRangesFailAndNameBothRanges() {
        assertThatThrownBy(
                        () ->
                                new ProtocolVersions(1, 2)
                                        .negotiate(new ProtocolVersions(3, 5), "the peer"))
                .isInstanceOf(HandshakeException.class)
                .hasMessageContaining("this side speaks versions 1 to 2")
                .hasMessageContaining("the peer speaks versions 3 to 5");
        assertThatThrownBy(
                        () ->
                                new ProtocolVersions(4, 4)
                                        .negotiate(new ProtocolVersions(1, 3), "the peer"))
                .isInstanceOf(HandshakeException.class)
                .hasMessageContaining("this side speaks versions 4 to 4")
                .hasMessageContaining("the peer speaks versions 1 to 3");
    }

    @Test
    void rangeSurvivesTheWire() throws Exception {
        final ProtocolVersions versions =
                ProtocolVersions.fromBytes(new ProtocolVersions(2, 9).toBytes());
        assertThat(versions.min).isEqualTo(2);
        assertThat(versions.max).isEqualTo(9);
    }

    @Test
    void malformedAnnouncementsAreRejected() {
        assertThatThrownBy(() -> ProtocolVersions.fromBytes(new byte[4]))
                .isInstanceOf(HandshakeException.class);
        assertThatThrownBy(() -> ProtocolVersions.fromBytes(RawPeer.versions(3, 2)))
                .isInstanceOf(HandshakeException.class);
    }
}
