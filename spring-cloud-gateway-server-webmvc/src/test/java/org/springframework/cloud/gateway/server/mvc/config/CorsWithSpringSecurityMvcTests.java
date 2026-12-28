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
import org.springframework.context.annotation.Bean;
import org.springframework.http.HttpHeaders;
import org.springframework.security.config.Customizer;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.test.web.servlet.client.RestTestClient;
import org.springframework.web.servlet.function.RouterFunction;
import org.springframework.web.servlet.function.ServerResponse;

import static org.springframework.boot.test.context.SpringBootTest.WebEnvironment.RANDOM_PORT;
import static org.springframework.cloud.gateway.server.mvc.handler.GatewayRouterFunctions.route;

/**
 * Integration tests verifying that the Gateway MVC CORS filter executes before Spring
 * Security's filter chain so CORS preflight requests are not rejected by authentication.
 *
 * @author Fatih Celik
 */
@SpringBootTest(webEnvironment = RANDOM_PORT)
class CorsWithSpringSecurityMvcTests {

	@Autowired
	private RestTestClient testClient;

	@Test
	void preFlightSucceedsBeforeSpringSecurityAuthentication() {
		testClient.options()
			.uri("/secured/resource")
			.header(HttpHeaders.ORIGIN, "https://domain.com")
			.header(HttpHeaders.ACCESS_CONTROL_REQUEST_METHOD, "GET")
			.exchange()
			.expectStatus()
			.isOk()
			.expectHeader()
			.valueEquals(HttpHeaders.ACCESS_CONTROL_ALLOW_ORIGIN, "https://domain.com")
			.expectHeader()
			.valueEquals(HttpHeaders.ACCESS_CONTROL_ALLOW_CREDENTIALS, "true");
	}

	@Test
	void preFlightFromDisallowedOriginIsForbidden() {
		testClient.options()
			.uri("/secured/resource")
			.header(HttpHeaders.ORIGIN, "https://evil.example.com")
			.header(HttpHeaders.ACCESS_CONTROL_REQUEST_METHOD, "GET")
			.exchange()
			.expectStatus()
			.isForbidden();
	}

	@Test
	void unauthenticatedActualRequestStillRequiresAuthentication() {
		testClient.get()
			.uri("/secured/resource")
			.header(HttpHeaders.ORIGIN, "https://domain.com")
			.exchange()
			.expectStatus()
			.isUnauthorized()
			.expectHeader()
			.valueEquals(HttpHeaders.ACCESS_CONTROL_ALLOW_ORIGIN, "https://domain.com");
	}

	@SpringBootConfiguration
	@EnableAutoConfiguration
	static class TestConfig implements GatewayMvcCorsConfigurer {

		@Bean
		SecurityFilterChain securityFilterChain(HttpSecurity http) throws Exception {
			http.authorizeHttpRequests(auth -> auth.anyRequest().authenticated()).httpBasic(Customizer.withDefaults());
			return http.build();
		}

		@Bean
		RouterFunction<ServerResponse> securedRoute() {
			return route("secured_route").GET("/secured/resource", request -> ServerResponse.ok().body("secret"))
				.build();
		}

		@Override
		public void addRouteCorsMappings(GatewayCorsRegistry registry) {
			registry.addMapping("/secured/**")
				.allowedOrigins("https://domain.com")
				.allowedMethods("GET", "POST")
				.allowCredentials(true);
		}

	}

}
