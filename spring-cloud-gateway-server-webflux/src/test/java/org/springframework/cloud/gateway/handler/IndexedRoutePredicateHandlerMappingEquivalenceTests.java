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

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;
import java.util.Random;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Flux;

import org.springframework.boot.webflux.autoconfigure.WebFluxProperties;
import org.springframework.cloud.gateway.config.GlobalCorsProperties;
import org.springframework.cloud.gateway.event.RefreshRoutesResultEvent;
import org.springframework.cloud.gateway.handler.RouteTableGenerators.RequestSpec;
import org.springframework.cloud.gateway.handler.predicate.HeaderRoutePredicateFactory;
import org.springframework.cloud.gateway.handler.predicate.MethodRoutePredicateFactory;
import org.springframework.cloud.gateway.handler.predicate.PathRoutePredicateFactory;
import org.springframework.cloud.gateway.route.Route;
import org.springframework.cloud.gateway.route.RouteLocator;
import org.springframework.http.HttpMethod;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.mock.web.server.MockServerWebExchange;
import org.springframework.web.server.ServerWebExchange;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.cloud.gateway.handler.RouteTableGenerators.HEADER_NAME;
import static org.springframework.cloud.gateway.support.ServerWebExchangeUtils.GATEWAY_PREDICATE_MATCHED_PATH_ATTR;
import static org.springframework.cloud.gateway.support.ServerWebExchangeUtils.GATEWAY_PREDICATE_MATCHED_PATH_ROUTE_ID_ATTR;
import static org.springframework.cloud.gateway.support.ServerWebExchangeUtils.URI_TEMPLATE_VARIABLES_ATTRIBUTE;

/**
 * Lookup equivalence between {@link IndexedRoutePredicateHandlerMapping} and
 * {@link RoutePredicateHandlerMapping} on the same {@link RouteLocator}: same selected
 * route, same URI template variables and same matched path attributes.
 * <p>
 * Routes are built with the real {@code Path}, {@code Method} and {@code Header}
 * factories, composed as {@code RouteDefinitionRouteLocator} composes route definitions
 * ({@code And(...And(And(true, P1), P2)..., Pn)}). No {@code Host} predicate is used, so
 * the documented URI-variable side-effect difference does not apply.
 *
 * @author Sandeep Kumar
 */
class IndexedRoutePredicateHandlerMappingEquivalenceTests {

	private static final PathRoutePredicateFactory PATH = new PathRoutePredicateFactory(new WebFluxProperties());

	private static final MethodRoutePredicateFactory METHOD = new MethodRoutePredicateFactory();

	private static final HeaderRoutePredicateFactory HEADER = new HeaderRoutePredicateFactory();

	private static final List<HttpMethod> METHODS = List.of(HttpMethod.GET, HttpMethod.POST);

	private static final List<String> PATHS = List.of("/orders/1", "/orders/1/items", "/orders", "/order-history/2024",
			"/order-history", "/users/42", "/users", "/billing/7", "/billing/7/x", "/orders/legacy/x", "/foo/legacy/x",
			"/unknown", "/unknown/x", "/", "/%6Frders/1", "/orders;v=1/1", "//orders/1", "/ORDERS/1", "/users%2Fx/1");

	private static final List<@Nullable String> HEADER_VALUES = Arrays.asList(null, "abc", "42");

	private static final int ITERATIONS = 200;

