/*
 * Copyright 2013-present the original author or authors.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      https://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package org.springframework.cloud.gateway.filter.factory.cache;

import java.util.UUID;

import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junitpioneer.jupiter.RetryingTest;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.SpringBootConfiguration;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.cloud.gateway.route.RouteLocator;
import org.springframework.cloud.gateway.route.builder.RouteLocatorBuilder;
import org.springframework.cloud.gateway.test.BaseWebClientTests;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpHeaders;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.ActiveProfiles;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * @author Ignacio Lozano
 * @author Marta Medio
 */
@DirtiesContext
@ActiveProfiles(profiles = "local-cache-filter")
public class LocalResponseCacheGlobalFilterTests {

	private static final String CUSTOM_HEADER = "X-Custom-Date";

	@Nested
	@SpringBootTest(
			properties = { "spring.cloud.gateway.server.webflux.filter.local-response-cache.enabled=true",
					"spring.cloud.gateway.server.webflux.global-filter.local-response-cache.enabled=false" },
			webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
	public class GlobalCacheNotEnabled extends BaseWebClientTests {

		@RetryingTest(3)
		void shouldNotCacheResponseWhenGlobalIsNotEnabled() {
			String uri = "/" + UUID.randomUUID() + "/global-cache-deactivated/headers";

			testClient.get()
				.uri(uri)
				.header("Host", "www.localresponsecache.org")
				.header(CUSTOM_HEADER, "1")
				.exchange()
				.expectBody()
				.jsonPath("$.headers." + CUSTOM_HEADER);

			testClient.get()
				.uri(uri)
				.header("Host", "www.localresponsecache.org")
				.header(CUSTOM_HEADER, "2")
				.exchange()
				.expectBody()
				.jsonPath("$.headers." + CUSTOM_HEADER)
				.isEqualTo("2");
		}

		@EnableAutoConfiguration
		@SpringBootConfiguration
		@Import({ DefaultTestConfig.class, CacheableHttpBinResponsesConfig.class })
		public static class TestConfig {

			@Value("${test.uri}")
			String uri;

			@Bean
			public RouteLocator testRouteLocator(RouteLocatorBuilder builder) {
				return builder.routes()
					.route("global_local_response_cache_deactivated_java_test",
							r -> r.path("/{namespace}/global-cache-deactivated/**")
								.and()
								.host("{sub}.localresponsecache.org")
								.filters(f -> f.stripPrefix(2).prefixPath("/httpbin"))
								.uri(uri))
					.build();
			}

		}

	}

	@Nested
	@SpringBootTest(properties = { "spring.cloud.gateway.server.webflux.filter.local-response-cache.enabled=true" },
			webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
	public class GlobalCacheEnabled extends BaseWebClientTests {

		@Test
		void shouldGlobalCacheResponseWhenRouteDoesNotHaveFilter() {
			String uri = "/" + UUID.randomUUID() + "/global-cache/headers";

			testClient.get()
				.uri(uri)
				.header("Host", "www.localresponsecache.org")
				.header(CUSTOM_HEADER, "1")
				.exchange()
				.expectBody()
				.jsonPath("$.headers." + CUSTOM_HEADER);

			testClient.get()
				.uri(uri)
				.header("Host", "www.localresponsecache.org")
				.header(CUSTOM_HEADER, "2")
				.exchange()
				.expectBody()
				.jsonPath("$.headers." + CUSTOM_HEADER)
				.isEqualTo("1");
		}

		@Test
		void shouldNotShareGlobalCacheBetweenRoutesMatchingTheSameUri() {
			String uri = "/" + UUID.randomUUID() + "/global-cache-routes/headers";

			testClient.get()
				.uri(uri)
				.header("Host", "www.localresponsecache.org")
				.header("X-Route", "a")
				.header(CUSTOM_HEADER, "1")
				.exchange()
				.expectBody()
				.jsonPath("$.headers." + CUSTOM_HEADER)
				.isEqualTo("1");

			// same URI, different route: must not be served route a's cached response
			testClient.get()
				.uri(uri)
				.header("Host", "www.localresponsecache.org")
				.header("X-Route", "b")
				.header(CUSTOM_HEADER, "2")
				.exchange()
				.expectBody()
				.jsonPath("$.headers." + CUSTOM_HEADER)
				.isEqualTo("2");

			// same route again: served from that route's cache
			testClient.get()
				.uri(uri)
				.header("Host", "www.localresponsecache.org")
				.header("X-Route", "a")
				.header(CUSTOM_HEADER, "3")
				.exchange()
				.expectBody()
				.jsonPath("$.headers." + CUSTOM_HEADER)
				.isEqualTo("1");
		}

		@Test
		void shouldNotGlobalCacheResponseWhenResponseSetsCookie() {
			String uri = "/" + UUID.randomUUID() + "/global-cache/set-cookie";

			String firstCookie = testClient.get()
				.uri(uri)
				.header("Host", "www.localresponsecache.org")
				.exchange()
				.returnResult(String.class)
				.getResponseHeaders()
				.getFirst(HttpHeaders.SET_COOKIE);

			String secondCookie = testClient.get()
				.uri(uri)
				.header("Host", "www.localresponsecache.org")
				.exchange()
				.returnResult(String.class)
				.getResponseHeaders()
				.getFirst(HttpHeaders.SET_COOKIE);

			assertThat(firstCookie).startsWith("SESSION=sess-");
			assertThat(secondCookie).startsWith("SESSION=sess-").isNotEqualTo(firstCookie);
		}

		@Test
		void shouldNotReturnPragmaHeaderInNonCachedAndCachedResponses() {
			shouldNotReturnHeader(HttpHeaders.PRAGMA);
		}

		@Test
		void shouldNotReturnExpiresHeaderInNonCachedAndCachedResponses() {
			shouldNotReturnHeader(HttpHeaders.EXPIRES);
		}

		private void shouldNotReturnHeader(String header) {
			String uri = "/" + UUID.randomUUID() + "/global-cache/headers";

			testClient.get()
				.uri(uri)
				.header("Host", "www.localresponsecache.org")
				.exchange()
				.expectHeader()
				.doesNotExist(header);

			testClient.get()
				.uri(uri)
				.header("Host", "www.localresponsecache.org")
				.exchange()
				.expectHeader()
				.doesNotExist(header);
		}

		@EnableAutoConfiguration
		@SpringBootConfiguration
		@Import({ DefaultTestConfig.class, CacheableHttpBinResponsesConfig.class })
		public static class TestConfig {

			@Value("${test.uri}")
			String uri;

			@Bean
			public RouteLocator testRouteLocator(RouteLocatorBuilder builder) {
				return builder.routes()
					.route("global_local_response_cache_java_test",
							r -> r.path("/{namespace}/global-cache/**")
								.and()
								.host("{sub}.localresponsecache.org")
								.filters(f -> f.stripPrefix(2).prefixPath("/httpbin"))
								.uri(uri))
					.route("global_local_response_cache_route_a_java_test",
							r -> r.path("/{namespace}/global-cache-routes/**")
								.and()
								.host("{sub}.localresponsecache.org")
								.and()
								.header("X-Route", "a")
								.filters(f -> f.stripPrefix(2).prefixPath("/httpbin"))
								.uri(uri))
					.route("global_local_response_cache_route_b_java_test",
							r -> r.path("/{namespace}/global-cache-routes/**")
								.and()
								.host("{sub}.localresponsecache.org")
								.and()
								.header("X-Route", "b")
								.filters(f -> f.stripPrefix(2).prefixPath("/httpbin"))
								.uri(uri))
					.build();
			}

		}

	}

}
