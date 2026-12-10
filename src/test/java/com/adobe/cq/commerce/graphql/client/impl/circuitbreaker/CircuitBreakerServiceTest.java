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

import java.io.IOException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import org.apache.http.conn.ConnectionPoolTimeoutException;
import org.junit.Before;
import org.junit.Test;

import com.adobe.cq.commerce.graphql.client.GraphqlClientConfiguration;
import com.adobe.cq.commerce.graphql.client.GraphqlRequestException;
import dev.failsafe.CircuitBreaker;
import dev.failsafe.CircuitBreakerOpenException;

import static org.junit.Assert.*;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Tests for CircuitBreakerService with optimized coverage focusing on core functionality.
 */
public class CircuitBreakerServiceTest {

    private CircuitBreakerService circuitBreakerService;

    @Before
    public void setUp() {
        // Unset circuit breaker settings, so the defaults are used
        circuitBreakerService = new CircuitBreakerService(mock(GraphqlClientConfiguration.class));
    }

    @Test
    public void testServiceCreation() {
        assertNotNull("Service should be created successfully", circuitBreakerService);
    }

    @Test
    public void testExecuteWithPoliciesSuccess() throws Exception {
        String result = circuitBreakerService.executeWithPolicies("http://test.com", () -> "success");
        assertEquals("success", result);
    }

    @Test
    public void testExecuteWithPoliciesWithServiceUnavailable() throws IOException {
        try {
            circuitBreakerService.executeWithPolicies("http://test.com", () -> {
                throw new ServiceUnavailableException("Service unavailable", "Service down");
            });
            fail("Expected ServiceUnavailableException to be thrown");
        } catch (ServiceUnavailableException e) {
            assertEquals("Service unavailable", e.getMessage());
            assertEquals("Service down", e.getResponseBody());
        }
    }

    @Test
    public void testExecuteWithPoliciesWithServerError() throws IOException {
        try {
            circuitBreakerService.executeWithPolicies("http://test.com", () -> {
                throw new ServerErrorException("Server error", 500, "Internal server error");
            });
            fail("Expected ServerErrorException to be thrown");
        } catch (ServerErrorException e) {
            assertEquals("Server error", e.getMessage());
            assertEquals(500, e.getStatusCode());
            assertEquals("Internal server error", e.getResponseBody());
        }
    }

    @Test
    public void testExecuteWithPoliciesWithSocketTimeout() throws IOException {
        try {
            circuitBreakerService.executeWithPolicies("http://test.com", () -> {
                throw new SocketTimeoutException("Socket timeout", "Connection timed out", 5000L);
            });
            fail("Expected SocketTimeoutException to be thrown");
        } catch (SocketTimeoutException e) {
            assertEquals("Socket timeout", e.getMessage());
            assertEquals("Connection timed out", e.getDetails());
            assertEquals(5000L, e.getDuration());
        }
    }

    @Test
    public void testAllThreeCircuitBreakerPolicies() {
        // Test that all three circuit breaker policies are integrated and handle their respective exceptions

        // Test ServiceUnavailable handling
        try {
            circuitBreakerService.executeWithPolicies("http://test.com", () -> {
                throw new ServiceUnavailableException("Service down", "Maintenance mode");
            });
            fail("Expected ServiceUnavailableException");
        } catch (ServiceUnavailableException e) {
            assertEquals("Service down", e.getMessage());
        }

        // Test ServerError handling
        try {
            circuitBreakerService.executeWithPolicies("http://test.com", () -> {
                throw new ServerErrorException("Internal error", 500, "Database unavailable");
            });
            fail("Expected ServerErrorException");
        } catch (ServerErrorException e) {
            assertEquals("Internal error", e.getMessage());
        }

        // Test SocketTimeout handling
        try {
            circuitBreakerService.executeWithPolicies("http://test.com", () -> {
                throw new SocketTimeoutException("Timeout", "Connection timeout", 10000L);
            });
            fail("Expected SocketTimeoutException");
        } catch (SocketTimeoutException e) {
            assertEquals("Timeout", e.getMessage());
        }
    }

