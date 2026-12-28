/*
 * Copyright 2025-present the original author or authors.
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

package org.springframework.cloud.gateway.server.mvc.config;

import org.junit.jupiter.api.Test;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.SpringBootConfiguration;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.cloud.gateway.server.mvc.test.PermitAllSecurityConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpHeaders;
import org.springframework.test.web.servlet.client.RestTestClient;
import org.springframework.web.bind.annotation.CrossOrigin;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.function.RouterFunction;
import org.springframework.web.servlet.function.ServerResponse;

import static org.springframework.boot.test.context.SpringBootTest.WebEnvironment.RANDOM_PORT;
import static org.springframework.cloud.gateway.server.mvc.handler.GatewayRouterFunctions.route;

/**
 * Integration tests for programmatic CORS configuration via
 * {@link GatewayMvcCorsConfigurer} with Java DSL routes.
 *
 * @author Fatih Celik
 */
@SpringBootTest(webEnvironment = RANDOM_PORT)
class CorsProgrammaticMvcTests {

	@Autowired
	private RestTestClient testClient;

	@Test
	void preFlightAllowedForProgrammaticRoute() {
		testClient.options()
			.uri("/programmatic/get")
			.header(HttpHeaders.ORIGIN, "https://domain.com")
			.header(HttpHeaders.ACCESS_CONTROL_REQUEST_METHOD, "GET")
			.exchange()
			.expectStatus()
			.isOk()
			.expectHeader()
			.valueEquals(HttpHeaders.ACCESS_CONTROL_ALLOW_ORIGIN, "https://domain.com")
			.expectHeader()
			.valueEquals(HttpHeaders.ACCESS_CONTROL_ALLOW_CREDENTIALS, "true")
			.expectHeader()
			.valueMatches(HttpHeaders.ACCESS_CONTROL_ALLOW_METHODS, ".*GET.*POST.*");
	}

	@Test
	void actualRequestAllowedForProgrammaticRoute() {
		testClient.get()
			.uri("/programmatic/get")
			.header(HttpHeaders.ORIGIN, "https://domain.com")
			.exchange()
			.expectStatus()
			.isOk()
			.expectHeader()
			.valueEquals(HttpHeaders.ACCESS_CONTROL_ALLOW_ORIGIN, "https://domain.com")
			.expectHeader()
			.valueEquals(HttpHeaders.ACCESS_CONTROL_ALLOW_CREDENTIALS, "true")
			.expectBody(String.class)
			.isEqualTo("ok");
	}

	@Test
	void disallowedOriginForbiddenForProgrammaticRoute() {
		testClient.options()
			.uri("/programmatic/get")
			.header(HttpHeaders.ORIGIN, "https://malicious.example.com")
			.header(HttpHeaders.ACCESS_CONTROL_REQUEST_METHOD, "GET")
			.exchange()
			.expectStatus()
			.isForbidden();
	}

	@Test
	void preFlightPassesThroughToSpringMvcCrossOriginWhenNoGatewayCorsMatches() {
		testClient.options()
			.uri("/mvc/cors/hello")
			.header(HttpHeaders.ORIGIN, "https://mvc-origin.example.com")
			.header(HttpHeaders.ACCESS_CONTROL_REQUEST_METHOD, "GET")
			.exchange()
			.expectStatus()
			.isOk()
			.expectHeader()
			.valueEquals(HttpHeaders.ACCESS_CONTROL_ALLOW_ORIGIN, "https://mvc-origin.example.com");
	}

	@SpringBootConfiguration
	@EnableAutoConfiguration
	@Import(PermitAllSecurityConfiguration.class)
	static class TestConfig implements GatewayMvcCorsConfigurer {

		@Bean
		RouterFunction<ServerResponse> programmaticRoute() {
			return route("programmatic_route").GET("/programmatic/get", request -> ServerResponse.ok().body("ok"))
				.build();
		}

		@Bean
		MvcCorsController mvcCorsController() {
			return new MvcCorsController();
		}

		@Override
		public void addRouteCorsMappings(GatewayCorsRegistry registry) {
			registry.addMapping("/programmatic/**")
				.allowedOrigins("https://domain.com")
				.allowedMethods("GET", "POST")
				.allowCredentials(true)
				.maxAge(60);
		}

	}

	@RestController
	static class MvcCorsController {

		@CrossOrigin(origins = "https://mvc-origin.example.com")
		@GetMapping("/mvc/cors/hello")
		String hello() {
			return "hello";
		}

	}

}
