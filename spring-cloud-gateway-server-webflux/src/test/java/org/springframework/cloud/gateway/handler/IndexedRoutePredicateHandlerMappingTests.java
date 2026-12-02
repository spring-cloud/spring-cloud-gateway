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

import java.net.InetSocketAddress;
import java.net.URI;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;

import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import org.springframework.boot.webflux.autoconfigure.WebFluxProperties;
import org.springframework.cloud.gateway.config.GatewayProperties;
import org.springframework.cloud.gateway.config.GlobalCorsProperties;
import org.springframework.cloud.gateway.event.RefreshRoutesResultEvent;
import org.springframework.cloud.gateway.filter.cors.CorsGatewayFilterApplicationListener;
import org.springframework.cloud.gateway.handler.predicate.HostRoutePredicateFactory;
import org.springframework.cloud.gateway.handler.predicate.PathRoutePredicateFactory;
import org.springframework.cloud.gateway.handler.predicate.VersionRoutePredicateFactory;
import org.springframework.cloud.gateway.route.Route;
import org.springframework.cloud.gateway.route.RouteLocator;
import org.springframework.core.env.Environment;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.server.PathContainer;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.mock.http.server.reactive.MockServerHttpRequest;
import org.springframework.mock.web.server.MockServerWebExchange;
import org.springframework.web.accept.ApiVersionHolder;
import org.springframework.web.accept.SemanticApiVersionParser;
import org.springframework.web.cors.CorsConfiguration;
import org.springframework.web.reactive.HandlerMapping;
import org.springframework.web.reactive.accept.DefaultApiVersionStrategy;
import org.springframework.web.server.ServerWebExchange;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.cloud.gateway.support.ServerWebExchangeUtils.GATEWAY_HANDLER_MAPPER_ATTR;
import static org.springframework.cloud.gateway.support.ServerWebExchangeUtils.GATEWAY_PREDICATE_PATH_CONTAINER_ATTR;
import static org.springframework.cloud.gateway.support.ServerWebExchangeUtils.GATEWAY_ROUTE_ATTR;
import static org.springframework.cloud.gateway.support.ServerWebExchangeUtils.URI_TEMPLATE_VARIABLES_ATTRIBUTE;

/**
 * Unit tests for {@link IndexedRoutePredicateHandlerMapping}: request key derivation
 * (Requirement 5) and behavior inherited from {@link RoutePredicateHandlerMapping}
 * (Requirement 9.1). Inherited behavior is checked by comparing the outcome of
 * {@link HandlerMapping#getHandler} with a {@link RoutePredicateHandlerMapping} built
 * from the same arguments, with the index built.
 *
 * @author Sandeep Kumar
 */
class IndexedRoutePredicateHandlerMappingTests {

	private static final String ROUTE_PATH_MAPPER = "RoutePredicateHandlerMapping";

	private static final String ALLOWED_ORIGIN = "https://allowed.example";

	// ---------------------------------------------------------------- request key

	@Test
	void requestKeyOfRootPathIsEmpty() {
		assertThat(IndexedRoutePredicateHandlerMapping.firstPathSegment(exchange("/"))).isEmpty();
	}

	@Test
	void requestKeyIsDecodedFirstSegment() {
		assertThat(IndexedRoutePredicateHandlerMapping.firstPathSegment(exchange("/api/x"))).isEqualTo("api");
		MockServerWebExchange encoded = exchange("/%61pi/x");
		assertThat(encoded.getRequest().getURI().getRawPath()).isEqualTo("/%61pi/x");
		assertThat(IndexedRoutePredicateHandlerMapping.firstPathSegment(encoded)).isEqualTo("api");
		assertThat(IndexedRoutePredicateHandlerMapping.firstPathSegment(exchange("/api;v=1/x"))).isEqualTo("api");
	}

	@Test
	void requestKeyCreatesAndStoresPathContainerWhenAbsent() {
		MockServerWebExchange exchange = exchange("/%61pi;v=1/x");
		assertThat(exchange.getAttributes()).doesNotContainKey(GATEWAY_PREDICATE_PATH_CONTAINER_ATTR);

		assertThat(IndexedRoutePredicateHandlerMapping.firstPathSegment(exchange)).isEqualTo("api");

		Object stored = exchange.getAttributes().get(GATEWAY_PREDICATE_PATH_CONTAINER_ATTR);
		assertThat(stored).isInstanceOf(PathContainer.class);
		assertThat(((PathContainer) stored).value())
			.isEqualTo(PathContainer.parsePath(exchange.getRequest().getURI().getRawPath()).value());
	}

