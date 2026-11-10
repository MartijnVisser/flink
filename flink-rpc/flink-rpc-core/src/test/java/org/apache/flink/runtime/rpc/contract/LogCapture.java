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

import org.apache.logging.log4j.Level;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.core.Appender;
import org.apache.logging.log4j.core.LogEvent;
import org.apache.logging.log4j.core.LoggerContext;
import org.apache.logging.log4j.core.appender.AbstractAppender;
import org.apache.logging.log4j.core.config.LoggerConfig;
import org.apache.logging.log4j.core.config.Property;

import java.io.PrintWriter;
import java.io.StringWriter;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.stream.Collectors;

/**
 * Captures everything logged at or above a level while it is open. The appenders of the root logger
 * are detached meanwhile, so that the captured lines do not flood the console.
 *
 * <p>Must be opened before the RPC services under test are created, because an implementation may
 * read the log level when it starts.
 */
final class LogCapture implements AutoCloseable {

    /** One captured log line. */
    static final class Line {
        final Level level;
        final String logger;
        final String message;
        final String stackTrace;

        Line(Level level, String logger, String message, String stackTrace) {
            this.level = level;
            this.logger = logger;
            this.message = message;
            this.stackTrace = stackTrace;
        }

        boolean hasStackTrace() {
            return !stackTrace.isEmpty();
        }

        boolean mentions(String text) {
            return message.contains(text) || stackTrace.contains(text);
        }

        @Override
        public String toString() {
            return level
                    + " "
                    + logger
                    + " - "
                    + message
                    + (hasStackTrace() ? "\n" + stackTrace : "");
        }
    }

    private final List<Line> lines = new CopyOnWriteArrayList<>();

    private final LoggerContext context;

    private final LoggerConfig root;

    private final Level previousLevel;

    private final Map<String, Appender> previousAppenders;

    private final Appender appender;

    private LogCapture(Level level) {
        context = (LoggerContext) LogManager.getContext(false);
        root = context.getConfiguration().getRootLogger();
        previousLevel = root.getLevel();
        previousAppenders = new HashMap<>(root.getAppenders());
        appender =
                new AbstractAppender(
                        "rpc-contract-capture", null, null, true, Property.EMPTY_ARRAY) {
                    @Override
                    public void append(LogEvent event) {
                        final StringWriter stackTrace = new StringWriter();
                        if (event.getThrown() != null) {
                            event.getThrown().printStackTrace(new PrintWriter(stackTrace));
                        }
                        lines.add(
                                new Line(
                                        event.getLevel(),
                                        event.getLoggerName(),
                                        event.getMessage().getFormattedMessage(),
                                        stackTrace.toString()));
                    }
                };
        appender.start();
        previousAppenders.keySet().forEach(root::removeAppender);
        root.addAppender(appender, level, null);
        root.setLevel(level);
        context.updateLoggers();
    }

    static LogCapture atOrAbove(Level level) {
        return new LogCapture(level);
    }

    List<Line> lines() {
        return lines;
    }

    List<Line> linesAtOrAbove(Level level) {
        return lines.stream()
                .filter(line -> line.level.isMoreSpecificThan(level))
                .collect(Collectors.toList());
    }

    @Override
    public void close() {
        root.removeAppender(appender.getName());
        previousAppenders.values().forEach(previous -> root.addAppender(previous, null, null));
        root.setLevel(previousLevel);
        context.updateLoggers();
        appender.stop();
    }
}
