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

import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;

/**
 * A queue whose elements are handled one at a time, in arrival order, on a shared executor. This is
 * what gives an endpoint its "main thread" and a connection its message order without a thread
 * each.
 */
final class Mailbox<E> implements Runnable {

    /** Elements handled per scheduling, so that one busy mailbox does not starve the others. */
    private static final int THROUGHPUT = 15;

    private final ConcurrentLinkedQueue<E> queue = new ConcurrentLinkedQueue<>();
    private final AtomicBoolean scheduled = new AtomicBoolean();
    private final Executor executor;
    private final Consumer<E> handler;
    private final Consumer<E> deadLetters;
    private volatile boolean closed;

    Mailbox(Executor executor, Consumer<E> handler, Consumer<E> deadLetters) {
        this.executor = executor;
        this.handler = handler;
        this.deadLetters = deadLetters;
    }

    void offer(E element) {
        if (closed) {
            deadLetters.accept(element);
            return;
        }
        queue.add(element);
        if (closed) {
            drainToDeadLetters();
        } else {
            trySchedule();
        }
    }

    /** Stops handling; queued and future elements go to the dead letter consumer. */
    void close() {
        closed = true;
        drainToDeadLetters();
    }

    private void trySchedule() {
        if (!queue.isEmpty() && scheduled.compareAndSet(false, true)) {
            try {
                executor.execute(this);
            } catch (RejectedExecutionException e) {
                // the executor only rejects once the RPC service shuts down
                closed = true;
                scheduled.set(false);
                drainToDeadLetters();
            }
        }
    }

    @Override
    public void run() {
        try {
            for (int i = 0; i < THROUGHPUT && !closed; i++) {
                final E element = queue.poll();
                if (element == null) {
                    break;
                }
                handler.accept(element);
            }
        } finally {
            scheduled.set(false);
            if (closed) {
                drainToDeadLetters();
            } else {
                trySchedule();
            }
        }
    }

    private void drainToDeadLetters() {
        E element;
        while ((element = queue.poll()) != null) {
            deadLetters.accept(element);
        }
    }
}