	@Test
	void requestKeyReusesExistingPathContainer() {
		MockServerWebExchange exchange = exchange("/api/x");
		PathContainer existing = PathContainer.parsePath("/other/y");
		exchange.getAttributes().put(GATEWAY_PREDICATE_PATH_CONTAINER_ATTR, existing);

		assertThat(IndexedRoutePredicateHandlerMapping.firstPathSegment(exchange)).isEqualTo("other");
		assertThat(exchange.getAttributes().get(GATEWAY_PREDICATE_PATH_CONTAINER_ATTR)).isSameAs(existing);
	}

	@Test
	void candidateLookupStoresPathContainerForPathPredicate() {
		IndexedRoutePredicateHandlerMapping indexed = mappings(defaultRoutes()).indexed();
		MockServerWebExchange exchange = exchange("/api/x");

		indexed.getCandidateRoutes(exchange).blockLast();

		assertThat(exchange.getAttributes()).containsKey(GATEWAY_PREDICATE_PATH_CONTAINER_ATTR);
	}

	@Test
	void lookupReusesExistingPathContainer() {
		IndexedRoutePredicateHandlerMapping indexed = mappings(defaultRoutes()).indexed();
		MockServerWebExchange exchange = exchange("/api/x");
		PathContainer existing = PathContainer.parsePath("/api/x");
		exchange.getAttributes().put(GATEWAY_PREDICATE_PATH_CONTAINER_ATTR, existing);

		assertThat(indexed.getHandler(exchange).block()).isNotNull();

		assertThat(routeId(exchange)).isEqualTo("api");
		assertThat(exchange.getAttributes().get(GATEWAY_PREDICATE_PATH_CONTAINER_ATTR)).isSameAs(existing);
	}

	@Test
	void rootPathSelectsOnlyUnconstrainedRoutes() {
		IndexedRoutePredicateHandlerMapping indexed = mappings(defaultRoutes()).indexed();

		assertCandidates(indexed, "/", "fallback");
		assertCandidates(indexed, "/api/x", "api", "fallback");
	}

	// ---------------------------------------------------------------- inherited behavior

	@Test
	void handlerMapperAttributeIsRoutePredicateHandlerMapping() {
		Mappings mappings = mappings(defaultRoutes());

		Outcome matched = assertSameOutcome(mappings,
				() -> MockServerHttpRequest.get("http://localhost/api/x").build());
		Outcome fallback = assertSameOutcome(mappings,
				() -> MockServerHttpRequest.get("http://localhost/unknown/x").build());

		assertThat(matched.routeId()).isEqualTo("api");
		assertThat(matched.handlerMapper()).isEqualTo(ROUTE_PATH_MAPPER);
		assertThat(fallback.routeId()).isEqualTo("fallback");
		assertThat(fallback.handlerMapper()).isEqualTo(ROUTE_PATH_MAPPER);
	}

	@Test
	void orderIsSameAsLinearMapping() {
		Mappings defaults = mappings(defaultRoutes());
		assertThat(defaults.indexed().getOrder()).isEqualTo(defaults.linear().getOrder()).isEqualTo(1);

		MockEnvironment environment = new MockEnvironment()
			.withProperty(GatewayProperties.PREFIX + ".handler-mapping.order", "-5");
		Mappings configured = mappings(defaultRoutes(), new GlobalCorsProperties(), environment);
		assertThat(configured.indexed().getOrder()).isEqualTo(configured.linear().getOrder()).isEqualTo(-5);
	}

	@Test
	void requestsOnDifferentManagementPortAreNotHandled() {
		MockEnvironment environment = new MockEnvironment().withProperty("server.port", "8080")
			.withProperty("management.server.port", "8081");
		Mappings mappings = mappings(defaultRoutes(), new GlobalCorsProperties(), environment);

		Outcome management = assertSameOutcome(mappings, () -> requestOnPort("/api/x", 8081));
		Outcome server = assertSameOutcome(mappings, () -> requestOnPort("/api/x", 8080));

		assertThat(management.handled()).isFalse();
		assertThat(management.handlerMapper()).isNull();
		assertThat(server.handled()).isTrue();
		assertThat(server.routeId()).isEqualTo("api");
	}

	@Test
	void requestsOnSameManagementPortAreHandled() {
		MockEnvironment environment = new MockEnvironment().withProperty("server.port", "8080")
			.withProperty("management.server.port", "8080");
		Mappings mappings = mappings(defaultRoutes(), new GlobalCorsProperties(), environment);

		Outcome outcome = assertSameOutcome(mappings, () -> requestOnPort("/api/x", 8080));

		assertThat(outcome.routeId()).isEqualTo("api");
	}