    @Test
    public void testAlternatingFailuresPreserveSeparateCounts() {
        configure(3, 1);
        RuntimeException[] failures = {
            new SocketTimeoutException("timeout", "read"),
            new ServiceUnavailableException("unavailable", ""),
            new ServerErrorException("server error", 500, "")
        };
        for (int i = 0; i < 2; i++) {
            for (RuntimeException failure : failures) {
                executeFailure(failure);
            }
        }
        for (String name : new String[] { "SocketTimeout", "ServiceUnavailable", "ServerError" }) {
            assertEquals(2, breaker(name).getFailureCount());
            assertTrue(breaker(name).isClosed());
        }
        executeFailure(failures[0]);
        assertTrue(breaker("SocketTimeout").isOpen());
        assertRejected();
        assertEquals(2, breaker("ServiceUnavailable").getFailureCount());
        assertEquals(2, breaker("ServerError").getFailureCount());
    }

    @Test
    public void testPoolExhaustionInterleavedWithReadTimeoutsOpensTimeoutBreaker() {
        configure(4, 1);
        for (int i = 0; i < 2; i++) {
            executeFailure(new GraphqlRequestException("pool exhausted", 0, new ConnectionPoolTimeoutException("pool")));
            executeFailure(new SocketTimeoutException("timeout", "read"));
        }
        assertTrue(breaker("SocketTimeout").isOpen());
        assertRejected();
    }

    @Test
    public void testUnrelatedExceptionsAreNeutralAndSuccessfulResponseResetsCounts() {
        configure(2, 1);
        executeFailure(new ServiceUnavailableException("unavailable", ""));
        executeFailure(new GraphqlRequestException("HTTP 400", 0));
        executeFailure(new GraphqlRequestException("other I/O", 0, new IOException("reset")));
        assertEquals(1, breaker("ServiceUnavailable").getFailureCount());
        circuitBreakerService.executeWithPolicies("test", () -> "ok");
        executeFailure(new ServiceUnavailableException("unavailable", ""));
        assertTrue(breaker("ServiceUnavailable").isClosed());
        executeFailure(new ServiceUnavailableException("unavailable", ""));
        assertTrue(breaker("ServiceUnavailable").isOpen());
    }

    @Test
    public void testUnrelatedHalfOpenFailuresReleaseProbesWithoutClosing() {
        for (String name : new String[] { "SocketTimeout", "ServiceUnavailable", "ServerError" }) {
            configure(10, 2);
            CircuitBreaker<?> breaker = breaker(name);
            breaker.open();
            breaker.halfOpen();
            for (int i = 0; i < 5; i++) {
                executeFailure(new GraphqlRequestException("HTTP 400", 0));
                assertTrue(breaker.isHalfOpen());
                assertEquals(0, breaker.getSuccessCount());
                assertEquals(0, breaker.getFailureCount());
            }
            circuitBreakerService.executeWithPolicies("test", () -> "ok");
            assertTrue(breaker.isHalfOpen());
            executeFailure(new GraphqlRequestException("HTTP 400", 0));
            assertEquals(1, breaker.getSuccessCount());
            circuitBreakerService.executeWithPolicies("test", () -> "ok");
            assertTrue(breaker.isClosed());
        }
    }

    @Test
    public void testOtherPolicyFailureDoesNotCloseHalfOpenBreaker() {
        configure(3, 1);
        CircuitBreaker<?> unavailable = breaker("ServiceUnavailable");
        unavailable.open();
        unavailable.halfOpen();
        executeFailure(new SocketTimeoutException("timeout", "read"));
        assertTrue(unavailable.isHalfOpen());
        executeFailure(new ServiceUnavailableException("unavailable", ""));
        assertTrue(unavailable.isOpen());
    }

    @Test
    public void testInnerBreakerRejectionDoesNotLeakOuterProbeOrResetCounts() {
        configure(3, 1);
        CircuitBreaker<?> unavailable = breaker("ServiceUnavailable");
        unavailable.open();
        unavailable.halfOpen();
        executeFailure(new SocketTimeoutException("timeout", "read"));
        breaker("SocketTimeout").open();
        for (int i = 0; i < 3; i++) {
            assertRejected();
            assertTrue(unavailable.isHalfOpen());
            assertEquals(0, unavailable.getSuccessCount());
        }
        breaker("SocketTimeout").close();
        circuitBreakerService.executeWithPolicies("test", () -> "ok");
        assertTrue(unavailable.isClosed());
    }

