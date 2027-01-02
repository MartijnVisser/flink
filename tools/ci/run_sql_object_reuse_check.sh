#!/usr/bin/env bash
################################################################################
#  Licensed to the Apache Software Foundation (ASF) under one
#  or more contributor license agreements.  See the NOTICE file
#  distributed with this work for additional information
#  regarding copyright ownership.  The ASF licenses this file
#  to you under the Apache License, Version 2.0 (the
#  "License"); you may not use this file except in compliance
#  with the License.  You may obtain a copy of the License at
#
#      http://www.apache.org/licenses/LICENSE-2.0
#
#  Unless required by applicable law or agreed to in writing, software
#  distributed under the License is distributed on an "AS IS" BASIS,
#  WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
#  See the License for the specific language governing permissions and
#  limitations under the License.
################################################################################

#
# Runs the nightly SQL / Table object-reuse verification suite (FLINK-32444):
#   1. BuiltInFunctionReuseHarnessTest (all SCALAR + TABLE built-in functions)
#   2. SqlOperatorObjectReuseSuiteITCase (STREAM_HEAP, STREAM_SERIALIZING,
#      BATCH_PIPELINED, BATCH_FUSED_OFCG across ExecNodes, AGGREGATE, and PTFs)
#   3. ObjectReuseStrictListVerifierTest (sequential 3-state ratchet verifier)
#
# Do not invoke `git` in this script because unpacked CI build artifacts omit
# the `.git` directory.
#

set -euo pipefail

HERE="$( cd "$( dirname "${BASH_SOURCE[0]}" )" >/dev/null 2>&1 && pwd )"
REPO_ROOT="$( cd "${HERE}/../.." >/dev/null 2>&1 && pwd )"
cd "${REPO_ROOT}"

# Strip -Penable-adaptive-scheduler if inherited from a nightly workflow caller
# so canonical streaming and batch physical plans are unaffected.
SANITIZED_PROFILE="${PROFILE:-}"
SANITIZED_PROFILE="${SANITIZED_PROFILE//-Penable-adaptive-scheduler/}"
export PROFILE="${SANITIZED_PROFILE}"
export MVN_RUN_VERBOSE="${MVN_RUN_VERBOSE:-true}"
export MAVEN_ARGS="${MAVEN_ARGS:-}"

EXTRA_MVN_ARGS=("$@")
USE_CI_HARNESS="false"
if [[ "${GITHUB_ACTIONS:-false}" == "true" || "${IS_CI:-false}" == "true" ]]; then
    USE_CI_HARNESS="true"
fi

if [[ "${USE_CI_HARNESS}" == "true" ]]; then
    if [[ -z "${DEBUG_FILES_OUTPUT_DIR:-}" || ! -d "${DEBUG_FILES_OUTPUT_DIR}" ]]; then
        echo "ERROR: DEBUG_FILES_OUTPUT_DIR must point to an existing directory in CI mode."
        exit 1
    fi
    set +euo pipefail
    source "${HERE}/maven-utils.sh"
    source "${HERE}/controller_utils.sh"
    set -euo pipefail
    ulimit -c unlimited || true
    export JAVA_TOOL_OPTIONS="-XX:+HeapDumpOnOutOfMemoryError"
    export LOG4J_PROPERTIES="${HERE}/log4j.properties"
    MVN_LOGGING_OPTIONS="-Dlog.dir=${DEBUG_FILES_OUTPUT_DIR} -Dlog4j.configurationFile=file://${LOG4J_PROPERTIES}"
    TRACE_DIR="${SQL_OBJECT_REUSE_TRACE_DIR:-${DEBUG_FILES_OUTPUT_DIR}/sql-object-reuse-trace}"
else
    MVN_LOGGING_OPTIONS=""
    TRACE_DIR="${SQL_OBJECT_REUSE_TRACE_DIR:-$(mktemp -d "${TMPDIR:-/tmp}/flink-sql-object-reuse.XXXXXX")}"
fi

