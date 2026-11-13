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

package org.apache.flink.runtime.rpc.grpc;

import java.util.Queue;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Runs its tasks one at a time, in the order they were submitted, on a shared executor. Tells its
 * owner when it has run out of tasks, so that the owner can drop it.
 */
final class SerialExecutor implements Executor, Runnable {

    /** Tasks run per scheduling, so that one busy queue does not starve the others. */
    private static final int BATCH = 64;

    private final Queue<Runnable> queue = new ConcurrentLinkedQueue<>();
    private final AtomicBoolean scheduled = new AtomicBoolean();
    private final Executor executor;
    private final Runnable onIdle;

    SerialExecutor(Executor executor) {
        this(executor, () -> {});
    }

    SerialExecutor(Executor executor, Runnable onIdle) {
        this.executor = executor;
        this.onIdle = onIdle;
    }

    /** Whether no task is queued or running. */
    boolean isIdle() {
        return queue.isEmpty() && !scheduled.get();
    }

    /** Throws a {@link RejectedExecutionException} once the shared executor is shut down. */
    @Override
    public void execute(Runnable task) {
        queue.add(task);
        try {
            trySchedule();
        } catch (RejectedExecutionException e) {
            // unless the last run has taken the task with it
            if (queue.remove(task)) {
                throw e;
            }
        }
    }

    private void trySchedule() {
        if (!queue.isEmpty() && scheduled.compareAndSet(false, true)) {
            try {
                executor.execute(this);
            } catch (RejectedExecutionException e) {
                scheduled.set(false);
                throw e;
            }
        }
    }

    @Override
    public void run() {
        try {
            Runnable task;
            for (int i = 0; i < BATCH && (task = queue.poll()) != null; i++) {
                task.run();
            }
        } finally {
            scheduled.set(false);
            try {
                trySchedule();
            } catch (RejectedExecutionException e) {
                // the RPC service shut down and nothing runs later, so what is queued runs here
                Runnable task;
                while ((task = queue.poll()) != null) {
                    task.run();
                }
            }
            if (isIdle()) {
                onIdle.run();
            }
        }
    }
}
