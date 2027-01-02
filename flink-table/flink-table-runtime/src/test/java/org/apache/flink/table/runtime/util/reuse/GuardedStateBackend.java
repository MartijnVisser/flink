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

package org.apache.flink.table.runtime.util.reuse;

import org.apache.flink.api.common.state.ListState;
import org.apache.flink.api.common.state.MapState;
import org.apache.flink.api.common.state.State;
import org.apache.flink.api.common.state.ValueState;
import org.apache.flink.runtime.state.CheckpointableKeyedStateBackend;
import org.apache.flink.runtime.state.OperatorStateBackend;
import org.apache.flink.table.data.binary.BinaryRowData;
import org.apache.flink.table.runtime.util.reuse.ObjectReuseViolationException.ViolationType;
import org.apache.flink.table.runtime.util.reuse.ReuseTraceRecorder.GuardMode;

import javax.annotation.Nullable;

import java.lang.reflect.InvocationHandler;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.IdentityHashMap;
import java.util.Iterator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;

/**
 * Dynamic proxy wrapper around {@link CheckpointableKeyedStateBackend} and {@link
 * OperatorStateBackend} that preserves internal Flink state interfaces while checking for aliasing
 * against active or retired input rows and verifying stored digests across reads, snapshots, and
 * close.
 */
public final class GuardedStateBackend {

    private GuardedStateBackend() {}

    /** Tracked reference + structural digest of an object stored in heap/operator state. */
    private static final class StoredDigest {
        private final String attributionKey;
        private final String stateName;
        private final Object reference;
        private volatile long expectedDigest;

        StoredDigest(String attributionKey, String stateName, Object reference) {
            this.attributionKey = attributionKey;
            this.stateName = stateName;
            this.reference = reference;
            this.expectedDigest = RowDataDeepDigest.digestObject(reference);
        }

        void refresh() {
            this.expectedDigest = RowDataDeepDigest.digestObject(reference);
        }

        void verify(String fallbackOperatorKey, ReuseTraceRecorder recorder, String phase) {
            long current = RowDataDeepDigest.digestObject(reference);
            if (current != expectedDigest) {
                expectedDigest = current;
                recorder.recordViolation(
                        ViolationType.OVERWRITE_AFTER_RETURN,
                        attributionKey != null ? attributionKey : fallbackOperatorKey,
                        "Mutated state-resident object in '"
                                + stateName
                                + "' after storing ("
                                + phase
                                + ")");
            }
        }
    }

    private static boolean isSerializingStateBackend(Object backend) {
        String className = backend.getClass().getName();
        return className.contains("RocksDB") || className.contains("ForSt");
    }

    @SuppressWarnings("unchecked")
    public static <K> CheckpointableKeyedStateBackend<K> wrapKeyed(
            String operatorIdentifier,
            CheckpointableKeyedStateBackend<K> delegate,
            ReuseTraceRecorder recorder) {
        if (delegate == null
                || recorder.getMode() == GuardMode.OFF
                || isSerializingStateBackend(delegate)) {
            return delegate;
        }
        List<Map<Object, StoredDigest>> allTrackedValueMaps = new ArrayList<>();
        Map<Object, StoredDigest> trackedKeys = new IdentityHashMap<>();
        Map<State, State> wrappedStates = new IdentityHashMap<>();

        InvocationHandler handler =
                (proxy, method, args) -> {
                    String m = method.getName();
                    if ("setCurrentKey".equals(m)
                            || "setCurrentKeyAndKeyGroup".equals(m)
                            || "setCurrentKeyForStateAccess".equals(m)
                            || "moveToNextKey".equals(m)) {
                        synchronized (trackedKeys) {
                            verifyAll(trackedKeys, operatorIdentifier, recorder, m);
                        }
                        return invokeUnwrapped(method, delegate, args);
                    }
                    if ("getPartitionedState".equals(m)
                            || "createOrUpdateInternalState".equals(m)) {
                        Object rawState = invokeUnwrapped(method, delegate, args);
                        if (!(rawState instanceof State)) {
                            return rawState;
                        }
                        synchronized (wrappedStates) {
                            return wrappedStates.computeIfAbsent(
                                    (State) rawState,
                                    st -> {
                                        Map<Object, StoredDigest> perStateValues =
                                                new IdentityHashMap<>();
                                        synchronized (allTrackedValueMaps) {
                                            allTrackedValueMaps.add(perStateValues);
                                        }
                                        return wrapStateInstance(
                                                operatorIdentifier,
                                                describeStateArgs(args),
                                                st,
                                                delegate::getCurrentKey,
                                                perStateValues,
                                                trackedKeys,
                                                recorder);
                                    });
                        }
                    }
                    if ("snapshot".equals(m)) {
                        synchronized (trackedKeys) {
                            verifyAll(trackedKeys, operatorIdentifier, recorder, m);
                        }
                        verifyAllStateMaps(allTrackedValueMaps, operatorIdentifier, recorder, m);
                        return invokeUnwrapped(method, delegate, args);
                    }
                    if ("close".equals(m) || "dispose".equals(m)) {
                        Throwable verifyError = null;
                        try {
                            synchronized (trackedKeys) {
                                verifyAll(trackedKeys, operatorIdentifier, recorder, m);
                            }
                            verifyAllStateMaps(
                                    allTrackedValueMaps, operatorIdentifier, recorder, m);
                        } catch (Throwable t) {
                            verifyError = t;
                        }
                        Object res = invokeUnwrapped(method, delegate, args);
                        if (verifyError != null) {
                            throw verifyError;
                        }
                        return res;
                    }
                    return invokeUnwrapped(method, delegate, args);
                };

        Class<?>[] interfaces =
                collectAllInterfaces(delegate.getClass(), CheckpointableKeyedStateBackend.class);
        return (CheckpointableKeyedStateBackend<K>)
                Proxy.newProxyInstance(delegate.getClass().getClassLoader(), interfaces, handler);
    }

