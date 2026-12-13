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

import org.apache.flink.configuration.ConfigOption;
import org.apache.flink.configuration.Configuration;
import org.apache.flink.configuration.IllegalConfigurationException;
import org.apache.flink.configuration.SecurityOptions;
import org.apache.flink.util.StringUtils;

import org.apache.flink.shaded.netty4.io.netty.handler.ssl.ClientAuth;
import org.apache.flink.shaded.netty4.io.netty.handler.ssl.OpenSsl;
import org.apache.flink.shaded.netty4.io.netty.handler.ssl.OpenSslX509KeyManagerFactory;
import org.apache.flink.shaded.netty4.io.netty.handler.ssl.SslContext;
import org.apache.flink.shaded.netty4.io.netty.handler.ssl.SslContextBuilder;
import org.apache.flink.shaded.netty4.io.netty.handler.ssl.SslHandler;
import org.apache.flink.shaded.netty4.io.netty.handler.ssl.SslProvider;
import org.apache.flink.shaded.netty4.io.netty.handler.ssl.util.FingerprintTrustManagerFactory;

import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.TrustManagerFactory;

import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.security.KeyStore;
import java.util.Arrays;

/**
 * Internal mutual SSL for RPC, with the settings and semantics of the data plane's internal SSL
 * (flink-runtime's SSLUtils#createInternalNettySSLContext, which this module cannot depend on):
 * both sides authenticate, and host names are not verified.
 */
final class NettyRpcSsl {

    static SslContext createContext(Configuration config, boolean client) throws Exception {
        final SslProvider provider = getProvider(config);

        final KeyStore keyStore =
                loadKeyStore(
                        config.get(SecurityOptions.SSL_INTERNAL_KEYSTORE_TYPE),
                        required(
                                config,
                                SecurityOptions.SSL_INTERNAL_KEYSTORE,
                                SecurityOptions.SSL_KEYSTORE),
                        required(
                                config,
                                SecurityOptions.SSL_INTERNAL_KEYSTORE_PASSWORD,
                                SecurityOptions.SSL_KEYSTORE_PASSWORD));
        final KeyManagerFactory keyManagerFactory =
                provider == SslProvider.JDK
                        ? KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm())
                        : new OpenSslX509KeyManagerFactory();
        keyManagerFactory.init(
                keyStore,
                required(
                                config,
                                SecurityOptions.SSL_INTERNAL_KEY_PASSWORD,
                                SecurityOptions.SSL_KEY_PASSWORD)
                        .toCharArray());

        final KeyStore trustStore =
                loadKeyStore(
                        config.get(SecurityOptions.SSL_INTERNAL_TRUSTSTORE_TYPE),
                        required(
                                config,
                                SecurityOptions.SSL_INTERNAL_TRUSTSTORE,
                                SecurityOptions.SSL_TRUSTSTORE),
                        required(
                                config,
                                SecurityOptions.SSL_INTERNAL_TRUSTSTORE_PASSWORD,
                                SecurityOptions.SSL_TRUSTSTORE_PASSWORD));
        final String fingerprint = config.get(SecurityOptions.SSL_INTERNAL_CERT_FINGERPRINT);
        final TrustManagerFactory trustManagerFactory =
                StringUtils.isNullOrWhitespaceOnly(fingerprint)
                        ? TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm())
                        : new FingerprintTrustManagerFactory(fingerprint.split(","));
        trustManagerFactory.init(trustStore);

        final SslContextBuilder builder =
                client
                        ? SslContextBuilder.forClient().keyManager(keyManagerFactory)
                        : SslContextBuilder.forServer(keyManagerFactory);
        return builder.trustManager(trustManagerFactory)
                .sslProvider(provider)
                .protocols(config.get(SecurityOptions.SSL_PROTOCOL).split(","))
                .ciphers(Arrays.asList(config.get(SecurityOptions.SSL_ALGORITHMS).split(",")))
                .clientAuth(ClientAuth.REQUIRE)
                .sessionCacheSize(config.get(SecurityOptions.SSL_INTERNAL_SESSION_CACHE_SIZE))
                .sessionTimeout(config.get(SecurityOptions.SSL_INTERNAL_SESSION_TIMEOUT) / 1000)
                .endpointIdentificationAlgorithm(null)
                .build();
    }

    static void applyTimeouts(SslHandler sslHandler, Configuration config) {
        final int handshakeTimeout = config.get(SecurityOptions.SSL_INTERNAL_HANDSHAKE_TIMEOUT);
        if (handshakeTimeout >= 0) {
            sslHandler.setHandshakeTimeoutMillis(handshakeTimeout);
        }
        final int closeNotifyTimeout =
                config.get(SecurityOptions.SSL_INTERNAL_CLOSE_NOTIFY_FLUSH_TIMEOUT);
        if (closeNotifyTimeout >= 0) {
            sslHandler.setCloseNotifyFlushTimeoutMillis(closeNotifyTimeout);
        }
    }

    private static SslProvider getProvider(Configuration config) {
        final String provider = config.get(SecurityOptions.SSL_PROVIDER);
        if (provider.equalsIgnoreCase("OPENSSL")) {
            if (!OpenSsl.isAvailable()) {
                throw new IllegalConfigurationException(
                        "openSSL not available", OpenSsl.unavailabilityCause());
            }
            return SslProvider.OPENSSL;
        } else if (provider.equalsIgnoreCase("JDK")) {
            return SslProvider.JDK;
        }
        throw new IllegalConfigurationException("Unknown SSL provider: %s", provider);
    }

    private static KeyStore loadKeyStore(String type, String path, String password)
            throws Exception {
        final KeyStore keyStore = KeyStore.getInstance(type);
        try (InputStream in = Files.newInputStream(Paths.get(path))) {
            keyStore.load(in, password.toCharArray());
        }
        return keyStore;
    }

    private static String required(
            Configuration config, ConfigOption<String> primary, ConfigOption<String> fallback) {
        final String value = config.get(primary, config.get(fallback));
        if (value == null) {
            throw new IllegalConfigurationException(
                    "The config option "
                            + primary.key()
                            + " or "
                            + fallback.key()
                            + " is missing.");
        }
        return value;
    }

    private NettyRpcSsl() {}
}
