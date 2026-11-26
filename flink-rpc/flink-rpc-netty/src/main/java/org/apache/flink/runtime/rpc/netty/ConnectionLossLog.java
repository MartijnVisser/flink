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

import org.apache.flink.shaded.netty4.io.netty.handler.codec.DecoderException;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import javax.annotation.Nullable;

import java.io.IOException;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;

/**
 * Reports connections that were lost or could not be established: one line with the peer and the
 * cause. It is logged at WARN, as Pekko does, because the loss was not asked for by this side and
 * usually explains the failed calls that follow. A peer that is down is dialed again by every call
 * to it, so per peer only one loss is reported per interval; the next report says how many were
 * left out.
 */
final class ConnectionLossLog {

    private static final Logger LOG = LoggerFactory.getLogger(ConnectionLossLog.class);

    static final long INTERVAL_NANOS = TimeUnit.SECONDS.toNanos(30);

    private final LongSupplier nanoClock;
    private final Map<String, Reports> reportsPerPeer = new ConcurrentHashMap<>();

    ConnectionLossLog(LongSupplier nanoClock) {
        this.nanoClock = nanoClock;
    }

    /**
     * @param peerKey what the limit applies to
     * @param event start of the line, to be followed by the peer
     */
    void report(String peerKey, String event, Object peer, @Nullable Throwable cause) {
        final long leftOut = leftOutIfDue(peerKey);
        if (leftOut < 0) {
            LOG.debug("{} {}.", event, peer, cause);
            return;
        }
        final String reason;
        if (cause == null) {
            reason = "the peer closed the connection";
        } else if (cause.getMessage() == null) {
            reason = cause.getClass().getSimpleName();
        } else {
            reason = cause.getClass().getSimpleName() + ": " + cause.getMessage();
        }
        final String repeated =
                leftOut == 0
                        ? ""
                        : " (" + leftOut + " more losses for this peer were not reported)";
        if (isExpectedOnANetwork(cause)) {
            LOG.warn("{} {}: {}{}", event, peer, reason, repeated);
        } else {
            LOG.warn("{} {}: {}{}", event, peer, reason, repeated, cause);
        }
    }

    /**
     * Returns the number of losses of this peer that were left out since the last reported one, or
     * -1 if this one is to be left out as well.
     */
    long leftOutIfDue(String peerKey) {
        final long now = nanoClock.getAsLong();
        final long[] leftOut = new long[1];
        reportsPerPeer.compute(
                peerKey,
                (key, reports) -> {
                    if (reports == null) {
                        return new Reports(now);
                    } else if (now - reports.lastNanos < INTERVAL_NANOS) {
                        reports.leftOut++;
                        leftOut[0] = -1;
                    } else {
                        leftOut[0] = reports.leftOut;
                        reports.leftOut = 0;
                        reports.lastNanos = now;
                    }
                    return reports;
                });
        if (leftOut[0] >= 0) {
            // peers come and go; one that has been quiet for a while is reported at once anyway
            reportsPerPeer
                    .values()
                    .removeIf(reports -> now - reports.lastNanos > 2 * INTERVAL_NANOS);
        }
        return leftOut[0];
    }

    private static boolean isExpectedOnANetwork(@Nullable Throwable cause) {
        return cause == null
                || cause instanceof IOException
                || cause instanceof HandshakeException
                || (cause instanceof DecoderException && cause.getCause() instanceof IOException);
    }

    private static final class Reports {
        private volatile long lastNanos;
        private long leftOut;

        private Reports(long lastNanos) {
            this.lastNanos = lastNanos;
        }
    }
}
