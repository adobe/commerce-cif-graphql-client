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

import java.util.Arrays;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.adobe.cq.commerce.graphql.client.GraphqlClientConfiguration;
import dev.failsafe.CircuitBreaker;
import dev.failsafe.CircuitBreakerOpenException;
import dev.failsafe.Execution;

/**
 * Orchestrates circuit breaker policies for fault-tolerant GraphQL request execution.
 * Combines policies with explicit accounting so unrelated failures are neither successes nor failures for a breaker.
 */
public class CircuitBreakerService {
    private static final Logger LOGGER = LoggerFactory.getLogger(CircuitBreakerService.class);

    private final List<PolicyState> circuitBreakers;
    private final Map<CircuitBreaker<?>, String> policyNames = new IdentityHashMap<>();
    private final String clientName;
    // Builds the breaker states only when a debug message is actually logged
    private final Object states = new Object() {
        @Override
        public String toString() {
            return circuitBreakers.stream()
                .map(state -> policyNames.get(state.breaker) + "=" + state.breaker.getState())
                .collect(Collectors.joining(", ", "[", "]"));
        }
    };

    /**
     * Creates the service with the circuit breaker settings of the given GraphQL client configuration.
     *
     * @param graphqlClientConfiguration the OSGi configuration of the GraphQL client
     */
    public CircuitBreakerService(GraphqlClientConfiguration graphqlClientConfiguration) {
        // Several clients can share an identifier and URL (e.g. the CIF add-on and project configurations), the ranking tells them apart
        this.clientName = "'" + graphqlClientConfiguration.identifier() + "' (ranking " + graphqlClientConfiguration.service_ranking()
            + ", " + graphqlClientConfiguration.url() + ")";
        Configuration configuration = new Configuration(graphqlClientConfiguration);
        Configuration.ServiceUnavailableConfig serviceUnavailableConfig = configuration.getServiceUnavailableConfig();
        Configuration.ServerErrorConfig serverErrorConfig = configuration.getServerErrorConfig();
        Configuration.SocketTimeoutConfig socketTimeoutConfig = configuration.getSocketTimeoutConfig();

        // Create policies with their configurations
        List<Policy> policies = Arrays.asList(
            new ServiceUnavailablePolicy(serviceUnavailableConfig, clientName),
            new ServerErrorPolicy(serverErrorConfig, clientName),
            new SocketTimeoutPolicy(socketTimeoutConfig, clientName));

        // Create circuit breakers from policies
        this.circuitBreakers = policies.stream()
            .map(policy -> {
                CircuitBreaker<Object> breaker = policy.createCircuitBreaker();
                policyNames.put(breaker, policy.getPolicyName());
                LOGGER.debug("Created circuit breaker for policy: {}", policy.getPolicyName());
                return new PolicyState(policy, breaker);
            })
            .collect(Collectors.toList());

        LOGGER.info("Initialized CircuitBreakerService for {} with {} policies: "
            + "socket timeout [failureThreshold={}, initialDelayMs={}, maxDelayMs={}, delayMultiplier={}, successThreshold={}], "
            + "503 [failureThreshold={}, initialDelayMs={}, maxDelayMs={}, delayMultiplier={}, successThreshold={}], "
            + "5xx [failureThreshold={}, delayMs={}, successThreshold={}]",
            clientName, policies.size(),
            socketTimeoutConfig.getThreshold(), socketTimeoutConfig.getInitialDelayMs(), socketTimeoutConfig.getMaxDelayMs(),
            socketTimeoutConfig.getDelayMultiplier(), socketTimeoutConfig.getSuccessThreshold(),
            serviceUnavailableConfig.getThreshold(), serviceUnavailableConfig.getInitialDelayMs(), serviceUnavailableConfig.getMaxDelayMs(),
            serviceUnavailableConfig.getDelayMultiplier(), serviceUnavailableConfig.getSuccessThreshold(),
            serverErrorConfig.getThreshold(), serverErrorConfig.getDelayMs(), serverErrorConfig.getSuccessThreshold());
    }

