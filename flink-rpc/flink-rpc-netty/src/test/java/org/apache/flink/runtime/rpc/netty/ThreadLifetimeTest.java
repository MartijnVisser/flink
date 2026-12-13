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

import org.apache.flink.configuration.Configuration;
import org.apache.flink.configuration.IllegalConfigurationException;
import org.apache.flink.core.testutils.CommonTestUtils;
import org.apache.flink.runtime.rpc.netty.NettyRpcTestUtils.EchoEndpoint;
import org.apache.flink.runtime.rpc.netty.NettyRpcTestUtils.EchoGateway;

import org.junit.jupiter.api.Test;

import java.io.BufferedReader;
import java.io.File;
import java.io.IOException;
import java.io.InputStreamReader;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Tests that the threads of an RPC service keep a JVM alive while the service runs, and that
 * closing the service ends them.
 */
class ThreadLifetimeTest {

    private static final String STARTED = "RPC service started";

    @Test
    void threadsOfARemoteServiceAreNotDaemonsAndEndWithTheService() throws Exception {
        final String name = "remote-lifetime";
        final NettyRpcService service =
                NettyRpcTestUtils.startRemoteService(new Configuration(), name);
        final NettyRpcService caller =
                NettyRpcTestUtils.startRemoteService(new Configuration(), name);
        final EchoEndpoint endpoint = new EchoEndpoint(service, "echo");
        endpoint.start();
        final EchoGateway gateway =
                caller.connect(endpoint.getAddress(), EchoGateway.class).get(30, TimeUnit.SECONDS);
        assertThat(gateway.echo("up").get(30, TimeUnit.SECONDS)).isEqualTo("up");

        final List<Thread> threads = liveThreads(name);
        assertThat(threads).noneMatch(Thread::isDaemon);
        assertThat(threads)
                .extracting(Thread::getName)
                .anyMatch(thread -> thread.startsWith(name + "-rpc-dispatcher"))
                .anyMatch(thread -> thread.startsWith(name + "-rpc-io"))
                .anyMatch(thread -> thread.startsWith(name + "-rpc-timer"));

        caller.closeAsync().get(30, TimeUnit.SECONDS);
        service.closeAsync().get(30, TimeUnit.SECONDS);

        waitUntilNoThreadIsLeft(name);
    }

    @Test
    void idleLocalServiceHasAThreadThatIsNotADaemonUntilItStops() throws Exception {
        final String name = "local-lifetime";
        final NettyRpcService service = NettyRpcTestUtils.startLocalService(name);

        assertThat(liveThreads(name)).isNotEmpty().noneMatch(Thread::isDaemon);

        service.closeAsync().get(30, TimeUnit.SECONDS);

        waitUntilNoThreadIsLeft(name);
    }

    @Test
    void serviceThatFailsToStartLeavesNoThreadAndNoPortBehind() throws Exception {
        final String name = "failed-start";
        final int port;
        try (ServerSocket socket = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            port = socket.getLocalPort();
        }

        // the port is bound before the address is found not to be a host name
        assertThatThrownBy(
                        () ->
                                new NettyRpcSystem()
                                        .remoteServiceBuilder(
                                                new Configuration(),
                                                "localhost.",
                                                String.valueOf(port))
                                        .withBindAddress("localhost")
                                        .withComponentName(name)
                                        .createAndStart())
                .isInstanceOf(IllegalConfigurationException.class);

        waitUntilNoThreadIsLeft(name);
        CommonTestUtils.waitUtil(
                () -> canBind(port),
                Duration.ofSeconds(30),
                "The port of the service that failed to start is still bound.");
    }

    private static boolean canBind(int port) {
        try (ServerSocket socket = new ServerSocket(port, 1, InetAddress.getLoopbackAddress())) {
            return true;
        } catch (IOException e) {
            return false;
        }
    }

    @Test
    void jvmStaysAliveWhileTheServiceRuns() throws Exception {
        final Process jvm = startJvm("run");
        try {
            // without a thread that is not a daemon the JVM is gone right after its main method
            assertThat(jvm.waitFor(3, TimeUnit.SECONDS)).isFalse();
        } finally {
            jvm.destroyForcibly();
        }
    }

    @Test
    void jvmExitsOnceTheServiceIsClosed() throws Exception {
        final Process jvm = startJvm("close");
        try {
            assertThat(jvm.waitFor(60, TimeUnit.SECONDS)).isTrue();
            assertThat(jvm.exitValue()).isZero();
        } finally {
            jvm.destroyForcibly();
        }
    }

    /** Starts a JVM that runs {@link ServiceProgram}, and waits until its service is up. */
    private static Process startJvm(String mode) throws Exception {
        final Process jvm =
                new ProcessBuilder(
                                System.getProperty("java.home")
                                        + File.separator
                                        + "bin"
                                        + File.separator
                                        + "java",
                                "-cp",
                                System.getProperty("java.class.path"),
                                ServiceProgram.class.getName(),
                                mode)
                        .redirectErrorStream(true)
                        .start();
        final BufferedReader output =
                new BufferedReader(
                        new InputStreamReader(jvm.getInputStream(), StandardCharsets.UTF_8));
        String line;
        while ((line = output.readLine()) != null) {
            if (line.equals(STARTED)) {
                return jvm;
            }
        }
        jvm.destroyForcibly();
        throw new AssertionError("The JVM ended before its RPC service was up.");
    }

    private static List<Thread> liveThreads(String componentName) {
        return Thread.getAllStackTraces().keySet().stream()
                .filter(Thread::isAlive)
                .filter(thread -> thread.getName().startsWith(componentName + "-rpc-"))
                .collect(Collectors.toList());
    }

    private static void waitUntilNoThreadIsLeft(String componentName) throws Exception {
        CommonTestUtils.waitUtil(
                () -> liveThreads(componentName).isEmpty(),
                Duration.ofSeconds(30),
                "Threads of the closed RPC service are still alive.");
    }

    /** Starts a remotely reachable RPC service and returns from {@code main}. */
    public static final class ServiceProgram {

        public static void main(String[] args) throws Exception {
            final NettyRpcService service = NettyRpcTestUtils.startRemoteService();
            new EchoEndpoint(service, "echo").start();
            System.out.println(STARTED);
            if (args[0].equals("close")) {
                // not waited for: the JVM has to outlive main until the service is closed
                service.closeAsync();
            }
        }
    }
}