    public static OperatorStateBackend wrapOperator(
            String operatorIdentifier, OperatorStateBackend delegate, ReuseTraceRecorder recorder) {
        if (delegate == null || recorder.getMode() == GuardMode.OFF) {
            return delegate;
        }
        Map<Object, StoredDigest> trackedValues = new IdentityHashMap<>();
        Map<Object, StoredDigest> unusedKeys = new IdentityHashMap<>();
        Map<State, State> wrappedStates = new IdentityHashMap<>();

        InvocationHandler handler =
                (proxy, method, args) -> {
                    String m = method.getName();
                    if ("getListState".equals(m) || "getUnionListState".equals(m)) {
                        Object rawState = invokeUnwrapped(method, delegate, args);
                        if (!(rawState instanceof State)) {
                            return rawState;
                        }
                        synchronized (wrappedStates) {
                            return wrappedStates.computeIfAbsent(
                                    (State) rawState,
                                    st ->
                                            wrapStateInstance(
                                                    operatorIdentifier,
                                                    describeStateArgs(args),
                                                    st,
                                                    () -> null,
                                                    trackedValues,
                                                    unusedKeys,
                                                    recorder));
                        }
                    }
                    if ("snapshot".equals(m)) {
                        synchronized (trackedValues) {
                            verifyAll(trackedValues, operatorIdentifier, recorder, m);
                        }
                        return invokeUnwrapped(method, delegate, args);
                    }
                    if ("close".equals(m) || "dispose".equals(m)) {
                        Throwable verifyError = null;
                        try {
                            synchronized (trackedValues) {
                                verifyAll(trackedValues, operatorIdentifier, recorder, m);
                            }
                        } catch (Throwable t) {
                            verifyError = t;
                        }
                        Object res = invokeUnwrapped(method, delegate, args);
                        if (verifyError != null) {
                            throw verifyError;
                        }
                        return res;
                    }
                    return invokeUnwrapped(method, delegate, args);
                };

        Class<?>[] interfaces =
                collectAllInterfaces(delegate.getClass(), OperatorStateBackend.class);
        return (OperatorStateBackend)
                Proxy.newProxyInstance(delegate.getClass().getClassLoader(), interfaces, handler);
    }

