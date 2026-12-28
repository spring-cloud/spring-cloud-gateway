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

package org.springframework.cloud.gateway.server.mvc.filter;

import java.io.IOException;
import java.time.Duration;
import java.util.Collections;
import java.util.Set;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Test;

import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.web.servlet.function.HandlerFilterFunction;
import org.springframework.web.servlet.function.ServerRequest;
import org.springframework.web.servlet.function.ServerResponse;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Tests that {@link FrameworkRetryFilterFunctions} only retries the configured HTTP
 * methods, no matter if the attempt failed with an exception or with a status code.
 *
 * @author Nitesh Kumar Sah
 */
@SuppressWarnings("deprecation")
class FrameworkRetryFilterFunctionMethodsTests {

	private static final int RETRIES = 2;

	private final AtomicInteger attempts = new AtomicInteger();

	@Test
	void exceptionIsNotRetriedWhenMethodIsNotConfigured() {
		HandlerFilterFunction<ServerResponse, ServerResponse> filter = retry(Set.of(HttpMethod.GET));

		assertThatThrownBy(() -> filter.filter(request(HttpMethod.POST), request -> {
			this.attempts.incrementAndGet();
			throw new IOException("read timed out");
		})).hasRootCauseInstanceOf(IOException.class);

		assertThat(this.attempts).hasValue(1);
	}

	@Test
	void exceptionIsRetriedWhenMethodIsConfigured() throws Exception {
		ServerResponse response = retry(Set.of(HttpMethod.POST)).filter(request(HttpMethod.POST), request -> {
			if (this.attempts.incrementAndGet() <= RETRIES) {
				throw new TimeoutException("timed out");
			}
			return ServerResponse.ok().build();
		});

		assertThat(response.statusCode()).isEqualTo(HttpStatus.OK);
		assertThat(this.attempts).hasValue(RETRIES + 1);
	}

	@Test
	void exceptionIsRetriedForGetByDefault() throws Exception {
		ServerResponse response = FrameworkRetryFilterFunctions
			.frameworkRetry(config -> config.setRetries(RETRIES)
				.setBackoff(Duration.ofMillis(1), Duration.ofMillis(5), 2))
			.filter(request(HttpMethod.GET), request -> {
				if (this.attempts.incrementAndGet() <= RETRIES) {
					throw new IOException("connection reset");
				}
				return ServerResponse.ok().build();
			});

		assertThat(response.statusCode()).isEqualTo(HttpStatus.OK);
		assertThat(this.attempts).hasValue(RETRIES + 1);
	}

	@Test
	void statusIsNotRetriedWhenMethodIsNotConfigured() throws Exception {
		ServerResponse response = retry(Set.of(HttpMethod.GET)).filter(request(HttpMethod.POST), request -> {
			this.attempts.incrementAndGet();
			return ServerResponse.status(HttpStatus.INTERNAL_SERVER_ERROR).build();
		});

		assertThat(response.statusCode()).isEqualTo(HttpStatus.INTERNAL_SERVER_ERROR);
		assertThat(this.attempts).hasValue(1);
	}

	private HandlerFilterFunction<ServerResponse, ServerResponse> retry(Set<HttpMethod> methods) {
		return FrameworkRetryFilterFunctions.frameworkRetry(config -> config.setRetries(RETRIES)
			.setMethods(methods)
			.setBackoff(Duration.ofMillis(1), Duration.ofMillis(5), 2));
	}

	private ServerRequest request(HttpMethod method) {
		MockHttpServletRequest servletRequest = new MockHttpServletRequest(method.name(), "/retry");
		return ServerRequest.create(servletRequest, Collections.emptyList());
	}

}
