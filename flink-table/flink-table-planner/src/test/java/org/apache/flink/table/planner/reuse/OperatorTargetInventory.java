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

package org.apache.flink.table.planner.reuse;

import org.apache.flink.table.functions.BuiltInFunctionDefinition;
import org.apache.flink.table.functions.BuiltInFunctionDefinitions;
import org.apache.flink.table.functions.FunctionKind;
import org.apache.flink.table.planner.plan.nodes.exec.ExecNode;
import org.apache.flink.table.planner.plan.nodes.exec.ExecNodeBase;

import java.io.File;
import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.net.URL;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Enumeration;
import java.util.LinkedHashSet;
import java.util.Locale;
import java.util.Set;
import java.util.TreeSet;
import java.util.jar.JarEntry;
import java.util.jar.JarFile;
import java.util.stream.Stream;

/**
 * Classpath inventory of every production {@code StreamExec*} and {@code BatchExec*} {@link
 * ExecNode} plus every built-in {@link FunctionKind#AGGREGATE} and {@link
 * FunctionKind#PROCESS_TABLE} function definition.
 */
public final class OperatorTargetInventory {

    public enum ExecutionMode {
        STREAM_HEAP,
        STREAM_SERIALIZING,
        BATCH_PIPELINED,
        BATCH_FUSED_OFCG,
        AGG_PTF
    }

    private OperatorTargetInventory() {}

    public static String formatTarget(String name, ExecutionMode mode) {
        return name + "@" + mode.name();
    }

    public static String formatFunctionTarget(String canonicalFunctionField) {
        return "FUNC:" + canonicalFunctionField + "@" + ExecutionMode.AGG_PTF.name();
    }

    public static Set<String> discoverStreamExecNodes() {
        return discoverExecNodesByPrefix("StreamExec");
    }

    public static Set<String> discoverBatchExecNodes() {
        return discoverExecNodesByPrefix("BatchExec");
    }

    public static Set<String> discoverAggregateAndPtfFunctions() {
        Set<String> out = new TreeSet<>();
        for (Field field : BuiltInFunctionDefinitions.class.getFields()) {
            if (!BuiltInFunctionDefinition.class.isAssignableFrom(field.getType())) {
                continue;
            }
            try {
                BuiltInFunctionDefinition def = (BuiltInFunctionDefinition) field.get(null);
                if (def != null
                        && (def.getKind() == FunctionKind.AGGREGATE
                                || def.getKind() == FunctionKind.PROCESS_TABLE)) {
                    out.add(field.getName());
                }
            } catch (IllegalAccessException e) {
                throw new IllegalStateException("Cannot read " + field.getName(), e);
            }
        }
        return out;
    }

    /** Returns the full universe of {@code <target>@<mode>} keys required in the strict list. */
    public static Set<String> discoverAllRequiredTargets() {
        Set<String> universe = new LinkedHashSet<>();
        for (String streamNode : discoverStreamExecNodes()) {
            universe.add(formatTarget(streamNode, ExecutionMode.STREAM_HEAP));
            universe.add(formatTarget(streamNode, ExecutionMode.STREAM_SERIALIZING));
        }
        for (String batchNode : discoverBatchExecNodes()) {
            universe.add(formatTarget(batchNode, ExecutionMode.BATCH_PIPELINED));
            universe.add(formatTarget(batchNode, ExecutionMode.BATCH_FUSED_OFCG));
        }
        for (String fn : discoverAggregateAndPtfFunctions()) {
            universe.add(formatFunctionTarget(fn));
        }
        return universe;
    }

    public static String canonicalAggOrPtfKey(BuiltInFunctionDefinition def) {
        for (Field f : BuiltInFunctionDefinitions.class.getFields()) {
            try {
                if (f.get(null) == def) {
                    return f.getName();
                }
            } catch (IllegalAccessException ignored) {
                // ignore
            }
        }
        return def.getName().toUpperCase(Locale.ROOT);
    }

    private static Set<String> discoverExecNodesByPrefix(String simplePrefix) {
        URL location = ExecNodeBase.class.getProtectionDomain().getCodeSource().getLocation();
        ClassLoader cl = ExecNodeBase.class.getClassLoader();
        String basePkgPath = "org/apache/flink/table/planner/plan/nodes/exec/";
        Set<String> classNames = new TreeSet<>();

        try {
            if ("file".equals(location.getProtocol())) {
                File root = new File(location.toURI());
                if (root.isDirectory()) {
                    Path baseDir = root.toPath().resolve(basePkgPath);
                    if (Files.isDirectory(baseDir)) {
                        try (Stream<Path> walk = Files.walk(baseDir)) {
                            walk.filter(Files::isRegularFile)
                                    .forEach(
                                            p -> {
                                                String fn = p.getFileName().toString();
                                                if (fn.startsWith(simplePrefix)
                                                        && fn.endsWith(".class")
                                                        && !fn.contains("$")) {
                                                    String rel =
                                                            root.toPath()
                                                                    .relativize(p)
                                                                    .toString()
                                                                    .replace(
                                                                            File.separatorChar,
                                                                            '.');
                                                    classNames.add(
                                                            rel.substring(
                                                                    0,
                                                                    rel.length()
                                                                            - ".class".length()));
                                                }
                                            });
                        }
                    }
                } else if (root.getName().endsWith(".jar")) {
                    scanJarForExecNodes(root, basePkgPath, simplePrefix, classNames);
                }
            } else if ("jar".equals(location.getProtocol())) {
                String spec = location.getFile();
                String jarPath = spec.substring(5, spec.indexOf('!'));
                scanJarForExecNodes(new File(jarPath), basePkgPath, simplePrefix, classNames);
            }

            Set<String> concreteSimpleNames = new TreeSet<>();
            for (String cn : classNames) {
                Class<?> cls = Class.forName(cn, false, cl);
                if (ExecNode.class.isAssignableFrom(cls)
                        && !cls.isInterface()
                        && !Modifier.isAbstract(cls.getModifiers())) {
                    concreteSimpleNames.add(cls.getSimpleName());
                }
            }
            return concreteSimpleNames;
        } catch (Exception e) {
            throw new IllegalStateException(
                    "Failed scanning production ExecNodes from " + location, e);
        }
    }

    private static void scanJarForExecNodes(
            File jarFile, String basePkgPath, String simplePrefix, Set<String> classNames)
            throws Exception {
        try (JarFile jf = new JarFile(jarFile)) {
            Enumeration<JarEntry> entries = jf.entries();
            while (entries.hasMoreElements()) {
                String entryName = entries.nextElement().getName();
                if (!entryName.startsWith(basePkgPath)
                        || !entryName.endsWith(".class")
                        || entryName.contains("$")) {
                    continue;
                }
                String simple = entryName.substring(entryName.lastIndexOf('/') + 1);
                if (simple.startsWith(simplePrefix)) {
                    classNames.add(
                            entryName
                                    .substring(0, entryName.length() - ".class".length())
                                    .replace('/', '.'));
                }
            }
        }
    }
}
