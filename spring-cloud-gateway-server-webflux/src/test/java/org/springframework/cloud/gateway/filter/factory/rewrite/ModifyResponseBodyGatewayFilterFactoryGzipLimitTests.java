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

package org.springframework.cloud.gateway.filter.factory.rewrite;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.zip.GZIPOutputStream;

import org.junit.jupiter.api.Test;
import reactor.core.publisher.Mono;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.SpringBootConfiguration;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.cloud.gateway.route.RouteLocator;
import org.springframework.cloud.gateway.route.builder.RouteLocatorBuilder;
import org.springframework.cloud.gateway.test.BaseWebClientTests;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.core.io.buffer.DataBufferLimitException;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.web.reactive.function.server.RouterFunction;
import org.springframework.web.reactive.function.server.ServerResponse;
import org.springframework.web.util.UriComponentsBuilder;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.boot.test.context.SpringBootTest.WebEnvironment.RANDOM_PORT;
import static org.springframework.web.reactive.function.server.RouterFunctions.route;

/**
 * A gzip response that is small on the wire but expands past {@code max-in-memory-size}
 * must be rejected while it is being decompressed.
 */
@SpringBootTest(webEnvironment = RANDOM_PORT, properties = "spring.http.codecs.max-in-memory-size=1024")
@DirtiesContext
class ModifyResponseBodyGatewayFilterFactoryGzipLimitTests extends BaseWebClientTests {

	private static final byte[] SMALL = gzip(new byte[100]);

	private static final byte[] EXPANDS_PAST_LIMIT = gzip(new byte[64 * 1024]);

	// inflating the whole body fails on the missing trailer, so only a decode that stops
	// at the limit reports the limit
	private static final byte[] EXPANDS_PAST_LIMIT_WITHOUT_TRAILER = GzipMessageBodyResolverTests
		.withoutTrailer(EXPANDS_PAST_LIMIT);

	@Autowired
	GzipMessageBodyResolver gzipMessageBodyResolver;

	@Test
	void autoConfiguredResolverUsesConfiguredLimit() {
		assertThat(gzipMessageBodyResolver.decode(SMALL)).hasSize(100);

		// 64KB is below the default limit of 256KB, so this fails if the configured 1KB
		// limit is ignored
		assertThatThrownBy(() -> gzipMessageBodyResolver.decode(EXPANDS_PAST_LIMIT))
			.isInstanceOf(DataBufferLimitException.class);
	}

	@Test
	void gzipResponseIsRejectedWhileDecompressing() {
		testClient.get()
			.uri(UriComponentsBuilder.fromUriString(this.baseUri + "/gzip-large-truncated").build(true).toUri())
			.header("Host", "www.gziplimit.org")
			.exchange()
			.expectStatus()
			.is5xxServerError()
			.expectBody(String.class)
			.value(body -> assertThat(body).contains("Exceeded limit on max bytes to buffer : 1024")
				.doesNotContain("couldn't decode body from gzip"));
	}

	@Test
	void gzipResponseWithinLimitIsModified() {
		testClient.get()
			.uri(UriComponentsBuilder.fromUriString(this.baseUri + "/gzip-small").build(true).toUri())
			.header("Host", "www.gziplimit.org")
			.exchange()
			.expectStatus()
			.isOk()
			.expectBody(String.class)
			.isEqualTo("length=100");
	}

	private static byte[] gzip(byte[] plain) {
		try {
			ByteArrayOutputStream out = new ByteArrayOutputStream();
			try (GZIPOutputStream gzip = new GZIPOutputStream(out)) {
				gzip.write(plain);
			}
			return out.toByteArray();
		}
		catch (IOException ex) {
			throw new IllegalStateException(ex);
		}
	}

	@EnableAutoConfiguration
	@SpringBootConfiguration
	@Import(DefaultTestConfig.class)
	static class TestConfig {

		@Value("${test.uri}")
		String uri;

		// functional routes are matched before gateway routes, so the backend lives under
		// a prefix that the routes below rewrite to
		@Bean
		RouterFunction<ServerResponse> gzipBackend() {
			return route().GET("/backend/gzip-small", request -> gzipResponse(SMALL))
				.GET("/backend/gzip-large-truncated", request -> gzipResponse(EXPANDS_PAST_LIMIT_WITHOUT_TRAILER))
				.build();
		}

		private static Mono<ServerResponse> gzipResponse(byte[] body) {
			return ServerResponse.ok()
				.header(HttpHeaders.CONTENT_ENCODING, "gzip")
				.contentType(MediaType.APPLICATION_JSON)
				.bodyValue(body);
		}

		@Bean
		RouteLocator testRouteLocator(RouteLocatorBuilder builder) {
			return builder.routes()
				.route("gzip_limit_small",
						r -> r.path("/gzip-small")
							.and()
							.host("www.gziplimit.org")
							.filters(f -> f.setPath("/backend/gzip-small")
								.modifyResponseBody(String.class, String.class,
										(exchange, body) -> Mono.just("length=" + body.length())))
							.uri(uri))
				.route("gzip_limit_large_truncated",
						r -> r.path("/gzip-large-truncated")
							.and()
							.host("www.gziplimit.org")
							.filters(f -> f.setPath("/backend/gzip-large-truncated")
								.modifyResponseBody(String.class, String.class,
										(exchange, body) -> Mono.just("length=" + body.length())))
							.uri(uri))
				.build();
		}

	}

}