    /**
     * Executes a supplier with all configured circuit breaker policies.
     * All policies must permit execution. Only matching failures and completed responses are recorded.
     * 
     * @param endpointUrl the endpoint URL for logging purposes
     * @param supplier the supplier to execute
     * @return the result of the supplier execution
     */
    public <T> T executeWithPolicies(String endpointUrl, java.util.function.Supplier<T> supplier) {
        LOGGER.debug("Executing request to {} with circuit breaker states {}", endpointUrl, states);

        long[] generations = acquirePermits();
        Throwable failure = null;
        try {
            return supplier.get();
        } catch (RuntimeException | Error e) {
            failure = e;
            throw e;
        } finally {
            recordOutcome(generations, failure);
        }
    }

    /*
     * Failsafe's composed execution records unhandled exceptions as successes and has no public neutral-outcome/permit-release
     * API. Use its manual recording API and manage probe admission here. Never hold this lock during the HTTP request.
     */
    private synchronized long[] acquirePermits() {
        long[] generations = new long[circuitBreakers.size()];
        for (PolicyState state : circuitBreakers) {
            state.refresh();
            if (state.breaker.isOpen() && state.breaker.getRemainingDelay().isZero()) {
                state.breaker.halfOpen();
                state.refresh();
            }
            if (state.breaker.isOpen() || (state.breaker.isHalfOpen()
                && state.activeProbes + state.breaker.getSuccessCount() >= state.breaker.getConfig().getSuccessThreshold())) {
                throw new CircuitBreakerOpenException(state.breaker);
            }
        }
        // Reserve only after every policy has admitted the request, avoiding leaked probes when another breaker rejects it.
        for (int i = 0; i < circuitBreakers.size(); i++) {
            PolicyState state = circuitBreakers.get(i);
            generations[i] = state.generation;
            if (state.breaker.isHalfOpen()) {
                state.activeProbes++;
            }
        }
        return generations;
    }

    private synchronized void recordOutcome(long[] generations, Throwable failure) {
        for (int i = 0; i < circuitBreakers.size(); i++) {
            PolicyState state = circuitBreakers.get(i);
            state.refresh();
            // A request admitted in an earlier state must not close or re-open a new recovery cycle.
            if (generations[i] != state.generation) {
                continue;
            }
            if (state.breaker.isHalfOpen()) {
                state.activeProbes--;
            }
            if (failure == null) {
                state.breaker.recordSuccess();
            } else if (state.policy.handles(failure)) {
                // Execution supplies the context required by Failsafe's progressive delay function.
                Execution.of(state.breaker).recordException(failure);
            }
            state.refresh();
        }
    }

    private static final class PolicyState {
        private final Policy policy;
        private final CircuitBreaker<Object> breaker;
        private CircuitBreaker.State observedState;
        private long generation;
        private int activeProbes;

        private PolicyState(Policy policy, CircuitBreaker<Object> breaker) {
            this.policy = policy;
            this.breaker = breaker;
            observedState = breaker.getState();
        }

        private void refresh() {
            if (observedState != breaker.getState()) {
                observedState = breaker.getState();
                generation++;
                activeProbes = 0;
            }
        }
    }

    /**
     * Returns the name of the policy that created the given circuit breaker, for example to log which breaker rejected a request.
     *
     * @param circuitBreaker a circuit breaker, typically from {@link dev.failsafe.CircuitBreakerOpenException#getCircuitBreaker()}
     * @return the policy name, or {@code "unknown"} if the breaker was not created by this service
     */
    public String getPolicyName(CircuitBreaker<?> circuitBreaker) {
        return policyNames.getOrDefault(circuitBreaker, "unknown");
    }

    /**
     * Returns the circuit breaker created by the given policy, for example to check its state.
     *
     * @param policyName a policy name, for example {@code "SocketTimeout"}
     * @return the circuit breaker, or {@code null} if no policy has this name
     */
    // Visible for testing
    public CircuitBreaker<?> getCircuitBreaker(String policyName) {
        return circuitBreakers.stream().map(state -> state.breaker)
            .filter(breaker -> policyName.equals(policyNames.get(breaker))).findFirst().orElse(null);
    }

    /**
     * @return the name of the GraphQL client used in log messages
     */
    public String getClientName() {
        return clientName;
    }
}
