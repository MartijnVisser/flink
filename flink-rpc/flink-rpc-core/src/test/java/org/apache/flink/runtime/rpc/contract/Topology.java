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

package org.apache.flink.runtime.rpc.contract;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/** The kinds of connection between a caller and an endpoint in the {@link RpcContractTestSuite}. */
public enum Topology {
    /** One service which is only reachable locally. */
    LOCAL,
    /** One remotely reachable service which talks to itself. */
    SELF,
    /** Two remotely reachable services. */
    REMOTE,
    /** Two remotely reachable services which also serialize local invocations. */
    REMOTE_FORCED_SERIALIZATION;

    /** Runs a test once per topology. */
    @Target(ElementType.METHOD)
    @Retention(RetentionPolicy.RUNTIME)
    @ParameterizedTest
    @EnumSource(Topology.class)
    public @interface All {}

    /** Runs a test once per topology in which caller and endpoint share a service. */
    @Target(ElementType.METHOD)
    @Retention(RetentionPolicy.RUNTIME)
    @ParameterizedTest
    @EnumSource(
            value = Topology.class,
            names = {"LOCAL", "SELF"})
    public @interface SameService {}

    /** Runs a test once per topology in which caller and endpoint use different services. */
    @Target(ElementType.METHOD)
    @Retention(RetentionPolicy.RUNTIME)
    @ParameterizedTest
    @EnumSource(
            value = Topology.class,
            names = {"REMOTE", "REMOTE_FORCED_SERIALIZATION"})
    public @interface TwoServices {}

    /** Runs a test for a local service and for two remotely reachable services. */
    @Target(ElementType.METHOD)
    @Retention(RetentionPolicy.RUNTIME)
    @ParameterizedTest
    @EnumSource(
            value = Topology.class,
            names = {"LOCAL", "REMOTE"})
    public @interface LocalAndRemote {}
}
