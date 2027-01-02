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

/** Exception raised when an operator, state view, cache, or function violates object reuse. */
public class ObjectReuseViolationException extends RuntimeException {

    private static final long serialVersionUID = 1L;

    public enum ViolationType {
        KEEP_ROW,
        KEEP_FIELD,
        CHANGE_ROW,
        OVERWRITE_AFTER_RETURN
    }

    private final ViolationType violationType;
    private final String operatorKey;
    private final String detail;

    public ObjectReuseViolationException(
            ViolationType violationType, String operatorKey, String detail) {
        super("[" + violationType + "] " + operatorKey + ": " + detail);
        this.violationType = violationType;
        this.operatorKey = operatorKey;
        this.detail = detail;
    }

    public ViolationType getViolationType() {
        return violationType;
    }

    public String getOperatorKey() {
        return operatorKey;
    }

    public String getDetail() {
        return detail;
    }
}