    @Test
    public void testHalfOpenProbeLimitAndRecoveryThreshold() {
        configure(3, 2);
        CircuitBreaker<?> unavailable = breaker("ServiceUnavailable");
        unavailable.open();
        unavailable.halfOpen();
        circuitBreakerService.executeWithPolicies("test", () -> {
            circuitBreakerService.executeWithPolicies("test", () -> {
                assertRejected();
                return "second probe";
            });
            assertTrue(unavailable.isHalfOpen());
            assertRejected();
            return "first probe";
        });
        assertTrue(unavailable.isClosed());
    }

    @Test
    public void testConcurrentNeutralProbesReleaseTheirSlots() throws Exception {
        configure(3, 2);
        CircuitBreaker<?> unavailable = breaker("ServiceUnavailable");
        unavailable.open();
        unavailable.halfOpen();
        CountDownLatch started = new CountDownLatch(2);
        CountDownLatch release = new CountDownLatch(1);
        ExecutorService callers = Executors.newFixedThreadPool(2);
        try {
            Future<?> first = callers.submit(() -> executeNeutralProbe(started, release));
            Future<?> second = callers.submit(() -> executeNeutralProbe(started, release));
            assertTrue("Both probes must run concurrently", started.await(5, TimeUnit.SECONDS));
            assertRejected();
            release.countDown();
            first.get(5, TimeUnit.SECONDS);
            second.get(5, TimeUnit.SECONDS);
            assertTrue(unavailable.isHalfOpen());
            assertEquals(0, unavailable.getSuccessCount());
            circuitBreakerService.executeWithPolicies("test", () -> "ok");
            assertTrue(unavailable.isHalfOpen());
            circuitBreakerService.executeWithPolicies("test", () -> "ok");
            assertTrue(unavailable.isClosed());
        } finally {
            release.countDown();
            callers.shutdownNow();
        }
    }

    private void executeNeutralProbe(CountDownLatch started, CountDownLatch release) {
        try {
            circuitBreakerService.executeWithPolicies("test", () -> {
                started.countDown();
                try {
                    assertTrue("Probe must be released", release.await(5, TimeUnit.SECONDS));
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new AssertionError(e);
                }
                throw new GraphqlRequestException("HTTP 400", 0);
            });
            fail("Expected neutral request failure");
        } catch (GraphqlRequestException expected) {
            assertEquals("HTTP 400", expected.getMessage());
        }
    }

    @Test
    public void testLateSuccessFromClosedStateDoesNotCloseNewHalfOpenCycle() {
        configure(1, 1);
        CircuitBreaker<?> unavailable = breaker("ServiceUnavailable");
        circuitBreakerService.executeWithPolicies("test", () -> {
            executeFailure(new ServiceUnavailableException("unavailable", ""));
            unavailable.halfOpen();
            executeFailure(new GraphqlRequestException("HTTP 400", 0));
            return "late success";
        });
        assertTrue(unavailable.isHalfOpen());
        assertEquals(0, unavailable.getSuccessCount());
        circuitBreakerService.executeWithPolicies("test", () -> "recovered");
        assertTrue(unavailable.isClosed());
    }

    private void configure(int failureThreshold, int successThreshold) {
        GraphqlClientConfiguration config = mock(GraphqlClientConfiguration.class);
        String progressive = failureThreshold + ":60000:60000:1:" + successThreshold;
        when(config.circuitBreakerSocketTimeout()).thenReturn(progressive);
        when(config.circuitBreakerServiceUnavailable()).thenReturn(progressive);
        when(config.circuitBreakerServerError()).thenReturn(failureThreshold + ":60000:" + successThreshold);
        circuitBreakerService = new CircuitBreakerService(config);
    }

    private CircuitBreaker<?> breaker(String name) {
        return circuitBreakerService.getCircuitBreaker(name);
    }

    private void executeFailure(RuntimeException failure) {
        try {
            circuitBreakerService.executeWithPolicies("test", () -> {
                throw failure;
            });
            fail("Expected request failure");
        } catch (RuntimeException e) {
            assertSame(failure, e);
        }
    }

    private void assertRejected() {
        AtomicBoolean called = new AtomicBoolean();
        try {
            circuitBreakerService.executeWithPolicies("test", () -> {
                called.set(true);
                return "unexpected";
            });
            fail("Expected circuit breaker rejection");
        } catch (CircuitBreakerOpenException expected) {
            assertFalse(called.get());
        }
    }
}