mkdir -p "${TRACE_DIR}"
rm -f "${TRACE_DIR}"/trace-*.ndjson "${TRACE_DIR}/suite-observations.json"

invoke_mvn() {
    if [[ "${USE_CI_HARNESS}" == "true" ]]; then
        # shellcheck disable=SC2086
        run_mvn ${MVN_LOGGING_OPTIONS} "${EXTRA_MVN_ARGS[@]}" "$@"
    else
        # shellcheck disable=SC2086
        "${REPO_ROOT}/mvnw" -B -f "${REPO_ROOT}/pom.xml" ${PROFILE} "${EXTRA_MVN_ARGS[@]}" "$@"
    fi
}

START_ALL=$(date +%s)

INSTALL_SECS=0
if [[ "${SKIP_FLINK_INSTALL:-false}" != "true" ]]; then
    T0=$(date +%s)
    echo "[sql-object-reuse] Installing flink-table-planner upstream jars..."
    invoke_mvn \
        -Dfast \
        -Pskip-webui-build \
        -DskipTests \
        -Dmaven.clean.skip=true \
        -T1C \
        -pl flink-table/flink-table-planner \
        -am \
        install
    INSTALL_SECS=$(( $(date +%s) - T0 ))
fi

COMMON_SUREFIRE_FLAGS=(
    -pl flink-table/flink-table-planner
    -Dfast
    -Dmaven.clean.skip=true
    -Dcheckpointing.changelog=unset
    -Dcheckpointing.randomization=false
    -Dflink.tests.check-segment-multiple-free
)

T1=$(date +%s)
echo "[sql-object-reuse] Step 1/3: Running BuiltInFunctionReuseHarnessTest..."
invoke_mvn \
    "${COMMON_SUREFIRE_FLAGS[@]}" \
    -Dflink.table.test.objectReuseCheck=true \
    -Dflink.table.test.objectReuseTraceDir="${TRACE_DIR}" \
    -Dtest=BuiltInFunctionReuseHarnessTest \
    test-compile \
    surefire:test
STEP1_SECS=$(( $(date +%s) - T1 ))

T2=$(date +%s)
echo "[sql-object-reuse] Step 2/3: Running SqlOperatorObjectReuseSuiteITCase..."
invoke_mvn \
    "${COMMON_SUREFIRE_FLAGS[@]}" \
    -Dflink.table.test.objectReuseCheck=true \
    -Dflink.table.test.objectReuseTraceDir="${TRACE_DIR}" \
    -Dtest=SqlOperatorObjectReuseSuiteITCase \
    surefire:test@integration-tests
STEP2_SECS=$(( $(date +%s) - T2 ))

T3=$(date +%s)
echo "[sql-object-reuse] Step 3/3: Running ObjectReuseStrictListVerifierTest..."
invoke_mvn \
    "${COMMON_SUREFIRE_FLAGS[@]}" \
    -Dflink.table.test.objectReuseVerifyStrictList=true \
    -Dflink.table.test.objectReuseTraceDir="${TRACE_DIR}" \
    -Dtest=ObjectReuseStrictListVerifierTest \
    surefire:test
STEP3_SECS=$(( $(date +%s) - T3 ))

if [[ "${USE_CI_HARNESS}" == "true" ]]; then
    set +euo pipefail
    collect_coredumps "${REPO_ROOT}" "${DEBUG_FILES_OUTPUT_DIR}"
    set -euo pipefail
fi

TOTAL_SECS=$(( $(date +%s) - START_ALL ))
echo "=============================================================================="
echo "SQL Object-Reuse Check PASSED (FLINK-32444)"
echo "  Trace directory : ${TRACE_DIR}"
echo "  Jar install     : ${INSTALL_SECS}s"
echo "  Functions       : ${STEP1_SECS}s"
echo "  Operators       : ${STEP2_SECS}s"
echo "  Verifier        : ${STEP3_SECS}s"
echo "  Total wall time : ${TOTAL_SECS}s"
echo "=============================================================================="