	@Test
	void globalCorsConfigurationIsApplied() {
		GlobalCorsProperties cors = new GlobalCorsProperties();
		cors.getCorsConfigurations().put("/**", corsConfiguration(ALLOWED_ORIGIN));
		Mappings mappings = mappings(defaultRoutes(), cors, new MockEnvironment());

		Outcome allowed = assertSameOutcome(mappings, () -> preflight("/api/x", ALLOWED_ORIGIN));
		Outcome rejected = assertSameOutcome(mappings, () -> preflight("/api/x", "https://rejected.example"));
		Outcome actual = assertSameOutcome(mappings,
				() -> MockServerHttpRequest.get("http://localhost/api/x")
					.header(HttpHeaders.ORIGIN, ALLOWED_ORIGIN)
					.build());

		assertThat(allowed.allowOrigin()).isEqualTo(ALLOWED_ORIGIN);
		assertThat(rejected.status()).isEqualTo(HttpStatus.FORBIDDEN);
		assertThat(actual.routeId()).isEqualTo("api");
		assertThat(actual.allowOrigin()).isEqualTo(ALLOWED_ORIGIN);
	}

	@Test
	void corsGatewayFilterApplicationListenerConfiguresMapping() {
		String routeOrigin = "https://route.example";
		Route corsRoute = Route.async()
			.id("cors")
			.uri("http://localhost")
			.asyncPredicate(path("/cors/**"))
			.metadata("cors", Map.of("allowedOrigins", List.of(routeOrigin), "allowedMethods", List.of("GET")))
			.build();
		List<Route> routes = List.of(corsRoute, route("api", path("/api/**")));
		GlobalCorsProperties cors = new GlobalCorsProperties();
		Mappings mappings = mappings(routes, cors, new MockEnvironment());
		RouteLocator routeLocator = () -> Flux.fromIterable(routes);
		RefreshRoutesResultEvent event = new RefreshRoutesResultEvent(this);
		new CorsGatewayFilterApplicationListener(cors, mappings.linear(), routeLocator).onApplicationEvent(event);
		new CorsGatewayFilterApplicationListener(cors, mappings.indexed(), routeLocator).onApplicationEvent(event);

		Outcome allowed = assertSameOutcome(mappings, () -> preflight("/cors/x", routeOrigin));
		Outcome rejected = assertSameOutcome(mappings, () -> preflight("/cors/x", ALLOWED_ORIGIN));

		assertThat(allowed.allowOrigin()).isEqualTo(routeOrigin);
		assertThat(rejected.status()).isEqualTo(HttpStatus.FORBIDDEN);
	}

	@Test
	void apiVersionStrategyIsApplied() {
		DefaultApiVersionStrategy strategy = new DefaultApiVersionStrategy(
				List.of(exchange -> exchange.getRequest().getQueryParams().getFirst("version")),
				new SemanticApiVersionParser(), false, null, true, null, null);
		VersionRoutePredicateFactory versionFactory = new VersionRoutePredicateFactory(strategy);
		List<Route> routes = List.of(
				route("v1",
						path("/api/**").and(versionFactory
							.applyAsync(new VersionRoutePredicateFactory.Config().setVersion("1.0")))),
				route("v2",
						path("/api/**").and(versionFactory
							.applyAsync(new VersionRoutePredicateFactory.Config().setVersion("2.0")))),
				route("fallback", exchange -> Mono.just(true)));
		Mappings mappings = mappings(routes);
		mappings.linear().setApiVersionStrategy(strategy);
		mappings.indexed().setApiVersionStrategy(strategy);
		assertCandidates(mappings.indexed(), "/api/x", "v1", "v2", "fallback");

		Outcome v2 = assertSameOutcome(mappings,
				() -> MockServerHttpRequest.get("http://localhost/api/x?version=2.0").build());
		Outcome unsupported = assertSameOutcome(mappings,
				() -> MockServerHttpRequest.get("http://localhost/api/x?version=3.0").build());

		assertThat(v2.routeId()).isEqualTo("v2");
		assertThat(v2.apiVersion()).isNotEmpty();
		assertThat(unsupported.error()).isNotNull();
	}

	// ---------------------------------------------------------------- behavior
	// differences

