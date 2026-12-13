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

import org.apache.flink.configuration.Configuration;
import org.apache.flink.configuration.SecurityOptions;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.TimeUnit;

/**
 * Generates the keystore of the internal SSL setup documented in {@code
 * docs/content/docs/deployment/security/security-ssl.md}: one self-signed key pair with {@code
 * CN=flink.internal} and no subject alternative name, used as both keystore and truststore.
 */
public final class SslTestUtils {

    public static final String STORE_PASSWORD = "internal_store_password";

    private static final long KEYTOOL_TIMEOUT_SECONDS = 120L;

    /**
     * Generates a keystore named {@code name} in {@code directory} with the JDK {@code keytool}.
     *
     * @return path of the generated PKCS12 keystore
     */
    public static Path generateInternalKeystore(Path directory, String name)
            throws IOException, InterruptedException {
        return generateInternalKeystore(directory, name, STORE_PASSWORD);
    }

    /** Generates a keystore like {@link #generateInternalKeystore(Path, String)}. */
    public static Path generateInternalKeystore(Path directory, String name, String password)
            throws IOException, InterruptedException {
        final Path keystore = directory.resolve(name);
        final Path keytoolOutput = directory.resolve(name + ".keytool.log");
        final List<String> command =
                Arrays.asList(
                        Paths.get(System.getProperty("java.home"), "bin", "keytool").toString(),
                        "-genkeypair",
                        "-alias",
                        "flink.internal",
                        "-keystore",
                        keystore.toString(),
                        "-dname",
                        "CN=flink.internal",
                        "-storepass",
                        password,
                        "-keyalg",
                        "RSA",
                        "-keysize",
                        "4096",
                        "-storetype",
                        "PKCS12");

        final Process process =
                new ProcessBuilder(command)
                        .redirectErrorStream(true)
                        .redirectOutput(keytoolOutput.toFile())
                        .redirectInput(ProcessBuilder.Redirect.from(new File(nullDevice())))
                        .start();
        if (!process.waitFor(KEYTOOL_TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
            process.destroyForcibly();
            throw new IOException("keytool did not finish: " + command);
        }
        if (process.exitValue() != 0 || !Files.exists(keystore)) {
            throw new IOException(
                    "keytool failed with exit code "
                            + process.exitValue()
                            + ": "
                            + new String(
                                    Files.readAllBytes(keytoolOutput), StandardCharsets.UTF_8));
        }
        return keystore;
    }

    /**
     * Returns the configuration of the documented internal SSL setup, with {@code keystore} as
     * keystore and {@code truststore} as truststore.
     */
    public static Configuration internalSslConfiguration(Path keystore, Path truststore) {
        final Configuration configuration = new Configuration();
        configuration.set(SecurityOptions.SSL_INTERNAL_ENABLED, true);
        configuration.set(SecurityOptions.SSL_INTERNAL_KEYSTORE, keystore.toString());
        configuration.set(SecurityOptions.SSL_INTERNAL_TRUSTSTORE, truststore.toString());
        configuration.set(SecurityOptions.SSL_INTERNAL_KEYSTORE_PASSWORD, STORE_PASSWORD);
        configuration.set(SecurityOptions.SSL_INTERNAL_TRUSTSTORE_PASSWORD, STORE_PASSWORD);
        configuration.set(SecurityOptions.SSL_INTERNAL_KEY_PASSWORD, STORE_PASSWORD);
        return configuration;
    }

    private static String nullDevice() {
        return System.getProperty("os.name").toLowerCase().contains("win") ? "NUL" : "/dev/null";
    }

    private SslTestUtils() {}
}
