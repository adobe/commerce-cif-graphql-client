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
package com.adobe.cq.commerce.graphql.client.impl;

import java.io.IOException;
import java.lang.reflect.Type;
import java.nio.charset.StandardCharsets;

import org.apache.http.HttpResponse;
import org.apache.http.HttpStatus;
import org.apache.http.StatusLine;
import org.apache.http.client.HttpClient;
import org.apache.http.util.EntityUtils;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.adobe.cq.commerce.graphql.client.*;
import com.adobe.cq.commerce.graphql.client.impl.circuitbreaker.CircuitBreakerService;
import com.adobe.cq.commerce.graphql.client.impl.circuitbreaker.ServerErrorException;
import com.adobe.cq.commerce.graphql.client.impl.circuitbreaker.ServiceUnavailableException;
import com.adobe.cq.commerce.graphql.client.impl.circuitbreaker.SocketTimeoutException;
import com.adobe.cq.commerce.graphql.client.impl.circuitbreaker.SocketTimeoutPolicy;
import dev.failsafe.CircuitBreakerOpenException;
import dev.failsafe.FailsafeException;

public class FaultTolerantExecutor extends DefaultExecutor {

    private static final Logger LOGGER = LoggerFactory.getLogger(FaultTolerantExecutor.class);

    private CircuitBreakerService circuitBreakerService;

    public FaultTolerantExecutor(HttpClient client, GraphqlClientMetrics metrics, GraphqlClientConfiguration configuration) {
        super(client, metrics, configuration);
        this.circuitBreakerService = new CircuitBreakerService(configuration);
    }

    // Visible for testing
    CircuitBreakerService getCircuitBreakerService() {
        return circuitBreakerService;
    }

    @Override
    public <T, U> GraphqlResponse<T, U> execute(GraphqlRequest request, Type typeOfT, Type typeofU, RequestOptions options) {
        RequestTimer timer = new RequestTimer(metrics);
        try {
            // Execute with fault-tolerant mechanism using circuit breaker policies
            return circuitBreakerService.executeWithPolicies(
                configuration.url(),
                () -> executeHttpRequest(request, typeOfT, typeofU, options, timer));
        } catch (CircuitBreakerOpenException e) {
            metrics.incrementRequestErrors();
            LOGGER.debug("Request to {} rejected without calling the backend: the {} circuit breaker of {} is {}", configuration.url(),
                circuitBreakerService.getPolicyName(e.getCircuitBreaker()), circuitBreakerService.getClientName(),
                e.getCircuitBreaker().getState());
            throw new GraphqlRequestException("GraphQL service temporarily unavailable (circuit breaker open). Please try again later.",
                timer.duration(), e);
        } catch (FailsafeException e) {
            // Safety net only: the circuit breakers don't wrap failures, so this is reached only if the HTTP call itself throws one
            metrics.incrementRequestErrors();
            LOGGER.warn("Unexpected failure while executing the GraphQL request to {}", configuration.url(), e);
            throw new GraphqlRequestException("Failed to execute GraphQL request: " + e.getMessage(), timer.duration(), e);
        }
    }

    private <T, U> GraphqlResponse<T, U> executeHttpRequest(GraphqlRequest request, Type typeOfT, Type typeofU, RequestOptions options,
        RequestTimer timer) {
        try {
            return client.execute(buildRequest(request, options), httpResponse -> {
                StatusLine statusLine = httpResponse.getStatusLine();
                int statusCode = statusLine.getStatusCode();
                // Handle server errors (5xx) - only for fault tolerant mode
                if (statusCode >= 500 && statusCode < 600) {
                    metrics.incrementRequestErrors(statusCode);
                    String responseBody = EntityUtils.toString(httpResponse.getEntity(), StandardCharsets.UTF_8);
                    String errorMessage = String.format("Server error %d: %s", statusCode, statusLine.getReasonPhrase());
                    LOGGER.warn("Received {} from endpoint {}", errorMessage, configuration.url());
                    // Special handling for 503 Service Unavailable
                    if (statusCode == HttpStatus.SC_SERVICE_UNAVAILABLE) {
                        throw new ServiceUnavailableException(errorMessage, responseBody, timer.duration());
                    }
                    throw new ServerErrorException(errorMessage, statusCode, responseBody, timer.duration());
                }
                if (HttpStatus.SC_OK == statusLine.getStatusCode()) {
                    return handleValidResponse(request, typeOfT, typeofU, options, httpResponse, timer);
                }
                throw handleErrorResponse(statusLine, timer);
            });
        } catch (java.net.SocketTimeoutException e) {
            metrics.incrementRequestErrors();
            LOGGER.warn("Read timeout after {}ms from endpoint {}: {}", timer.duration(), configuration.url(), e.getMessage());
            throw new SocketTimeoutException("Read timeout occurred while sending GraphQL request",
                "Timeout details: " + e.getMessage(), e, timer.duration());
        } catch (IOException e) {
            metrics.incrementRequestErrors();
            if (SocketTimeoutPolicy.isConnectionFailure(e)) {
                LOGGER.debug("Connection failure after {}ms to endpoint {}, counted by the socket timeout circuit breaker: {}",
                    timer.duration(), configuration.url(), e.toString());
            } else {
                LOGGER.debug("Request to {} failed, this failure doesn't affect the circuit breakers: {}", configuration.url(),
                    e.toString());
            }
            throw new GraphqlRequestException("Failed to send GraphQL request", timer.duration(), e);
        }
    }

    @Override
    protected <T, U> GraphqlResponse<T, U> handleValidResponse(GraphqlRequest request, Type typeOfT, Type typeofU, RequestOptions options,
        HttpResponse httpResponse, RequestTimer timer) {
        try {
            return super.handleValidResponse(request, typeOfT, typeofU, options, httpResponse, timer);
        } catch (GraphqlRequestException e) {
            if (e.getCause() instanceof java.net.SocketTimeoutException) {
                LOGGER.debug("Read timeout after {}ms while reading the response body from endpoint {}, counted by the socket timeout "
                    + "circuit breaker: {}", timer.duration(), configuration.url(), e.getCause().getMessage());
            }
            throw e;
        }
    }

    private GraphqlRequestException handleErrorResponse(StatusLine statusLine, RequestTimer timer) {
        metrics.incrementRequestErrors(statusLine.getStatusCode());
        throw new GraphqlRequestException("GraphQL query failed with response code " + statusLine.getStatusCode(), timer.duration());
    }
}