	@Test
	void indexedLookupSelectsSameRouteAsLinearLookup() {
		List<Route> routes = exampleRoutes(true);
		AtomicInteger getRoutesCalls = new AtomicInteger();
		RouteLocator routeLocator = countingRouteLocator(routes, getRoutesCalls);
		RoutePredicateHandlerMapping linear = linearMapping(routeLocator);
		IndexedRoutePredicateHandlerMapping indexed = refreshedIndexedMapping(routeLocator);

		// the index is built and used: candidate lists are the worked example's
		assertThat(candidateIds(indexed, "/orders/1")).containsExactly("orders-post", "header-only", "svc", "orders",
				"catch-all");
		assertThat(candidateIds(indexed, "/order-history/1")).containsExactly("header-only", "svc", "orders",
				"catch-all");
		assertThat(candidateIds(indexed, "/users/1")).containsExactly("header-users", "header-only", "users", "svc",
				"catch-all");
		assertThat(candidateIds(indexed, "/billing/1")).containsExactly("header-only", "billing-get", "svc",
				"catch-all");
		assertThat(candidateIds(indexed, "/unknown")).containsExactly("header-only", "svc", "catch-all");
		assertThat(candidateIds(indexed, "/")).containsExactly("header-only", "svc", "catch-all");

		int comparisons = 0;
		for (RequestSpec request : requests()) {
			int callsBefore = getRoutesCalls.get();
			assertSameLookup(linear, indexed, request);
			// one getRoutes() call for the linear lookup, none for the indexed lookup
			assertThat(getRoutesCalls.get() - callsBefore).as("route locator calls for %s", request).isEqualTo(1);
			comparisons++;
		}
		assertThat(comparisons).isEqualTo(METHODS.size() * PATHS.size() * HEADER_VALUES.size());

		// the comparison is not vacuous: different routes are selected
		assertThat(lookup(indexed, request(HttpMethod.POST, "/orders/1", null)).routeId()).isEqualTo("orders-post");
		assertThat(lookup(indexed, request(HttpMethod.GET, "/orders/1", null)).routeId()).isEqualTo("orders");
		assertThat(lookup(indexed, request(HttpMethod.GET, "/order-history/2024", null)).routeId()).isEqualTo("orders");
		assertThat(lookup(indexed, request(HttpMethod.GET, "/users/42", "abc")).routeId()).isEqualTo("header-users");
		assertThat(lookup(indexed, request(HttpMethod.GET, "/users/42", null)).routeId()).isEqualTo("users");
		assertThat(lookup(indexed, request(HttpMethod.GET, "/unknown", "42")).routeId()).isEqualTo("header-only");
		assertThat(lookup(indexed, request(HttpMethod.GET, "/billing/7", null)).routeId()).isEqualTo("billing-get");
		assertThat(lookup(indexed, request(HttpMethod.POST, "/billing/7", null)).routeId()).isEqualTo("catch-all");
		assertThat(lookup(indexed, request(HttpMethod.GET, "/orders/legacy/x", null)).routeId()).isEqualTo("svc");
		assertThat(lookup(indexed, request(HttpMethod.GET, "/%6Frders/1", null)).routeId()).isEqualTo("orders");
		assertThat(lookup(indexed, request(HttpMethod.GET, "/unknown", null)).routeId()).isEqualTo("catch-all");
	}

	@Test
	void indexedLookupFindsNoRouteWhenLinearLookupFindsNone() {
		List<Route> routes = exampleRoutes(false);
		AtomicInteger getRoutesCalls = new AtomicInteger();
		RouteLocator routeLocator = countingRouteLocator(routes, getRoutesCalls);
		RoutePredicateHandlerMapping linear = linearMapping(routeLocator);
		IndexedRoutePredicateHandlerMapping indexed = refreshedIndexedMapping(routeLocator);

		assertThat(candidateIds(indexed, "/unknown")).containsExactly("header-only", "svc");

		for (RequestSpec request : requests()) {
			int callsBefore = getRoutesCalls.get();
			assertSameLookup(linear, indexed, request);
			assertThat(getRoutesCalls.get() - callsBefore).as("route locator calls for %s", request).isEqualTo(1);
		}

		assertThat(lookup(indexed, request(HttpMethod.GET, "/unknown", null)).routeId()).isNull();
		assertThat(lookup(indexed, request(HttpMethod.POST, "/billing/7", null)).routeId()).isNull();
		assertThat(lookup(indexed, request(HttpMethod.GET, "/", null)).routeId()).isNull();
		assertThat(lookup(indexed, request(HttpMethod.GET, "/ORDERS/1", null)).routeId()).isNull();
	}