	/**
	 * Pins the documented side-effect difference (Requirements 11.2 and 11.3): the
	 * predicates of a route skipped by the index are not evaluated, so URI variables that
	 * a {@code Host} predicate would have put before a non-matching {@code Path} in the
	 * same route are missing. Route selection is the same. This test fails if the
	 * difference disappears or changes, so that any change to it is deliberate and the
	 * reference documentation is updated with it.
	 */
	@Test
	void uriVariablesFromHostOfSkippedRouteAreNotPut() {
		Mappings mappings = mappings(List.of(route("a", and(host("{tenant}.example.com"), path("/billing/**"))),
				route("b", path("/orders/{id}"))));
		assertCandidates(mappings.indexed(), "/orders/1", "b");

		MockServerWebExchange linear = tenantExchange();
		MockServerWebExchange indexed = tenantExchange();
		assertThat(mappings.linear().getHandler(linear).block()).isNotNull();
		assertThat(mappings.indexed().getHandler(indexed).block()).isNotNull();

		assertThat(routeId(linear)).isEqualTo("b");
		assertThat(routeId(indexed)).isEqualTo("b");
		assertThat(uriVariables(linear)).containsExactlyInAnyOrderEntriesOf(Map.of("tenant", "acme", "id", "1"));
		assertThat(uriVariables(indexed)).containsExactlyInAnyOrderEntriesOf(Map.of("id", "1"));
	}

	/**
	 * With {@code Path} first in route {@code a}, AND evaluation stops at the failed
	 * {@code Path} in the linear lookup, so both mappings give the same URI variables
	 * (the workaround documented for Requirement 11.2).
	 */
	@Test
	void uriVariablesAreSameWhenPathPrecedesHost() {
		Mappings mappings = mappings(List.of(route("a", and(path("/billing/**"), host("{tenant}.example.com"))),
				route("b", path("/orders/{id}"))));

		MockServerWebExchange linear = tenantExchange();
		MockServerWebExchange indexed = tenantExchange();
		assertThat(mappings.linear().getHandler(linear).block()).isNotNull();
		assertThat(mappings.indexed().getHandler(indexed).block()).isNotNull();

		assertThat(routeId(linear)).isEqualTo("b");
		assertThat(routeId(indexed)).isEqualTo("b");
		assertThat(uriVariables(linear)).containsExactlyInAnyOrderEntriesOf(Map.of("id", "1"));
		assertThat(uriVariables(indexed)).containsExactlyInAnyOrderEntriesOf(Map.of("id", "1"));
	}

	// ---------------------------------------------------------------- helpers

	private static List<Route> defaultRoutes() {
		return List.of(route("api", path("/api/**")), route("other", path("/other/**")),
				route("fallback", exchange -> Mono.just(true)));
	}

	private static Route route(String id, AsyncPredicate<ServerWebExchange> predicate) {
		return Route.async().id(id).uri("http://localhost").asyncPredicate(predicate).build();
	}

	private static AsyncPredicate<ServerWebExchange> path(String... patterns) {
		return new PathRoutePredicateFactory(new WebFluxProperties())
			.applyAsync(new PathRoutePredicateFactory.Config().setPatterns(Arrays.asList(patterns)));
	}

	private static AsyncPredicate<ServerWebExchange> host(String... patterns) {
		return new HostRoutePredicateFactory()
			.applyAsync(new HostRoutePredicateFactory.Config().setPatterns(Arrays.asList(patterns)));
	}

	/**
	 * Combines predicates the way {@code RouteDefinitionRouteLocator} combines the
	 * predicates of a route definition: {@code And(And(true, first), second)}.
	 */
	private static AsyncPredicate<ServerWebExchange> and(AsyncPredicate<ServerWebExchange> first,
			AsyncPredicate<ServerWebExchange> second) {
		return AsyncPredicate.from(exchange -> true).and(first).and(second);
	}

	/**
	 * Creates the exchange for {@code GET http://acme.example.com/orders/1}.
	 */
	private static MockServerWebExchange tenantExchange() {
		return MockServerWebExchange
			.from(MockServerHttpRequest.method(HttpMethod.GET, URI.create("http://acme.example.com/orders/1"))
				.header(HttpHeaders.HOST, "acme.example.com")
				.build());
	}

	private static Map<String, String> uriVariables(ServerWebExchange exchange) {
		Map<String, String> variables = exchange.getAttribute(URI_TEMPLATE_VARIABLES_ATTRIBUTE);
		return (variables != null) ? variables : Map.of();
	}

	private static CorsConfiguration corsConfiguration(String origin) {
		CorsConfiguration configuration = new CorsConfiguration();
		configuration.setAllowedOrigins(List.of(origin));
		configuration.setAllowedMethods(List.of("GET"));
		return configuration;
	}