    private static State wrapStateInstance(
            String operatorKey,
            String stateName,
            State rawState,
            Supplier<Object> currentKeySupplier,
            Map<Object, StoredDigest> trackedValues,
            Map<Object, StoredDigest> trackedKeys,
            ReuseTraceRecorder recorder) {
        if (!(rawState instanceof ValueState
                || rawState instanceof ListState
                || rawState instanceof MapState)) {
            return rawState;
        }

        // Map key/namespace-scoped tracked value set so clear()/update() replaces outdated entries
        Map<Object, List<Object>> valuesByScope = new ConcurrentHashMap<>();
        final Object[] currentNamespace = new Object[] {"DEFAULT_NS"};

        InvocationHandler handler =
                (proxy, method, args) -> {
                    String m = method.getName();
                    if ("setCurrentNamespace".equals(m) && args != null && args.length == 1) {
                        currentNamespace[0] = args[0] == null ? "NULL_NS" : args[0];
                        return invokeUnwrapped(method, rawState, args);
                    }
                    if ("value".equals(m)
                            || "get".equals(m)
                            || "contains".equals(m)
                            || "isEmpty".equals(m)
                            || "keys".equals(m)
                            || "values".equals(m)) {
                        GuardedReuseOutput.verifyActiveParentFrames(
                                recorder, "state-read:" + stateName + "." + m);
                        synchronized (trackedKeys) {
                            verifyAll(trackedKeys, operatorKey, recorder, "state-read:" + m);
                        }
                        synchronized (trackedValues) {
                            verifyAll(trackedValues, operatorKey, recorder, "state-read:" + m);
                        }
                        return invokeUnwrapped(method, rawState, args);
                    }
                    if ("entries".equals(m) || "iterator".equals(m)) {
                        GuardedReuseOutput.verifyActiveParentFrames(
                                recorder, "state-iter:" + stateName + "." + m);
                        synchronized (trackedValues) {
                            verifyAll(trackedValues, operatorKey, recorder, "state-iter:" + m);
                        }
                        Object res = invokeUnwrapped(method, rawState, args);
                        if ("entries".equals(m) && res instanceof Iterable<?>) {
                            return wrapEntryIterable(
                                    (Iterable<?>) res,
                                    operatorKey,
                                    stateName,
                                    trackedValues,
                                    recorder);
                        }
                        if ("iterator".equals(m) && res instanceof Iterator<?>) {
                            return wrapEntryIterator(
                                    (Iterator<?>) res,
                                    operatorKey,
                                    stateName,
                                    trackedValues,
                                    recorder);
                        }
                        return res;
                    }
                    if ("clear".equals(m)) {
                        Object scope = buildScope(currentKeySupplier.get(), currentNamespace[0]);
                        List<Object> removed = valuesByScope.remove(scope);
                        if (removed != null) {
                            synchronized (trackedValues) {
                                for (Object r : removed) {
                                    trackedValues.remove(r);
                                }
                            }
                        }
                        return invokeUnwrapped(method, rawState, args);
                    }
                    if ("remove".equals(m) && args != null && args.length == 1) {
                        Object existing =
                                rawState instanceof MapState
                                        ? ((MapState<?, ?>) rawState).get(castUnchecked(args[0]))
                                        : null;
                        if (existing != null) {
                            synchronized (trackedValues) {
                                trackedValues.remove(existing);
                            }
                        }
                        return invokeUnwrapped(method, rawState, args);
                    }
                    if ("update".equals(m) && args != null && args.length == 1) {
                        Object scope = buildScope(currentKeySupplier.get(), currentNamespace[0]);
                        List<Object> oldList = valuesByScope.remove(scope);
                        if (oldList != null) {
                            synchronized (trackedValues) {
                                for (Object o : oldList) {
                                    trackedValues.remove(o);
                                }
                            }
                        }
                        trackCurrentKey(
                                operatorKey, currentKeySupplier.get(), stateName, trackedKeys);
                        if (args[0] instanceof List<?>) {
                            List<Object> newTracked = new ArrayList<>();
                            for (Object item : (List<?>) args[0]) {
                                checkAndTrackStoredValue(
                                        operatorKey,
                                        stateName,
                                        item,
                                        trackedValues,
                                        newTracked,
                                        recorder);
                            }
                            valuesByScope.put(scope, newTracked);
                        } else if (args[0] != null) {
                            List<Object> newTracked = new ArrayList<>(1);
                            checkAndTrackStoredValue(
                                    operatorKey,
                                    stateName,
                                    args[0],
                                    trackedValues,
                                    newTracked,
                                    recorder);
                            valuesByScope.put(scope, newTracked);
                        }
                        return invokeUnwrapped(method, rawState, args);
                    }
                    if ("add".equals(m) && args != null && args.length == 1) {
                        Object scope = buildScope(currentKeySupplier.get(), currentNamespace[0]);
                        trackCurrentKey(
                                operatorKey, currentKeySupplier.get(), stateName, trackedKeys);
                        List<Object> scopeList =
                                valuesByScope.computeIfAbsent(scope, ignored -> new ArrayList<>());
                        checkAndTrackStoredValue(
                                operatorKey,
                                stateName,
                                args[0],
                                trackedValues,
                                scopeList,
                                recorder);
                        return invokeUnwrapped(method, rawState, args);
                    }
                    if ("addAll".equals(m)
                            && args != null
                            && args.length == 1
                            && args[0] instanceof List<?>) {
                        Object scope = buildScope(currentKeySupplier.get(), currentNamespace[0]);
                        trackCurrentKey(
                                operatorKey, currentKeySupplier.get(), stateName, trackedKeys);
                        List<Object> scopeList =
                                valuesByScope.computeIfAbsent(scope, ignored -> new ArrayList<>());
                        for (Object item : (List<?>) args[0]) {
                            checkAndTrackStoredValue(
                                    operatorKey,
                                    stateName,
                                    item,
                                    trackedValues,
                                    scopeList,
                                    recorder);
                        }
                        return invokeUnwrapped(method, rawState, args);
                    }
                    if ("put".equals(m) && args != null && args.length == 2) {
                        Object scope = buildScope(currentKeySupplier.get(), currentNamespace[0]);
                        trackCurrentKey(
                                operatorKey, currentKeySupplier.get(), stateName, trackedKeys);
                        List<Object> scopeList =
                                valuesByScope.computeIfAbsent(scope, ignored -> new ArrayList<>());
                        checkAndTrackStoredValue(
                                operatorKey,
                                stateName + "(mapKey)",
                                args[0],
                                trackedValues,
                                scopeList,
                                recorder);
                        checkAndTrackStoredValue(
                                operatorKey,
                                stateName + "(mapVal)",
                                args[1],
                                trackedValues,
                                scopeList,
                                recorder);
                        return invokeUnwrapped(method, rawState, args);
                    }
                    if ("putAll".equals(m)
                            && args != null
                            && args.length == 1
                            && args[0] instanceof Map<?, ?>) {
                        Object scope = buildScope(currentKeySupplier.get(), currentNamespace[0]);
                        trackCurrentKey(
                                operatorKey, currentKeySupplier.get(), stateName, trackedKeys);
                        List<Object> scopeList =
                                valuesByScope.computeIfAbsent(scope, ignored -> new ArrayList<>());
                        for (Map.Entry<?, ?> entry : ((Map<?, ?>) args[0]).entrySet()) {
                            checkAndTrackStoredValue(
                                    operatorKey,
                                    stateName + "(mapKey)",
                                    entry.getKey(),
                                    trackedValues,
                                    scopeList,
                                    recorder);
                            checkAndTrackStoredValue(
                                    operatorKey,
                                    stateName + "(mapVal)",
                                    entry.getValue(),
                                    trackedValues,
                                    scopeList,
                                    recorder);
                        }
                        return invokeUnwrapped(method, rawState, args);
                    }
                    return invokeUnwrapped(method, rawState, args);
                };

        Class<?>[] interfaces = collectAllInterfaces(rawState.getClass(), State.class);
        return (State)
                Proxy.newProxyInstance(rawState.getClass().getClassLoader(), interfaces, handler);
    }