	/**
	 * For generated route tables and requests, before and after a refresh that switches
	 * the route locator to another generated table, the indexed and linear lookups give
	 * the same route id, URI template variables and matched path attributes. The tables
	 * contain no route whose skipping drops a {@code Path} side effect (Requirement
	 * 11.2).
	 * <p>
	 * <b>Validates: Requirements 2.1, 2.3, 12.2, 12.6</b>
	 */
	@Test
	@DisplayName("Feature: route-index, Property 4: Lookup equivalence")
	void lookupEquivalence() {
		long seed = System.nanoTime();
		Random random = new Random(seed);
		Counters counters = new Counters();
		for (int iteration = 0; iteration < ITERATIONS; iteration++) {
			List<Route> before = RouteTableGenerators.sideEffectFreeRouteTable(random);
			List<Route> after = relabel(refreshedTable(random, iteration), "refreshed-");
			AtomicReference<List<Route>> current = new AtomicReference<>(before);
			RouteLocator routeLocator = () -> Flux.fromIterable(current.get());
			RoutePredicateHandlerMapping linear = linearMapping(routeLocator);
			IndexedRoutePredicateHandlerMapping indexed = refreshedIndexedMapping(routeLocator);
			String context = "seed=" + seed + ", iteration=" + iteration;

			Set<String> keysBefore = declaredKeys(before);
			assertSameLookups(random, linear, indexed, before, keysBefore, context + ", before refresh", counters);

			current.set(after);
			indexed.onApplicationEvent(new RefreshRoutesResultEvent(routeLocator));
			Set<String> keysAfter = new TreeSet<>(keysBefore);
			keysAfter.addAll(declaredKeys(after));
			assertSameLookups(random, linear, indexed, after, keysAfter, context + ", after refresh", counters);
		}
		// non-vacuity: the index skipped routes for some requests, and some requests
		// matched
		assertThat(counters.skipping)
			.as("seed=%d: lookups where the index skipped routes (of %d)", seed, counters.lookups)
			.isPositive();
		assertThat(counters.matched).as("seed=%d: lookups that matched a route (of %d)", seed, counters.lookups)
			.isPositive();
		assertThat(counters.lookups - counters.matched)
			.as("seed=%d: lookups that matched no route (of %d)", seed, counters.lookups)
			.isPositive();
	}

	/**
	 * Compares 10 to 20 generated requests, biased to the given keys, on the current
	 * table.
	 */
	private static void assertSameLookups(Random random, RoutePredicateHandlerMapping linear,
			IndexedRoutePredicateHandlerMapping indexed, List<Route> table, Set<String> knownKeys, String context,
			Counters counters) {
		String tableContext = context + ", table=" + describe(table);
		int requests = 10 + random.nextInt(11);
		for (int i = 0; i < requests; i++) {
			RequestSpec request = RouteTableGenerators.request(random, knownKeys);
			String description = tableContext + ", request=" + request;
			List<Route> candidates = candidates(indexed, request);
			// the index in use describes the current table
			assertThat(candidates).as(description + ": candidates are routes of the current table")
				.allMatch(candidate -> table.stream().anyMatch(route -> route == candidate));
			LookupResult result = assertSameLookup(linear, indexed, request, description);
			counters.lookups++;
			if (candidates.size() < table.size()) {
				counters.skipping++;
			}
			if (result.routeId() != null) {
				counters.matched++;
			}
		}
	}

	/**
	 * The table the route locator switches to on refresh: usually a generated table,
	 * occasionally a single route or no route.
	 */
	private static List<Route> refreshedTable(Random random, int iteration) {
		return switch (iteration % 25) {
			case 12 -> RouteTableGenerators.routeTable(random, 1, true);
			case 24 -> RouteTableGenerators.routeTable(random, 0, true);
			default -> RouteTableGenerators.sideEffectFreeRouteTable(random);
		};
	}

