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

package org.springframework.cloud.gateway.handler;

import java.net.URI;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.BooleanSupplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import reactor.core.publisher.Mono;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.SpringBootConfiguration;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.cloud.gateway.event.RefreshRoutesEvent;
import org.springframework.cloud.gateway.handler.predicate.PredicateDefinition;
import org.springframework.cloud.gateway.route.InMemoryRouteDefinitionRepository;
import org.springframework.cloud.gateway.route.Route;
import org.springframework.cloud.gateway.route.RouteDefinition;
import org.springframework.cloud.gateway.route.RouteLocator;
import org.springframework.cloud.gateway.route.builder.RouteLocatorBuilder;
import org.springframework.cloud.gateway.test.BaseWebClientTests;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.ActiveProfiles;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.fail;
import static org.springframework.boot.test.context.SpringBootTest.WebEnvironment.RANDOM_PORT;

/**
 * Boots a gateway with the route index enabled and routes from YAML (profile
 * {@code route-index}), the Java DSL, the discovery client locator and the
 * {@link InMemoryRouteDefinitionRepository}.
 *
 * @author Sandeep Kumar
 */
@SpringBootTest(webEnvironment = RANDOM_PORT,
		properties = { "spring.cloud.gateway.server.webflux.route-index-enabled=true",
				"logging.level.org.springframework.cloud.gateway.handler.IndexedRoutePredicateHandlerMapping=INFO" })
@ActiveProfiles("route-index")
@DirtiesContext
@ExtendWith(OutputCaptureExtension.class)
class RouteIndexIntegrationTests extends BaseWebClientTests {

	private static final Pattern STATS = Pattern.compile("Route index built: routes=(\\d+), constrained=(\\d+), "
			+ "unconstrained=(\\d+), keys=(\\d+), maxCandidates=(\\d+)");

	private static final String DISCOVERY_ROUTE_ID = "discovery_" + SERVICE_ID;

	private static final Set<String> UNCONSTRAINED_ROUTE_IDS = Set.of("yaml_host", "yaml_header");

	@Autowired
	private RoutePredicateHandlerMapping handlerMapping;

	@Autowired
	private RouteLocator routeLocator;

	@Autowired
	private InMemoryRouteDefinitionRepository repository;

	@Autowired
	private ApplicationEventPublisher publisher;

	@Test
	void indexedMappingIsRegistered() {
		assertThat(this.handlerMapping).isExactlyInstanceOf(IndexedRoutePredicateHandlerMapping.class);
	}

	@Test
	void indexedPathsAreRoutedForAllSources() {
		assertRoutedTo("/get", "yaml_get");
		assertRoutedTo("/anything/index", "yaml_anything");
		assertRoutedTo("/dsl/get", "dsl_route");
		assertRoutedTo("/" + SERVICE_ID + "/get", DISCOVERY_ROUTE_ID);
	}

	@Test
	void unconstrainedRoutesAreEvaluatedForAnyPath() {
		this.testClient.get()
			.uri("/headers")
			.header(HttpHeaders.HOST, "www.routeindex.org")
			.exchange()
			.expectStatus()
			.isOk()
			.expectHeader()
			.valueEquals(ROUTE_ID_HEADER, "yaml_host");

		this.testClient.get()
			.uri("/headers")
			.header("X-Route-Index", "yes")
			.exchange()
			.expectStatus()
			.isOk()
			.expectHeader()
			.valueEquals(ROUTE_ID_HEADER, "yaml_header");
	}

	@Test
	void unmatchedPathsReturnNotFound() {
		this.testClient.get().uri("/headers").exchange().expectStatus().isNotFound();
		this.testClient.get().uri("/unknown/get").exchange().expectStatus().isNotFound();
		this.testClient.get().uri("/").exchange().expectStatus().isNotFound();
		// key "anything" is indexed, but Method=GET does not match
		this.testClient.post().uri("/anything/index").exchange().expectStatus().isNotFound();
	}

	@Test
	void refreshAddsReachableRoute(CapturedOutput output) {
		this.testClient.get().uri("/status/200").exchange().expectStatus().isNotFound();

		RouteDefinition definition = new RouteDefinition();
		definition.setId("dynamic_status");
		definition.setUri(URI.create("lb://" + SERVICE_ID));
		definition.setPredicates(List.of(new PredicateDefinition("Path=/status/{code}")));
		this.repository.save(Mono.just(definition)).block();

		int builds = statsLines(output).size();
		this.publisher.publishEvent(new RefreshRoutesEvent(this));
		await(() -> statsLines(output).size() > builds);

		assertRoutedTo("/status/200", "dynamic_status");
		assertThat(lastStats(output).get("routes")).isEqualTo(routeIds().size());
	}

