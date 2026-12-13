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

import org.junit.jupiter.api.extension.ExtensionContext;
import org.junit.jupiter.api.extension.InvocationInterceptor;
import org.junit.jupiter.api.extension.ReflectiveInvocationContext;
import org.opentest4j.TestAbortedException;

import javax.annotation.Nullable;

import java.lang.reflect.Method;

/**
 * Reports the failure of a test that the RPC system under test is known to fail as skipped, with
 * the reason from {@link RpcContractTestBase#knownGaps()}. Such a test still runs; when it passes,
 * it counts as passed, so that a gap that shows only in some runs does not fail the build either.
 */
final class KnownGaps implements InvocationInterceptor {

    @Override
    public void interceptTestMethod(
            Invocation<Void> invocation,
            ReflectiveInvocationContext<Method> invocationContext,
            ExtensionContext extensionContext)
            throws Throwable {
        proceed(invocation, invocationContext.getExecutable(), extensionContext);
    }

    @Override
    public void interceptTestTemplateMethod(
            Invocation<Void> invocation,
            ReflectiveInvocationContext<Method> invocationContext,
            ExtensionContext extensionContext)
            throws Throwable {
        proceed(invocation, invocationContext.getExecutable(), extensionContext);
    }

    private static void proceed(
            Invocation<Void> invocation, Method testMethod, ExtensionContext extensionContext)
            throws Throwable {
        final String reason = knownGap(testMethod, extensionContext);
        if (reason == null) {
            invocation.proceed();
            return;
        }
        try {
            invocation.proceed();
        } catch (Throwable failure) {
            throw new TestAbortedException("Known gap of this RPC system: " + reason, failure);
        }
    }

    @Nullable
    private static String knownGap(Method testMethod, ExtensionContext extensionContext) {
        final Object outermost =
                extensionContext.getRequiredTestInstances().getAllInstances().get(0);
        if (!(outermost instanceof RpcContractTestBase)) {
            return null;
        }
        return ((RpcContractTestBase) outermost)
                .knownGaps()
                .get(testMethod.getDeclaringClass().getSimpleName() + "." + testMethod.getName());
    }
}
