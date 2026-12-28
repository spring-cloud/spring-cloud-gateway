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

package org.springframework.cloud.gateway.filter;

import org.junit.jupiter.api.Test;

import org.springframework.boot.SpringBootConfiguration;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.cloud.gateway.test.BaseWebClientTests;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpStatus;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.ActiveProfiles;

import static org.springframework.boot.test.context.SpringBootTest.WebEnvironment.RANDOM_PORT;

/**
 * A negative global response timeout disables the timeout, the same way a negative
 * per-route value does. See gh-2138.
 *
 * @author Kartik Rathi
 */
@SpringBootTest(webEnvironment = RANDOM_PORT,
		properties = "spring.cloud.gateway.server.webflux.httpclient.response-timeout=-1ms")
@DirtiesContext
@ActiveProfiles("netty-routing-filter")
class NettyRoutingFilterNegativeResponseTimeoutIntegrationTests extends BaseWebClientTests {

	@Test
	void negativeGlobalResponseTimeoutDisablesTheTimeout() {
		testClient.get().uri("/delay/1").exchange().expectStatus().isEqualTo(HttpStatus.OK);
	}

	@Test
	void perRouteResponseTimeoutStillApplies() {
		testClient.get()
			.uri("/route/delay/2")
			.exchange()
			.expectStatus()
			.isEqualTo(HttpStatus.GATEWAY_TIMEOUT)
			.expectBody()
			.jsonPath("$.message")
			.isEqualTo("Response took longer than timeout: PT1S");
	}

	@EnableAutoConfiguration
	@SpringBootConfiguration
	@Import(DefaultTestConfig.class)
	static class TestConfig {

	}

}
