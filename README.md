[![GitHub Actions](https://github.com/adobe/commerce-cif-graphql-client/actions/workflows/ci.yml/badge.svg)](https://github.com/adobe/commerce-cif-graphql-client/actions/workflows/ci.yml)
[![codecov](https://codecov.io/gh/adobe/commerce-cif-graphql-client/branch/master/graph/badge.svg)](https://codecov.io/gh/adobe/commerce-cif-graphql-client)
[![Maven Central](https://img.shields.io/maven-central/v/com.adobe.commerce.cif/graphql-client.svg)](https://search.maven.org/search?q=g:com.adobe.commerce.cif%20AND%20a:graphql-client)

# GraphQL client

This project is a GraphQL client for AEM. It is an OSGi bundle that can be instantiated with an OSGi configuration in the AEM OSGi configuration console. It can also be instantiated directly with java code.

## Installation

To build and install the latest version in a running AEM instance, simply do

```
mvn clean install sling:install
```
This installs everything by default to `localhost:4502` without any context path. You can also configure the install location with the following maven properties:
* `aem.host`: the name of the AEM instance
* `aem.port`: the port number of the AEM instance
* `aem.contextPath`: the context path (if any) of your AEM instance, starting with `/`

## Using the GraphQL client

To use this library in your project, just add the following maven dependency to your project and install the bundle in your AEM instance:

```xml
<dependency>
    <groupId>com.adobe.commerce.cif</groupId>
    <artifactId>graphql-client</artifactId>
    <version>...</version>
    <scope>provided</scope>
</dependency>
```

You'll then have to setup and configure the client in your AEM instance.

## OSGi configuration

To instantiate instances of this GraphQL client, simply go the AEM OSGi configuration console and look for "GraphQL Client Configuration Factory". Add a configuration and set the following mandatory parameters:
* `identifier`: must be unique among all GraphQL clients.
* `url`: the URL of the GraphQL server endpoint used by this client.
* `httpMethod`: the default HTTP method used to send requests, can be either GET or POST. This can be overriden on a request basis.

The `identifier` is used by the adapter factory to resolve clients via the `cq:graphqlClient` property set on any JCR node. When this is set on a resource or the resource ancestors, one can write `GraphqlClient client = resource.adaptTo(GraphqlClient.class);`.

### Caching

Starting with version `1.4.0`, the client can cache GraphQL `query` requests based on the `cacheConfigurations` parameter. This supports the configuration of multiple caches, each being identified by a name and having its own set of caching parameters. This ensures that multiple components and services using cached data can have their own caching strategy and that those will not collide, for example when one component/service starves a common cache with a very large amount of requests. On the Java side, caching is controlled by the `CachingStrategy` class that can be set in the `RequestOptions` class.

Because of the limitations of the AEM OSGi configuration console when defining multiple parameters with multiple values, each cache configuration entry must be specified with the following format:
* `NAME:ENABLE:MAXSIZE:TIMEOUT` like for example `mycache:true:1000:60` where each attribute is defined as:
  * NAME (String) : the name of the cache
  * ENABLE (true|false) : enables or disables that cache entry (useful to temporarily disable a cache)
  * MAXSIZE (Integer) : the maximum size of the cache in number of entries
  * TIMEOUT (Integer) : the timeout for each cache entry, in seconds

Note that even if it is enabled, a cache is only used if the `RequestOptions` set by the caller component/service defines the cache name and explicitly sets the `DataFetchingPolicy` to `CACHE_FIRST`. This ensures that the behavior of the client is backwards compatible (= caching is skipped by default). In addition, a caller can explicitly set the `DataFetchingPolicy` to `NETWORK_ONLY` to skip caching programmatically, even if caching is enabled in the OSGi configuration.

### Circuit breaker (fault-tolerant fallback)

Setting `enableFaultTolerantFallback` to `true` protects AEM when the GraphQL server is slow or failing. It is disabled by default. Three circuit breakers separately count failures of the client: read timeouts and connection failures, HTTP 503 responses and other HTTP 5xx responses. When a breaker opens, requests fail immediately with a `GraphqlRequestException` instead of waiting for the server, so AEM request threads are not blocked. After a delay, the breaker becomes half-open and lets trial requests through: `SUCCESS_THRESHOLD` successful responses close it, a failure of its own type opens it again.

Starting with version `1.12.0`, each breaker is configured by one colon-separated value:
* `circuitBreakerSocketTimeout` and `circuitBreakerServiceUnavailable`: `FAILURE_THRESHOLD:INITIAL_DELAY_MS:MAX_DELAY_MS:DELAY_MULTIPLIER:SUCCESS_THRESHOLD`, default `3:20000:180000:1.5:1`. The open delay is multiplied by `DELAY_MULTIPLIER` each time the breaker opens again without closing in between, up to `MAX_DELAY_MS`.
* `circuitBreakerServerError`: `FAILURE_THRESHOLD:DELAY_MS:SUCCESS_THRESHOLD`, default `3:10000:1`.

Every part must be present, but a part can be left empty, for example `5::::` to change only the failure threshold of the socket timeout breaker. Empty parts use their default. Invalid parts (not a number, below 1, or a `DELAY_MULTIPLIER` below 1.0) use their default and are logged at WARN. A value with a different number of parts than its format is ignored completely and logged at WARN, because the two formats are different. Values that are too large are capped and logged at WARN: `FAILURE_THRESHOLD` at 1000, `SUCCESS_THRESHOLD` at 10 (a half-open breaker lets that many trial requests through at the same time) and the delays at 86400000 (1 day). A `MAX_DELAY_MS` smaller than `INITIAL_DELAY_MS` is raised to `INITIAL_DELAY_MS`.

How each outcome of a request is counted:

| Outcome | Socket timeout breaker | HTTP 503 breaker | Other HTTP 5xx breaker |
|---|---|---|---|
| HTTP 200 response read and parsed, also when it contains GraphQL errors | success | success | success |
| Read timeout, also while reading an HTTP 200 response body | failure | ignored | ignored |
| Connection failure: connection refused, connect timeout (also during the TLS handshake), connection pool timeout, unknown host, no route to host | failure | ignored | ignored |
| HTTP 503 | ignored | failure | ignored |
| HTTP 500-599 except 503 | ignored | ignored | failure |
| Anything else, for example HTTP 4xx (also 429), other non-200 responses, a connection reset, no response or an incomplete response body, TLS certificate errors, a response that isn't valid JSON, or a request rejected by another open breaker | ignored | ignored | ignored |

* A breaker opens after `FAILURE_THRESHOLD` failures of its type without a success in between. Ignored outcomes don't count and don't reset the count, so a server that alternates between timeouts and HTTP 503 opens a breaker too. A success resets the count of every breaker.
* A half-open breaker lets at most `SUCCESS_THRESHOLD` trial requests run at the same time and rejects the others. A trial request with an ignored outcome frees its slot without closing the breaker, so the breaker stays half-open until enough trial requests succeed or one fails with its failure type.
* Connection refused and unknown hosts fail quickly anyway. Counting them stops the requests to an unreachable server, but after the server is reachable again requests are still rejected until the open delay has passed.

Things to know before enabling it:
* The state is kept per GraphQL client and per AEM instance (pod), so each publish instance opens its breakers on its own.
* The `graphql-client.request.duration` metric is recorded after reading an HTTP 200 response body, before JSON parsing. Connection/read failures, non-200 responses and breaker rejections are excluded.
* While a breaker is open, components render without commerce data. Make sure that such degraded pages are not cached by the dispatcher or the CDN, for example by returning an error status for them. Catalog-page status handling depends on the installed components: [adobe/aem-core-cif-components#1105](https://github.com/adobe/aem-core-cif-components/pull/1105), merged after 2.19.2, adds configurable HTTP 503 handling when `wcmmode=disabled`, including on author. Check whether the installed version includes that change and how it is configured. Venia has a separate catalog-page error filter. Ordinary content pages with commerce carousels or teasers may still return HTTP 200 and need their own degraded-response caching strategy.
* State changes are logged at WARN (open) and INFO (half-open, closed) by the `com.adobe.cq.commerce.graphql.client.impl.circuitbreaker` package. `FaultTolerantExecutor` logs HTTP 5xx responses and read timeouts before the response headers at WARN, but connection failures, read timeouts while reading a response body and rejected requests only at DEBUG. If the socket timeout breaker opens without "Read timeout" warnings before it, enable DEBUG logging for `com.adobe.cq.commerce.graphql.client.impl.FaultTolerantExecutor` to see the failures that opened it.

## Releases to Maven Central

Releases are triggered by manually running `mvn release:prepare release:clean` on the `master` branch. This automatically pushes a commit with a release git tag like `graphql-client-x.y.z.` which triggers a dedicated `GitHub Actions` build that performs the deployment of the artifact to Maven Central.

## Code Formatting
You can find the code formatting rules in the `eclipse-formatter.xml` file. The code formatting is automatically checked for each build. To automatically format your code, please run:
```bash
mvn clean install -Pformat-code
```

### Contributing
 
Contributions are welcomed! Read the [Contributing Guide](.github/CONTRIBUTING.md) for more information.
 
### Licensing
 
This project is licensed under the Apache V2 License. See [LICENSE](LICENSE) for more information.