	/**
	 * Copies the routes with prefixed ids, so that a lookup served by a stale index
	 * selects a different route id than the linear lookup of the current table.
	 */
	private static List<Route> relabel(List<Route> routes, String prefix) {
		return routes.stream()
			.map(route -> Route.async()
				.id(prefix + route.getId())
				.uri(route.getUri())
				.order(route.getOrder())
				.asyncPredicate(route.getPredicate())
				.build())
			.toList();
	}

	private static Set<String> declaredKeys(List<Route> routes) {
		Set<String> keys = new TreeSet<>();
		routes.forEach(route -> keys.addAll(RouteIndex.requiredFirstPathSegments(route.getPredicate())));
		return keys;
	}

	private static String describe(List<Route> routes) {
		StringBuilder description = new StringBuilder("[");
		for (int i = 0; i < routes.size(); i++) {
			if (i > 0) {
				description.append(", ");
			}
			Route route = routes.get(i);
			description.append(route.getId())
				.append(new TreeSet<>(RouteIndex.requiredFirstPathSegments(route.getPredicate())))
				.append('=')
				.append(route.getPredicate());
		}
		return description.append(']').toString();
	}

	// ---------------------------------------------------------------- comparison

	/**
	 * Looks the request up with both mappings, each on a fresh exchange, and asserts the
	 * same route id, URI template variables and matched path attributes.
	 */
	private static void assertSameLookup(RoutePredicateHandlerMapping linear,
			IndexedRoutePredicateHandlerMapping indexed, RequestSpec request) {
		assertSameLookup(linear, indexed, request, "indexed lookup of " + request);
	}

	private static LookupResult assertSameLookup(RoutePredicateHandlerMapping linear,
			IndexedRoutePredicateHandlerMapping indexed, RequestSpec request, String description) {
		LookupResult expected = lookup(linear, request);
		LookupResult actual = lookup(indexed, request);
		assertThat(actual).as(description).isEqualTo(expected);
		return actual;
	}

	private static List<Route> candidates(IndexedRoutePredicateHandlerMapping indexed, RequestSpec request) {
		List<Route> candidates = indexed.getCandidateRoutes(request.exchange()).collectList().block();
		return Objects.requireNonNull(candidates);
	}

	private static LookupResult lookup(RoutePredicateHandlerMapping mapping, RequestSpec request) {
		MockServerWebExchange exchange = request.exchange();
		Route route = mapping.lookupRoute(exchange).block();
		return new LookupResult((route != null) ? route.getId() : null,
				exchange.getAttributes().get(URI_TEMPLATE_VARIABLES_ATTRIBUTE),
				exchange.getAttributes().get(GATEWAY_PREDICATE_MATCHED_PATH_ATTR),
				exchange.getAttributes().get(GATEWAY_PREDICATE_MATCHED_PATH_ROUTE_ID_ATTR));
	}

	private static List<String> candidateIds(IndexedRoutePredicateHandlerMapping indexed, String path) {
		ServerWebExchange exchange = request(HttpMethod.GET, path, null).exchange();
		List<Route> candidates = indexed.getCandidateRoutes(exchange).collectList().block();
		return Objects.requireNonNull(candidates).stream().map(Route::getId).toList();
	}

	private static List<RequestSpec> requests() {
		List<RequestSpec> requests = new ArrayList<>();
		for (HttpMethod method : METHODS) {
			for (String path : PATHS) {
				for (String headerValue : HEADER_VALUES) {
					requests.add(request(method, path, headerValue));
				}
			}
		}
		return requests;
	}

	private static RequestSpec request(HttpMethod method, String path, @Nullable String headerValue) {
		return new RequestSpec(method, path, headerValue);
	}

	// ---------------------------------------------------------------- mappings

	private static RoutePredicateHandlerMapping linearMapping(RouteLocator routeLocator) {
		return new RoutePredicateHandlerMapping(null, routeLocator, new GlobalCorsProperties(), new MockEnvironment());
	}