	/**
	 * Creates an exchange whose raw request path is exactly {@code rawPath} (no further
	 * encoding, unlike the URI template variant of {@link MockServerHttpRequest#get}).
	 */
	private static MockServerWebExchange exchange(String rawPath) {
		return MockServerWebExchange
			.from(MockServerHttpRequest.method(HttpMethod.GET, URI.create("http://localhost" + rawPath)).build());
	}

	private static MockServerHttpRequest requestOnPort(String rawPath, int port) {
		return MockServerHttpRequest.get("http://localhost:" + port + rawPath)
			.localAddress(new InetSocketAddress("localhost", port))
			.build();
	}

	private static MockServerHttpRequest preflight(String rawPath, String origin) {
		return MockServerHttpRequest.options("http://localhost" + rawPath)
			.header(HttpHeaders.ORIGIN, origin)
			.header(HttpHeaders.ACCESS_CONTROL_REQUEST_METHOD, "GET")
			.build();
	}

	private static Mappings mappings(List<Route> routes) {
		return mappings(routes, new GlobalCorsProperties(), new MockEnvironment());
	}

	/**
	 * Creates a linear and an indexed mapping from the same arguments and builds the
	 * index (synchronously, because the route locator is synchronous).
	 */
	private static Mappings mappings(List<Route> routes, GlobalCorsProperties cors, Environment environment) {
		RouteLocator routeLocator = () -> Flux.fromIterable(routes);
		FilteringWebHandler webHandler = new FilteringWebHandler(List.of(), false);
		RoutePredicateHandlerMapping linear = new RoutePredicateHandlerMapping(webHandler, routeLocator, cors,
				environment);
		IndexedRoutePredicateHandlerMapping indexed = new IndexedRoutePredicateHandlerMapping(webHandler, routeLocator,
				cors, environment);
		indexed.onApplicationEvent(new RefreshRoutesResultEvent(routeLocator));
		return new Mappings(linear, indexed);
	}

	private static void assertCandidates(IndexedRoutePredicateHandlerMapping indexed, String rawPath,
			String... expectedIds) {
		List<String> ids = indexed.getCandidateRoutes(exchange(rawPath)).map(Route::getId).collectList().block();
		assertThat(ids).containsExactly(expectedIds);
	}

	/**
	 * Runs {@link HandlerMapping#getHandler} on both mappings, each with a fresh exchange
	 * for the request, and asserts that the outcomes are equal.
	 */
	private static Outcome assertSameOutcome(Mappings mappings, Supplier<MockServerHttpRequest> request) {
		Outcome linear = outcome(mappings.linear(), request.get());
		Outcome indexed = outcome(mappings.indexed(), request.get());
		assertThat(indexed).isEqualTo(linear);
		return indexed;
	}

	private static Outcome outcome(RoutePredicateHandlerMapping mapping, MockServerHttpRequest request) {
		MockServerWebExchange exchange = MockServerWebExchange.from(request);
		boolean handled = false;
		String error = null;
		try {
			handled = Mono.defer(() -> mapping.getHandler(exchange)).blockOptional().isPresent();
		}
		catch (RuntimeException ex) {
			error = ex.getClass().getName();
		}
		return new Outcome(handled, routeId(exchange), exchange.getAttribute(GATEWAY_HANDLER_MAPPER_ATTR),
				exchange.getResponse().getStatusCode(),
				exchange.getResponse().getHeaders().getAccessControlAllowOrigin(), apiVersion(exchange), error);
	}

	private static @Nullable String apiVersion(ServerWebExchange exchange) {
		Object version = exchange.getAttribute(HandlerMapping.API_VERSION_ATTRIBUTE);
		if (version instanceof ApiVersionHolder holder) {
			return holder.hasVersion() ? String.valueOf(holder.getVersion()) : "";
		}
		return (version != null) ? version.toString() : null;
	}

	private static @Nullable String routeId(ServerWebExchange exchange) {
		Route route = exchange.getAttribute(GATEWAY_ROUTE_ATTR);
		return (route != null) ? route.getId() : null;
	}

	private record Mappings(RoutePredicateHandlerMapping linear, IndexedRoutePredicateHandlerMapping indexed) {

	}

	/**
	 * Observable result of one {@link HandlerMapping#getHandler} call.
	 */
	private record Outcome(boolean handled, @Nullable String routeId, @Nullable String handlerMapper,
			@Nullable Object status, @Nullable String allowOrigin, @Nullable String apiVersion,
			@Nullable String error) {

	}

}
