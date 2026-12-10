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

package org.springframework.cloud.gateway.actuate;

import java.net.URI;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.cloud.gateway.event.RefreshRoutesResultEvent;
import org.springframework.cloud.gateway.filter.FilterDefinition;
import org.springframework.cloud.gateway.handler.predicate.PredicateDefinition;
import org.springframework.cloud.gateway.route.RouteDefinition;
import org.springframework.cloud.gateway.test.PermitAllSecurityConfiguration;
import org.springframework.context.ApplicationListener;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.web.reactive.server.WebTestClient;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.boot.test.context.SpringBootTest.WebEnvironment.RANDOM_PORT;

@SpringBootTest(classes = GatewayControllerEndpointBeanReferencesTests.TestConfig.class,
		properties = { "spring.config.name=bean-reference-test", "management.endpoint.gateway.enabled=true",
				"management.endpoints.web.exposure.include=gateway",
				"spring.cloud.gateway.actuator.verbose.enabled=true" },
		webEnvironment = RANDOM_PORT)
@DirtiesContext
public class GatewayControllerEndpointBeanReferencesTests {

	private static final String SECRET = "synthetic-actuator-secret";

	@Autowired
	WebTestClient client;

	@LocalServerPort
	int port;

	@Autowired
	RefreshListener refreshListener;

	@Autowired
	SensitiveBean sensitiveBean;

	@ParameterizedTest
	@ValueSource(strings = { "#{'' + @sensitiveBean}", "#{@sensitiveBean}#{''}" })
	void routeExpressionsDoNotExposeBeanContents(String expression) throws InterruptedException {
		RouteDefinition route = new RouteDefinition();
		route.setUri(URI.create("http://localhost:" + port));
		route.setPredicates(List.of(new PredicateDefinition("Path=/bean-reference")));
		FilterDefinition filter = new FilterDefinition();
		filter.setName("AddResponseHeader");
		filter.setArgs(Map.of("name", "X-Bean", "value", expression));
		route.setFilters(List.of(filter, new FilterDefinition("SetPath=/test-target")));
		client.post()
			.uri("/actuator/gateway/routes/bean-reference")
			.bodyValue(route)
			.exchange()
			.expectStatus()
			.isCreated();

		refreshListener.events.clear();
		client.post().uri("/actuator/gateway/refresh").exchange().expectStatus().isOk();
		RefreshRoutesResultEvent event = refreshListener.events.poll(10, TimeUnit.SECONDS);
		assertThat(event).isNotNull();
		assertThat(event.getThrowable()).isNull();

		client.get()
			.uri("/actuator/gateway/routes/bean-reference")
			.exchange()
			.expectStatus()
			.isOk()
			.expectBody(String.class)
			.value(body -> assertThat(body).contains("sensitiveBean").doesNotContain(SECRET));
		client.get()
			.uri("/bean-reference")
			.exchange()
			.expectStatus()
			.isOk()
			.expectHeader()
			.valueEquals("X-Bean", "sensitiveBean");
		assertThat(sensitiveBean.toStringCalls).hasValue(0);
	}

	@Configuration(proxyBeanMethods = false)
	@EnableAutoConfiguration
	@Import({ PermitAllSecurityConfiguration.class, TargetController.class })
	static class TestConfig {

		@Bean
		SensitiveBean sensitiveBean() {
			return new SensitiveBean(SECRET);
		}

		@Bean
		RefreshListener refreshListener() {
			return new RefreshListener();
		}

	}

	static class RefreshListener implements ApplicationListener<RefreshRoutesResultEvent> {

		final BlockingQueue<RefreshRoutesResultEvent> events = new ArrayBlockingQueue<>(10);

		@Override
		public void onApplicationEvent(RefreshRoutesResultEvent event) {
			this.events.offer(event);
		}

	}

	@RestController
	static class TargetController {

		@GetMapping("/test-target")
		String target() {
			return "ok";
		}

	}

	public static class SensitiveBean {

		private final String value;

		private final AtomicInteger toStringCalls = new AtomicInteger();

		public SensitiveBean(String value) {
			this.value = value;
		}

		@Override
		public String toString() {
			this.toStringCalls.incrementAndGet();
			return this.value;
		}

	}

}
