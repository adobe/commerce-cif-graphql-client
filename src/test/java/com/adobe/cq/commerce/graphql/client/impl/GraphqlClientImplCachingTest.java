/*******************************************************************************
 *
 *    Copyright 2020 Adobe. All rights reserved.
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

import java.lang.reflect.Field;
import java.util.Arrays;
import java.util.Collections;
import java.util.Locale;

import org.apache.commons.lang3.ArrayUtils;
import org.apache.http.Header;
import org.apache.http.HttpStatus;
import org.apache.http.client.ResponseHandler;
import org.apache.http.client.methods.HttpUriRequest;
import org.apache.http.impl.client.CloseableHttpClient;
import org.apache.http.impl.client.HttpClientBuilder;
import org.apache.http.message.BasicHeader;
import org.apache.http.osgi.services.HttpClientBuilderFactory;
import org.junit.Before;
import org.junit.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.Mockito;
import org.mockito.MockitoAnnotations;
import org.osgi.framework.BundleContext;

import com.adobe.cq.commerce.graphql.client.CachingStrategy;
import com.adobe.cq.commerce.graphql.client.CachingStrategy.DataFetchingPolicy;
import com.adobe.cq.commerce.graphql.client.GraphqlRequest;
import com.adobe.cq.commerce.graphql.client.GraphqlResponse;
import com.adobe.cq.commerce.graphql.client.RequestOptions;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

public class GraphqlClientImplCachingTest {

    private static class Data {
        String text;
        Integer count;
    }

    private static class Error {
        String message;
    }

    private GraphqlClientImpl graphqlClient;
    private GraphqlRequest dummy = new GraphqlRequest("{dummy}");

    private static final String MY_CACHE = "mycache";
    private static final String MY_DISABLED_CACHE = "mydisabledcache";
    private CloseableHttpClient httpClient;

    @Before
    public void setUp() throws Exception {
        MockitoAnnotations.initMocks(this);

        httpClient = Mockito.mock(CloseableHttpClient.class);
        // Mock HttpClientBuilderFactory to return our mocked HttpClient
        HttpClientBuilderFactory mockBuilderFactory = mock(HttpClientBuilderFactory.class);
        HttpClientBuilder mockBuilder = mock(HttpClientBuilder.class);
        when(mockBuilderFactory.newBuilder()).thenReturn(mockBuilder);
        when(mockBuilder.build()).thenReturn((CloseableHttpClient) httpClient);

        graphqlClient = new GraphqlClientImpl();

        // Use reflection to set the private cacheInvalidator field
        Field clientBuilderFactory = GraphqlClientImpl.class.getDeclaredField("clientBuilderFactory");
        clientBuilderFactory.setAccessible(true);
        clientBuilderFactory.set(graphqlClient, mockBuilderFactory);

        MockGraphqlClientConfiguration config = new MockGraphqlClientConfiguration();
        config.setCacheConfigurations(MY_CACHE + ":true:100:5", MY_DISABLED_CACHE + ":false:100:5", "");

        graphqlClient.activate(config, mock(BundleContext.class));

    }

    @Test(expected = IllegalStateException.class)
    public void testInvalidCacheConfiguration() throws Exception {
        MockGraphqlClientConfiguration config = new MockGraphqlClientConfiguration();
        config.setCacheConfigurations(MY_CACHE + ":true:"); // Not enough parameters
        graphqlClient.activate(config, mock(BundleContext.class));
    }

    @Test(expected = NumberFormatException.class)
    public void testInvalidMaxSizeParameter() throws Exception {
        MockGraphqlClientConfiguration config = new MockGraphqlClientConfiguration();
        config.setCacheConfigurations(MY_CACHE + ":true:bad:5"); // Cache max size must be an Integer
        graphqlClient.activate(config, mock(BundleContext.class));
    }

    @Test(expected = NumberFormatException.class)
    public void testInvalidTimeoutParameter() throws Exception {
        MockGraphqlClientConfiguration config = new MockGraphqlClientConfiguration();
        config.setCacheConfigurations(MY_CACHE + ":true:100:bad"); // Cache timeout must be an Integer
        graphqlClient.activate(config, mock(BundleContext.class));
    }

    @Test
    public void testActiveCache() throws Exception {
        CachingStrategy cachingStrategy = new CachingStrategy()
            .withCacheName(MY_CACHE)
            .withDataFetchingPolicy(DataFetchingPolicy.CACHE_FIRST);
        RequestOptions requestOptions = new RequestOptions()
            .withCachingStrategy(cachingStrategy);

        TestUtils.setupHttpResponse("sample-graphql-response.json", httpClient, HttpStatus.SC_OK);
        GraphqlResponse<Data, Error> response = graphqlClient.execute(dummy, Data.class, Error.class, requestOptions);
        assertEquals("Some text", response.getData().text);
        assertEquals(42, response.getData().count.intValue());

        // This reponse is coming from the cache
        GraphqlResponse<Data, Error> response2 = graphqlClient.execute(dummy, Data.class, Error.class, requestOptions);
        assertEquals("Some text", response2.getData().text);
        assertEquals(42, response2.getData().count.intValue());

        // HTTP client was only called once
        Mockito.verify(httpClient).execute(Mockito.any(), Mockito.any(ResponseHandler.class));
    }

    @Test
    public void testActiveCacheButDifferentQueries() throws Exception {
        CachingStrategy cachingStrategy = new CachingStrategy()
            .withCacheName(MY_CACHE)
            .withDataFetchingPolicy(DataFetchingPolicy.CACHE_FIRST);
        RequestOptions requestOptions = new RequestOptions()
            .withCachingStrategy(cachingStrategy);

        TestUtils.setupHttpResponse("sample-graphql-response.json", httpClient, HttpStatus.SC_OK);
        GraphqlResponse<Data, Error> response = graphqlClient.execute(dummy, Data.class, Error.class, requestOptions);
        assertEquals("Some text", response.getData().text);
        assertEquals(42, response.getData().count.intValue());

        // This reponse is NOT coming from the cache, so we have to prepare the HTTP response again
        TestUtils.setupHttpResponse("sample-graphql-response.json", httpClient, HttpStatus.SC_OK);
        GraphqlResponse<Data, Error> response2 = graphqlClient.execute(new GraphqlRequest("{dummy2}"), Data.class, Error.class,
            requestOptions);
        assertEquals("Some text", response2.getData().text);
        assertEquals(42, response2.getData().count.intValue());

        // HTTP client was called twice
        Mockito.verify(httpClient, Mockito.times(2)).execute(Mockito.any(), Mockito.any(ResponseHandler.class));
    }

    @Test
    public void testNoCacheDifferentHttpHeaders() throws Exception {
        CachingStrategy cachingStrategy = new CachingStrategy()
            .withCacheName(MY_CACHE)
            .withDataFetchingPolicy(DataFetchingPolicy.CACHE_FIRST);

        RequestOptions requestOptions1 = new RequestOptions()
            .withCachingStrategy(cachingStrategy)
            .withHeaders(Collections.singletonList(new BasicHeader("Some", "value1")));

        RequestOptions requestOptions2 = new RequestOptions()
            .withCachingStrategy(cachingStrategy)
            .withHeaders(Collections.singletonList(new BasicHeader("Some", "value2")));

        TestUtils.setupHttpResponse("sample-graphql-response.json", httpClient, HttpStatus.SC_OK);
        GraphqlResponse<Data, Error> response = graphqlClient.execute(dummy, Data.class, Error.class, requestOptions1);
        assertEquals("Some text", response.getData().text);
        assertEquals(42, response.getData().count.intValue());

        // This reponse is NOT coming from the cache, so we have to prepare the HTTP response again
        TestUtils.setupHttpResponse("sample-graphql-response.json", httpClient, HttpStatus.SC_OK);
        GraphqlResponse<Data, Error> response2 = graphqlClient.execute(dummy, Data.class, Error.class, requestOptions2);
        assertEquals("Some text", response2.getData().text);
        assertEquals(42, response2.getData().count.intValue());

        // HTTP client was called twice
        Mockito.verify(httpClient, Mockito.times(2)).execute(Mockito.any(), Mockito.any(ResponseHandler.class));
    }

    @Test
    public void testCacheHitDespiteDifferentHeaderValueWhenExcludedByClientConfiguration() throws Exception {
        MockGraphqlClientConfiguration config = new MockGraphqlClientConfiguration();
        config.setCacheConfigurations(MY_CACHE + ":true:100:5");
        config.setPassthroughHeaders("Some");
        graphqlClient.activate(config, mock(BundleContext.class));

        CachingStrategy cachingStrategy = new CachingStrategy()
            .withCacheName(MY_CACHE)
            .withDataFetchingPolicy(DataFetchingPolicy.CACHE_FIRST);

        RequestOptions requestOptions1 = new RequestOptions()
            .withCachingStrategy(cachingStrategy)
            .withHeaders(Collections.singletonList(new BasicHeader("Some", "value1")));

        RequestOptions requestOptions2 = new RequestOptions()
            .withCachingStrategy(cachingStrategy)
            .withHeaders(Collections.singletonList(new BasicHeader("Some", "value2")));

        TestUtils.setupHttpResponse("sample-graphql-response.json", httpClient, HttpStatus.SC_OK);
        GraphqlResponse<Data, Error> response = graphqlClient.execute(dummy, Data.class, Error.class, requestOptions1);
        assertEquals("Some text", response.getData().text);

        // Even though the header value differs, it's excluded from the cache key by the client's own configuration,
        // so this second call is a cache hit, and the caller never had to handle the exclusion itself.
        GraphqlResponse<Data, Error> response2 = graphqlClient.execute(dummy, Data.class, Error.class, requestOptions2);
        assertEquals("Some text", response2.getData().text);

        // The second call was served from the cache, so the backend was hit exactly once for both.
        Mockito.verify(httpClient, Mockito.times(1)).execute(Mockito.any(), Mockito.any(ResponseHandler.class));
    }

    @Test
    public void testPassthroughHeaderExcludedFromCacheKeyIsStillSentToTheBackend() throws Exception {
        MockGraphqlClientConfiguration config = new MockGraphqlClientConfiguration();
        config.setCacheConfigurations(MY_CACHE + ":true:100:5");
        config.setPassthroughHeaders("Some");
        graphqlClient.activate(config, mock(BundleContext.class));

        CachingStrategy cachingStrategy = new CachingStrategy()
            .withCacheName(MY_CACHE)
            .withDataFetchingPolicy(DataFetchingPolicy.CACHE_FIRST);
        RequestOptions requestOptions = new RequestOptions()
            .withCachingStrategy(cachingStrategy)
            .withHeaders(Collections.singletonList(new BasicHeader("Some", "value1")));

        TestUtils.setupHttpResponse("sample-graphql-response.json", httpClient, HttpStatus.SC_OK);
        graphqlClient.execute(dummy, Data.class, Error.class, requestOptions);

        // Excluding the header from the cache key must not drop it from the actual outbound request.
        ArgumentCaptor<HttpUriRequest> requestCaptor = ArgumentCaptor.forClass(HttpUriRequest.class);
        Mockito.verify(httpClient).execute(requestCaptor.capture(), Mockito.any(ResponseHandler.class));
        Header sentHeader = requestCaptor.getValue().getFirstHeader("Some");
        assertNotNull("Passthrough header should still be sent to the backend", sentHeader);
        assertEquals("value1", sentHeader.getValue());
    }

    @Test
    public void testPassthroughHeaderMatchedIgnoringCaseAndWhitespace() throws Exception {
        MockGraphqlClientConfiguration config = new MockGraphqlClientConfiguration();
        config.setCacheConfigurations(MY_CACHE + ":true:100:5");
        // Configured name differs from the actual header "Some" in both case and surrounding whitespace.
        config.setPassthroughHeaders("  SOME  ");
        graphqlClient.activate(config, mock(BundleContext.class));

        CachingStrategy cachingStrategy = new CachingStrategy()
            .withCacheName(MY_CACHE)
            .withDataFetchingPolicy(DataFetchingPolicy.CACHE_FIRST);
        RequestOptions requestOptions1 = new RequestOptions()
            .withCachingStrategy(cachingStrategy)
            .withHeaders(Collections.singletonList(new BasicHeader("Some", "value1")));
        RequestOptions requestOptions2 = new RequestOptions()
            .withCachingStrategy(cachingStrategy)
            .withHeaders(Collections.singletonList(new BasicHeader("Some", "value2")));

        TestUtils.setupHttpResponse("sample-graphql-response.json", httpClient, HttpStatus.SC_OK);
        graphqlClient.execute(dummy, Data.class, Error.class, requestOptions1);
        graphqlClient.execute(dummy, Data.class, Error.class, requestOptions2);

        // The configured name only excludes "Some" from the cache key if it is trimmed and compared
        // case-insensitively; if it does, both calls share a key and the backend is hit exactly once.
        Mockito.verify(httpClient, Mockito.times(1)).execute(Mockito.any(), Mockito.any(ResponseHandler.class));
    }

    @Test
    public void testStoreHeaderCannotBeConfiguredAsPassthrough() throws Exception {
        MockGraphqlClientConfiguration config = new MockGraphqlClientConfiguration();
        config.setCacheConfigurations(MY_CACHE + ":true:100:5");
        // "Store" identifies which store a cache entry belongs to; excluding it would let two stores collide
        // on one cache entry and break store-scoped cache invalidation, so the client must ignore this entry.
        config.setPassthroughHeaders("Store", "X");
        graphqlClient.activate(config, mock(BundleContext.class));

        CachingStrategy cachingStrategy = new CachingStrategy()
            .withCacheName(MY_CACHE)
            .withDataFetchingPolicy(DataFetchingPolicy.CACHE_FIRST);

        // Only "X" differs between these two: if "Store" were actually excluded, they'd collide into one cache
        // entry despite belonging to different stores.
        RequestOptions requestOptions1 = new RequestOptions()
            .withCachingStrategy(cachingStrategy)
            .withHeaders(Arrays.asList(new BasicHeader("Store", "store1"), new BasicHeader("X", "1")));
        RequestOptions requestOptions2 = new RequestOptions()
            .withCachingStrategy(cachingStrategy)
            .withHeaders(Arrays.asList(new BasicHeader("Store", "store2"), new BasicHeader("X", "2")));

        TestUtils.setupHttpResponse("sample-graphql-response.json", httpClient, HttpStatus.SC_OK);
        graphqlClient.execute(dummy, Data.class, Error.class, requestOptions1);
        TestUtils.setupHttpResponse("sample-graphql-response.json", httpClient, HttpStatus.SC_OK);
        graphqlClient.execute(dummy, Data.class, Error.class, requestOptions2);

        // "Store" was not excluded, so the differing store values keep the requests as separate cache entries.
        Mockito.verify(httpClient, Mockito.times(2)).execute(Mockito.any(), Mockito.any(ResponseHandler.class));
    }

    @Test
    public void testPassthroughHeaderExclusionIsScopedToConfiguredNameOnly() throws Exception {
        MockGraphqlClientConfiguration config = new MockGraphqlClientConfiguration();
        config.setCacheConfigurations(MY_CACHE + ":true:100:5");
        config.setPassthroughHeaders("X");
        graphqlClient.activate(config, mock(BundleContext.class));

        CachingStrategy cachingStrategy = new CachingStrategy()
            .withCacheName(MY_CACHE)
            .withDataFetchingPolicy(DataFetchingPolicy.CACHE_FIRST);

        // Passthrough header "X" differs but the cache-significant header "Store" is the same: cache hit.
        RequestOptions requestOptions1 = new RequestOptions()
            .withCachingStrategy(cachingStrategy)
            .withHeaders(Arrays.asList(new BasicHeader("Store", "x"), new BasicHeader("X", "1")));
        RequestOptions requestOptions2 = new RequestOptions()
            .withCachingStrategy(cachingStrategy)
            .withHeaders(Arrays.asList(new BasicHeader("Store", "x"), new BasicHeader("X", "2")));

        // Same passthrough header value, but the cache-significant header "Store" differs: must still be a miss.
        RequestOptions requestOptions3 = new RequestOptions()
            .withCachingStrategy(cachingStrategy)
            .withHeaders(Arrays.asList(new BasicHeader("Store", "y"), new BasicHeader("X", "1")));

        TestUtils.setupHttpResponse("sample-graphql-response.json", httpClient, HttpStatus.SC_OK);
        graphqlClient.execute(dummy, Data.class, Error.class, requestOptions1);
        graphqlClient.execute(dummy, Data.class, Error.class, requestOptions2);

        // requestOptions3 triggers a second, distinct backend call (different "Store"), so the mocked response
        // entity's input stream, already drained by the first call, must be set up again.
        TestUtils.setupHttpResponse("sample-graphql-response.json", httpClient, HttpStatus.SC_OK);
        graphqlClient.execute(dummy, Data.class, Error.class, requestOptions3);

        // requestOptions1 and requestOptions2 share a cache entry (only the passthrough header differs), so the
        // backend is hit once for both, plus once more for requestOptions3 (different "Store"): two calls total.
        Mockito.verify(httpClient, Mockito.times(2)).execute(Mockito.any(), Mockito.any(ResponseHandler.class));
    }

    @Test
    public void testPassthroughHeaderMatchedCaseInsensitivelyUnderTurkishLocale() throws Exception {
        Locale originalLocale = Locale.getDefault();
        Locale.setDefault(Locale.forLanguageTag("tr-TR"));
        try {
            MockGraphqlClientConfiguration config = new MockGraphqlClientConfiguration();
            config.setCacheConfigurations(MY_CACHE + ":true:100:5");
            config.setPassthroughHeaders("X-CLIENT-ID");
            graphqlClient.activate(config, mock(BundleContext.class));

            CachingStrategy cachingStrategy = new CachingStrategy()
                .withCacheName(MY_CACHE)
                .withDataFetchingPolicy(DataFetchingPolicy.CACHE_FIRST);
            RequestOptions requestOptions1 = new RequestOptions()
                .withCachingStrategy(cachingStrategy)
                .withHeaders(Collections.singletonList(new BasicHeader("x-client-id", "client1")));
            RequestOptions requestOptions2 = new RequestOptions()
                .withCachingStrategy(cachingStrategy)
                .withHeaders(Collections.singletonList(new BasicHeader("x-client-id", "client2")));

            TestUtils.setupHttpResponse("sample-graphql-response.json", httpClient, HttpStatus.SC_OK);
            GraphqlResponse<Data, Error> response1 = graphqlClient.execute(dummy, Data.class, Error.class, requestOptions1);
            GraphqlResponse<Data, Error> response2 = graphqlClient.execute(dummy, Data.class, Error.class, requestOptions2);

            assertEquals("Some text", response1.getData().text);
            assertEquals("Some text", response2.getData().text);
            // Under Turkish locale, 'I' lowercases to dotless 'ı' unless Locale.ROOT is used; with Locale.ROOT,
            // "X-CLIENT-ID" and "x-client-id" match, so both calls share a cache entry and hit the backend once.
            Mockito.verify(httpClient, Mockito.times(1)).execute(Mockito.any(), Mockito.any(ResponseHandler.class));
        } finally {
            Locale.setDefault(originalLocale);
        }
    }

    @Test
    public void testDisabledCache() throws Exception {
        CachingStrategy cachingStrategy = new CachingStrategy()
            .withCacheName(MY_DISABLED_CACHE)
            .withDataFetchingPolicy(DataFetchingPolicy.CACHE_FIRST);
        RequestOptions requestOptions = new RequestOptions()
            .withCachingStrategy(cachingStrategy);

        assertNoCaching(dummy, requestOptions);
    }

    @Test
    public void testCachingDisabledByPolicy() throws Exception {
        CachingStrategy cachingStrategy = new CachingStrategy()
            .withCacheName(MY_CACHE)
            .withDataFetchingPolicy(DataFetchingPolicy.NETWORK_ONLY);
        RequestOptions requestOptions = new RequestOptions()
            .withCachingStrategy(cachingStrategy);

        assertNoCaching(dummy, requestOptions);
    }

    @Test
    public void testNoRequesOptions() throws Exception {
        assertNoCaching(dummy, null);
    }

    @Test
    public void testNoCachingStrategy() throws Exception {
        RequestOptions requestOptions = new RequestOptions();
        assertNoCaching(dummy, requestOptions);
    }

    @Test
    public void testNoDataFetchingPolicy() throws Exception {
        CachingStrategy cachingStrategy = new CachingStrategy()
            .withCacheName(MY_CACHE);
        RequestOptions requestOptions = new RequestOptions()
            .withCachingStrategy(cachingStrategy);

        assertNoCaching(dummy, requestOptions);
    }

    @Test
    public void testNoCachingForMutation() throws Exception {
        CachingStrategy cachingStrategy = new CachingStrategy()
            .withCacheName(MY_CACHE)
            .withDataFetchingPolicy(DataFetchingPolicy.CACHE_FIRST);
        RequestOptions requestOptions = new RequestOptions()
            .withCachingStrategy(cachingStrategy);

        assertNoCaching(new GraphqlRequest("mutation{dummy}"), requestOptions);
    }

    @Test
    public void testNoCache() throws Exception {
        graphqlClient.activate(new MockGraphqlClientConfiguration(), mock(BundleContext.class));

        CachingStrategy cachingStrategy = new CachingStrategy()
            .withCacheName(MY_CACHE)
            .withDataFetchingPolicy(DataFetchingPolicy.CACHE_FIRST);
        RequestOptions requestOptions = new RequestOptions()
            .withCachingStrategy(cachingStrategy);

        assertNoCaching(dummy, requestOptions);
    }

    @Test
    public void testEmptyCache() throws Exception {
        MockGraphqlClientConfiguration config = new MockGraphqlClientConfiguration();
        config.setCacheConfigurations(ArrayUtils.EMPTY_STRING_ARRAY);
        graphqlClient.activate(config, mock(BundleContext.class));

        CachingStrategy cachingStrategy = new CachingStrategy()
            .withCacheName(MY_CACHE)
            .withDataFetchingPolicy(DataFetchingPolicy.CACHE_FIRST);
        RequestOptions requestOptions = new RequestOptions()
            .withCachingStrategy(cachingStrategy);

        assertNoCaching(dummy, requestOptions);
    }

    private void assertNoCaching(GraphqlRequest request, RequestOptions requestOptions) throws Exception {
        TestUtils.setupHttpResponse("sample-graphql-response.json", httpClient, HttpStatus.SC_OK);
        GraphqlResponse<Data, Error> response = graphqlClient.execute(request, Data.class, Error.class, requestOptions);
        assertEquals("Some text", response.getData().text);
        assertEquals(42, response.getData().count.intValue());

        // This reponse is NOT coming from the cache, so we have to prepare the HTTP response again
        TestUtils.setupHttpResponse("sample-graphql-response.json", httpClient, HttpStatus.SC_OK);
        GraphqlResponse<Data, Error> response2 = graphqlClient.execute(request, Data.class, Error.class, requestOptions);
        assertEquals("Some text", response2.getData().text);
        assertEquals(42, response2.getData().count.intValue());

        // HTTP client was called twice
        Mockito.verify(httpClient, Mockito.times(2)).execute(Mockito.any(), Mockito.any(ResponseHandler.class));
    }
}
