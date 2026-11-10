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

import org.apache.flink.util.concurrent.ScheduledExecutor;

import javax.annotation.Nonnull;

import java.util.concurrent.Callable;
import java.util.concurrent.Delayed;
import java.util.concurrent.Executor;
import java.util.concurrent.FutureTask;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.RunnableScheduledFuture;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;

/**
 * The {@link ScheduledExecutor} of an RPC service: one timer thread keeps the schedule, the tasks
 * run on the dispatcher, so a slow task delays neither the timer nor other tasks.
 */
final class DispatchingScheduledExecutor implements ScheduledExecutor {

    private final ScheduledExecutorService timer;
    private final Executor dispatcher;

    DispatchingScheduledExecutor(ScheduledExecutorService timer, Executor dispatcher) {
        this.timer = timer;
        this.dispatcher = dispatcher;
    }

    @Override
    @Nonnull
    public ScheduledFuture<?> schedule(
            @Nonnull Runnable command, long delay, @Nonnull TimeUnit unit) {
        final Task<Void> task = new Task<>(command, System.nanoTime() + unit.toNanos(delay), 0L);
        task.timerFuture = scheduleOnce(task, delay, unit);
        return task;
    }

    @Override
    @Nonnull
    public <V> ScheduledFuture<V> schedule(
            @Nonnull Callable<V> callable, long delay, @Nonnull TimeUnit unit) {
        final Task<V> task = new Task<>(callable, System.nanoTime() + unit.toNanos(delay));
        task.timerFuture = scheduleOnce(task, delay, unit);
        return task;
    }

    @Override
    @Nonnull
    public ScheduledFuture<?> scheduleAtFixedRate(
            @Nonnull Runnable command, long initialDelay, long period, @Nonnull TimeUnit unit) {
        final Task<Void> task =
                new Task<>(
                        command,
                        System.nanoTime() + unit.toNanos(initialDelay),
                        unit.toNanos(period));
        task.timerFuture =
                timer.scheduleAtFixedRate(() -> dispatch(task), initialDelay, period, unit);
        return task;
    }

    @Override
    @Nonnull
    public ScheduledFuture<?> scheduleWithFixedDelay(
            @Nonnull Runnable command, long initialDelay, long delay, @Nonnull TimeUnit unit) {
        final Task<Void> task =
                new Task<>(
                        command,
                        System.nanoTime() + unit.toNanos(initialDelay),
                        -unit.toNanos(delay));
        task.timerFuture = scheduleOnce(task, initialDelay, unit);
        return task;
    }

    @Override
    public void execute(@Nonnull Runnable command) {
        dispatcher.execute(command);
    }

    private ScheduledFuture<?> scheduleOnce(Runnable task, long delay, TimeUnit unit) {
        return timer.schedule(() -> dispatch(task), delay, unit);
    }

    private void dispatch(Runnable task) {
        try {
            dispatcher.execute(task);
        } catch (RejectedExecutionException e) {
            // the RPC service is shutting down; scheduled work is dropped
        }
    }

    private final class Task<V> extends FutureTask<V> implements RunnableScheduledFuture<V> {

        private volatile long time;

        /** Zero: one-shot. Positive: fixed rate. Negative: fixed delay. */
        private final long period;

        private volatile ScheduledFuture<?> timerFuture;

        Task(Runnable runnable, long time, long period) {
            super(runnable, null);
            this.time = time;
            this.period = period;
        }

        Task(Callable<V> callable, long time) {
            super(callable);
            this.time = time;
            this.period = 0L;
        }

        @Override
        public void run() {
            if (!isPeriodic()) {
                super.run();
            } else if (runAndReset()) {
                if (period > 0L) {
                    time += period;
                } else {
                    time = System.nanoTime() - period;
                    try {
                        timerFuture = scheduleOnce(this, -period, TimeUnit.NANOSECONDS);
                    } catch (RejectedExecutionException e) {
                        cancel(false);
                    }
                    if (isCancelled()) {
                        timerFuture.cancel(false);
                    }
                }
            }
        }

        @Override
        public boolean cancel(boolean mayInterruptIfRunning) {
            final boolean cancelled = super.cancel(mayInterruptIfRunning);
            final ScheduledFuture<?> future = timerFuture;
            if (future != null) {
                future.cancel(false);
            }
            return cancelled;
        }

        @Override
        public long getDelay(@Nonnull TimeUnit unit) {
            return unit.convert(time - System.nanoTime(), TimeUnit.NANOSECONDS);
        }

        @Override
        public int compareTo(@Nonnull Delayed other) {
            return other == this
                    ? 0
                    : Long.compare(
                            getDelay(TimeUnit.NANOSECONDS), other.getDelay(TimeUnit.NANOSECONDS));
        }

        @Override
        public boolean isPeriodic() {
            return period != 0L;
        }
    }
}