	@Test
	void routesFromAllSourcesAreCountedAsConstrained(CapturedOutput output) {
		int builds = statsLines(output).size();
		this.publisher.publishEvent(new RefreshRoutesEvent(this));
		await(() -> statsLines(output).size() > builds);

		List<Route> routes = this.routeLocator.getRoutes().collectList().block();
		assertThat(routes).isNotNull();
		Set<String> ids = routes.stream().map(Route::getId).collect(Collectors.toSet());
		assertThat(ids).contains("yaml_get", "yaml_anything", "dsl_route", DISCOVERY_ROUTE_ID)
			.containsAll(UNCONSTRAINED_ROUTE_IDS);

		Map<String, Integer> stats = lastStats(output);
		int constrained = routes.size() - UNCONSTRAINED_ROUTE_IDS.size();
		assertThat(stats.get("routes")).isEqualTo(routes.size());
		assertThat(stats.get("unconstrained")).isEqualTo(UNCONSTRAINED_ROUTE_IDS.size());
		assertThat(stats.get("constrained")).isEqualTo(constrained).isGreaterThanOrEqualTo(4);
		// every constrained route declares exactly one distinct key
		assertThat(stats.get("keys")).isEqualTo(constrained);
		assertThat(stats.get("maxCandidates")).isEqualTo(1 + UNCONSTRAINED_ROUTE_IDS.size());

		// per source: YAML, Java DSL and discovery routes are indexed by their first
		// segment
		Map<String, Set<String>> keys = routes.stream()
			.collect(Collectors.toMap(Route::getId, r -> RouteIndex.requiredFirstPathSegments(r.getPredicate())));
		assertThat(keys).containsEntry("yaml_get", Set.of("get"))
			.containsEntry("yaml_anything", Set.of("anything"))
			.containsEntry("dsl_route", Set.of("dsl"))
			.containsEntry(DISCOVERY_ROUTE_ID, Set.of(SERVICE_ID))
			.containsEntry("yaml_host", Set.of())
			.containsEntry("yaml_header", Set.of());
	}

	private void assertRoutedTo(String path, String routeId) {
		this.testClient.get()
			.uri(path)
			.exchange()
			.expectStatus()
			.isOk()
			.expectHeader()
			.valueEquals(ROUTE_ID_HEADER, routeId)
			.expectHeader()
			.valueEquals(HANDLER_MAPPER_HEADER, RoutePredicateHandlerMapping.class.getSimpleName());
	}

	private Set<String> routeIds() {
		List<Route> routes = this.routeLocator.getRoutes().collectList().block();
		assertThat(routes).isNotNull();
		return routes.stream().map(Route::getId).collect(Collectors.toSet());
	}

	private static List<String> statsLines(CapturedOutput output) {
		Matcher matcher = STATS.matcher(output.getOut());
		List<String> lines = new ArrayList<>();
		while (matcher.find()) {
			lines.add(matcher.group());
		}
		return lines;
	}

	private static Map<String, Integer> lastStats(CapturedOutput output) {
		List<String> lines = statsLines(output);
		assertThat(lines).as("Route index statistics line").isNotEmpty();
		Matcher last = STATS.matcher(lines.get(lines.size() - 1));
		assertThat(last.matches()).isTrue();
		return Map.of("routes", Integer.parseInt(last.group(1)), "constrained", Integer.parseInt(last.group(2)),
				"unconstrained", Integer.parseInt(last.group(3)), "keys", Integer.parseInt(last.group(4)),
				"maxCandidates", Integer.parseInt(last.group(5)));
	}

	private static void await(BooleanSupplier condition) {
		long deadline = System.nanoTime() + Duration.ofSeconds(10).toNanos();
		while (!condition.getAsBoolean()) {
			if (System.nanoTime() > deadline) {
				fail("Condition not met within 10 seconds");
			}
			try {
				Thread.sleep(50);
			}
			catch (InterruptedException ex) {
				Thread.currentThread().interrupt();
				fail("Interrupted while waiting", ex);
			}
		}
	}

	@EnableAutoConfiguration
	@SpringBootConfiguration
	@Import(DefaultTestConfig.class)
	static class TestConfig {

		@Bean
		RouteLocator routeIndexDslRoutes(RouteLocatorBuilder builder) {
			return builder.routes()
				.route("dsl_route",
						r -> r.path("/dsl/**")
							.and()
							.method(HttpMethod.GET)
							.filters(f -> f.setPath("/httpbin/get"))
							.uri("lb://" + SERVICE_ID))
				.build();
		}

	}

}