    private static Iterable<Object> wrapEntryIterable(
            Iterable<?> delegate,
            String operatorKey,
            String stateName,
            Map<Object, StoredDigest> trackedValues,
            ReuseTraceRecorder recorder) {
        return () ->
                wrapEntryIterator(
                        delegate.iterator(), operatorKey, stateName, trackedValues, recorder);
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    private static Iterator<Object> wrapEntryIterator(
            Iterator<?> delegate,
            String operatorKey,
            String stateName,
            Map<Object, StoredDigest> trackedValues,
            ReuseTraceRecorder recorder) {
        return new Iterator<Object>() {
            @Override
            public boolean hasNext() {
                return delegate.hasNext();
            }

            @Override
            public Object next() {
                Object next = delegate.next();
                if (!(next instanceof Map.Entry<?, ?>)) {
                    return next;
                }
                Map.Entry rawEntry = (Map.Entry) next;
                return new Map.Entry() {
                    @Override
                    public Object getKey() {
                        return rawEntry.getKey();
                    }

                    @Override
                    public Object getValue() {
                        return rawEntry.getValue();
                    }

                    @Override
                    public Object setValue(Object value) {
                        Object prev = rawEntry.getValue();
                        synchronized (trackedValues) {
                            if (prev != null) {
                                trackedValues.remove(prev);
                            }
                            if (value != null) {
                                trackedValues.put(
                                        value,
                                        new StoredDigest(
                                                GuardedReuseOutput.currentActiveOperatorKey(
                                                        operatorKey),
                                                stateName + "(mapVal)",
                                                value));
                            }
                        }
                        checkAliasingOnly(
                                operatorKey, stateName + "(entry.setValue)", value, recorder);
                        Object out = rawEntry.setValue(value);
                        synchronized (trackedValues) {
                            StoredDigest d = trackedValues.get(value);
                            if (d != null) {
                                d.refresh();
                            }
                        }
                        return out;
                    }
                };
            }

            @Override
            public void remove() {
                delegate.remove();
            }
        };
    }

    private static void trackCurrentKey(
            String operatorKey,
            @Nullable Object currentKey,
            String stateName,
            Map<Object, StoredDigest> trackedKeys) {
        if (currentKey == null) {
            return;
        }
        synchronized (trackedKeys) {
            trackedKeys.putIfAbsent(
                    currentKey,
                    new StoredDigest(
                            GuardedReuseOutput.currentActiveOperatorKey(operatorKey),
                            stateName + "(currentKey)",
                            currentKey));
        }
    }

    private static void checkAndTrackStoredValue(
            String operatorKey,
            String stateName,
            @Nullable Object value,
            Map<Object, StoredDigest> trackedValues,
            List<Object> scopeList,
            ReuseTraceRecorder recorder) {
        if (value == null) {
            return;
        }
        checkAliasingOnly(operatorKey, stateName, value, recorder);
        synchronized (trackedValues) {
            // If the exact same instance was already stored (e.g., legitimate re-put via
            // state.update(sameObj)),
            // refresh its expected digest at the moment of the explicit state write.
            StoredDigest existing = trackedValues.get(value);
            if (existing != null) {
                existing.refresh();
            } else {
                trackedValues.put(
                        value,
                        new StoredDigest(
                                GuardedReuseOutput.currentActiveOperatorKey(operatorKey),
                                stateName,
                                value));
            }
        }
        scopeList.add(value);
    }

    private static void checkAliasingOnly(
            String operatorKey,
            String stateName,
            @Nullable Object value,
            ReuseTraceRecorder recorder) {
        String alias = GuardedReuseOutput.findInputOrRetiredAliasing(value);
        if (alias != null) {
            ViolationType type =
                    alias.startsWith("KEEP_ROW")
                            ? ViolationType.KEEP_ROW
                            : ViolationType.KEEP_FIELD;
            recorder.recordViolation(
                    type,
                    operatorKey,
                    "State '" + stateName + "' stored aliased input (" + alias + ")");
        }
    }

    private static void verifyAllStateMaps(
            List<Map<Object, StoredDigest>> maps,
            String operatorKey,
            ReuseTraceRecorder recorder,
            String phase) {
        List<Map<Object, StoredDigest>> snapshot;
        synchronized (maps) {
            snapshot = new ArrayList<>(maps);
        }
        for (Map<Object, StoredDigest> map : snapshot) {
            synchronized (map) {
                verifyAll(map, operatorKey, recorder, phase);
            }
        }
    }

    private static void verifyAll(
            Map<Object, StoredDigest> map,
            String operatorKey,
            ReuseTraceRecorder recorder,
            String phase) {
        for (StoredDigest stored : new ArrayList<>(map.values())) {
            stored.verify(operatorKey, recorder, phase);
        }
    }

    private static Object buildScope(@Nullable Object key, Object namespace) {
        Object stableKey = key instanceof BinaryRowData ? ((BinaryRowData) key).copy() : key;
        return Arrays.asList(stableKey, namespace);
    }

    private static String describeStateArgs(@Nullable Object[] args) {
        if (args == null) {
            return "state";
        }
        for (Object arg : args) {
            if (arg instanceof org.apache.flink.api.common.state.StateDescriptor<?, ?>) {
                return ((org.apache.flink.api.common.state.StateDescriptor<?, ?>) arg).getName();
            }
        }
        return "state";
    }

    private static Object invokeUnwrapped(Method method, Object target, @Nullable Object[] args)
            throws Throwable {
        try {
            return method.invoke(target, args);
        } catch (InvocationTargetException e) {
            throw e.getTargetException();
        }
    }

    private static Class<?>[] collectAllInterfaces(Class<?> implClass, Class<?> requiredInterface) {
        Set<Class<?>> interfaces = new LinkedHashSet<>();
        interfaces.add(requiredInterface);
        Class<?> cur = implClass;
        while (cur != null && cur != Object.class) {
            interfaces.addAll(Arrays.asList(cur.getInterfaces()));
            cur = cur.getSuperclass();
        }
        return interfaces.toArray(new Class<?>[0]);
    }

    @SuppressWarnings("unchecked")
    private static <X> X castUnchecked(Object obj) {
        return (X) obj;
    }
}