	/**
	 * Creates the indexed mapping and publishes a successful refresh to it. With a
	 * synchronous route source the index is built before this method returns.
	 */
	private static IndexedRoutePredicateHandlerMapping refreshedIndexedMapping(RouteLocator routeLocator) {
		IndexedRoutePredicateHandlerMapping indexed = new IndexedRoutePredicateHandlerMapping(null, routeLocator,
				new GlobalCorsProperties(), new MockEnvironment());
		indexed.onApplicationEvent(new RefreshRoutesResultEvent(routeLocator));
		return indexed;
	}

	private static RouteLocator countingRouteLocator(List<Route> routes, AtomicInteger calls) {
		return () -> {
			calls.incrementAndGet();
			return Flux.fromIterable(routes);
		};
	}

	// ---------------------------------------------------------------- routes

	/**
	 * The worked example of the design, with {@code Header} instead of {@code Host}
	 * routes. Classification: {@code orders-post} {orders}, {@code header-users} {users}
	 * (header first), {@code header-only} unconstrained, {@code users} {users},
	 * {@code billing-get} {billing} (method first), {@code svc} unconstrained (variable
	 * first segment), {@code orders} {orders, order-history} (multi-pattern),
	 * {@code catch-all} unconstrained.
	 */
	private static List<Route> exampleRoutes(boolean withCatchAll) {
		List<Route> routes = new ArrayList<>();
		routes.add(route("orders-post", path("/orders/{id}"), method(HttpMethod.POST)));
		routes.add(route("header-users", header("a.*"), path("/users/**")));
		routes.add(route("header-only", header("42")));
		routes.add(route("users", path("/users/**")));
		routes.add(route("billing-get", method(HttpMethod.GET), path("/billing/{id}")));
		routes.add(route("svc", path("/{service}/legacy/**")));
		routes.add(route("orders", path("/orders/**", "/order-history/**")));
		if (withCatchAll) {
			routes.add(route("catch-all", path("/**")));
		}
		return routes;
	}

	/**
	 * Composes the predicates as {@code RouteDefinitionRouteLocator} does.
	 */
	@SafeVarargs
	private static Route route(String id, AsyncPredicate<ServerWebExchange>... predicates) {
		AsyncPredicate<ServerWebExchange> predicate = AsyncPredicate.from(exchange -> true);
		for (AsyncPredicate<ServerWebExchange> next : predicates) {
			predicate = predicate.and(next);
		}
		return Route.async().id(id).uri("http://localhost").asyncPredicate(predicate).build();
	}

	private static AsyncPredicate<ServerWebExchange> path(String... patterns) {
		return PATH.applyAsync(new PathRoutePredicateFactory.Config().setPatterns(List.of(patterns)));
	}

	private static AsyncPredicate<ServerWebExchange> method(HttpMethod... methods) {
		MethodRoutePredicateFactory.Config config = new MethodRoutePredicateFactory.Config();
		config.setMethods(methods);
		return METHOD.applyAsync(config);
	}

	private static AsyncPredicate<ServerWebExchange> header(String regexp) {
		return HEADER.applyAsync(new HeaderRoutePredicateFactory.Config().setHeader(HEADER_NAME).setRegexp(regexp));
	}

	/**
	 * Observable result of one lookup.
	 *
	 * @param routeId the selected route id, or {@code null} if no route matched
	 * @param uriTemplateVariables the {@code URI_TEMPLATE_VARIABLES_ATTRIBUTE} value
	 * @param matchedPath the {@code GATEWAY_PREDICATE_MATCHED_PATH_ATTR} value
	 * @param matchedPathRouteId the {@code GATEWAY_PREDICATE_MATCHED_PATH_ROUTE_ID_ATTR}
	 * value
	 */
	private record LookupResult(@Nullable String routeId, @Nullable Object uriTemplateVariables,
			@Nullable Object matchedPath, @Nullable Object matchedPathRouteId) {

	}

	/**
	 * Lookup counts across a property run, for the non-vacuity checks.
	 */
	private static final class Counters {

		private int lookups;

		private int skipping;

		private int matched;

	}

}
