/*******************************************************************************
 *
 *    Copyright 2025 Adobe. All rights reserved.
 *    This file is licensed to you under the Apache License, Version 2.0 (the "License");
 *    you may not use this file except in compliance with the License. You may obtain a copy
 *    of the License at http://www.apache.org/licenses/LICENSE-2.0
 *
 *    Unless required by applicable law or agreed to in writing, software distributed under
 *    the License is distributed on an "AS IS" BASIS, WITHOUT WARRANTIES OR REPRESENTATIONS
 *    OF ANY KIND, either express or implied. See the License for the specific language
 *    governing permissions and limitations under the License.
 *
 ******************************************************************************/
package com.adobe.cq.commerce.graphql.client.impl.circuitbreaker;

import java.net.ConnectException;
import java.net.NoRouteToHostException;
import java.net.UnknownHostException;
import java.time.Duration;
import java.util.concurrent.atomic.AtomicInteger;

import org.apache.http.conn.ConnectTimeoutException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.adobe.cq.commerce.graphql.client.GraphqlRequestException;
import dev.failsafe.CircuitBreaker;

/**
 * Circuit breaker policy for read timeouts and connection failures, including connection-pool timeouts.
 * Uses progressive delay strategy where delays increase with each failure attempt.
 */
public class SocketTimeoutPolicy implements Policy {
    private static final Logger LOGGER = LoggerFactory.getLogger(SocketTimeoutPolicy.class);

    private final Configuration.SocketTimeoutConfig config;
    // Shared by all request threads; AtomicInteger prevents lost updates. Failsafe computes the delay inside its lock but
    // calls onHalfOpen after releasing it, so in a rare race a re-opened breaker may use a delay one step too short (harmless).
    private final AtomicInteger currentAttempt = new AtomicInteger(1);

    private final String clientName;

    public SocketTimeoutPolicy(Configuration.SocketTimeoutConfig config, String clientName) {
        this.config = config;
        this.clientName = clientName;
    }

    @Override
    public CircuitBreaker<Object> createCircuitBreaker() {
        return CircuitBreaker.builder()
            .handleIf(this::handles)
            .withFailureThreshold(config.getThreshold())
            .withDelayFn(context -> Duration.ofMillis(calculateDelayMs()))
            .onOpen(event -> LOGGER.warn("Socket timeout circuit breaker OPENED for {} (previous state: {}, failure threshold: {}). "
                + "Requests fail fast without calling the backend until the next probe.", clientName, event.getPreviousState(),
                config.getThreshold()))
            .onHalfOpen(event -> onHalfOpen())
            .onClose(event -> onClose())
            .withSuccessThreshold(config.getSuccessThreshold())
            .build();
    }

    long calculateDelayMs() {
        int attempt = currentAttempt.get();
        long delay = (long) (config.getInitialDelayMs() * Math.pow(config.getDelayMultiplier(), (double) (attempt - 1)));
        long finalDelay = Math.min(delay, config.getMaxDelayMs());
        LOGGER.info("Socket timeout circuit breaker for {} - attempt {} - progressive delay: {}ms", clientName, attempt, finalDelay);
        return finalDelay;
    }

    void onHalfOpen() {
        int attempt = currentAttempt.incrementAndGet();
        LOGGER.info("Socket timeout circuit breaker HALF-OPEN for {} - allowing {} probe request(s), attempt {}", clientName,
            config.getSuccessThreshold(), attempt);
    }

    void onClose() {
        LOGGER.info("Socket timeout circuit breaker CLOSED for {} - the probe request(s) succeeded", clientName);
        currentAttempt.set(1);
    }

    int getCurrentAttempt() {
        return currentAttempt.get();
    }

    @Override
    public String getPolicyName() {
        return "SocketTimeout";
    }

    @Override
    public Class<? extends Exception> getHandledException() {
        return SocketTimeoutException.class;
    }

    @Override
    public boolean handles(Throwable failure) {
        if (Policy.super.handles(failure)) {
            return true;
        }
        if (!(failure instanceof GraphqlRequestException)) {
            return false;
        }
        Throwable cause = failure.getCause();
        // Read timeouts while reading an HTTP 200 response body are wrapped by DefaultExecutor
        return cause instanceof java.net.SocketTimeoutException || isConnectionFailure(cause);
    }

    /**
     * Returns whether no connection to the GraphQL server could be established: the host name could not be resolved, the host
     * could not be reached, the connection was refused or timed out, or no pooled connection became available in time.
     *
     * @param exception an exception thrown by the HTTP client
     * @return {@code true} if the exception counts toward the socket timeout circuit breaker
     */
    public static boolean isConnectionFailure(Throwable exception) {
        // ConnectionPoolTimeoutException extends ConnectTimeoutException
        return exception instanceof ConnectException || exception instanceof ConnectTimeoutException
            || exception instanceof NoRouteToHostException || exception instanceof UnknownHostException;
    }
}
