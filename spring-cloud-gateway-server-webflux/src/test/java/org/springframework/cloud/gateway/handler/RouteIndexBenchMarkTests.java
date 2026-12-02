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
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import org.jspecify.annotations.Nullable;
import org.openjdk.jmh.annotations.Benchmark;
import org.openjdk.jmh.annotations.BenchmarkMode;
import org.openjdk.jmh.annotations.Fork;
import org.openjdk.jmh.annotations.Measurement;
import org.openjdk.jmh.annotations.Mode;
import org.openjdk.jmh.annotations.OutputTimeUnit;
import org.openjdk.jmh.annotations.Param;
import org.openjdk.jmh.annotations.Scope;
import org.openjdk.jmh.annotations.Setup;
import org.openjdk.jmh.annotations.State;
import org.openjdk.jmh.annotations.Warmup;
import reactor.core.publisher.Flux;

import org.springframework.boot.logging.LogLevel;
import org.springframework.boot.logging.LoggingSystem;
import org.springframework.boot.webflux.autoconfigure.WebFluxProperties;
import org.springframework.cloud.gateway.config.GlobalCorsProperties;
import org.springframework.cloud.gateway.event.RefreshRoutesResultEvent;
import org.springframework.cloud.gateway.handler.predicate.PathRoutePredicateFactory;
import org.springframework.cloud.gateway.route.Route;
import org.springframework.cloud.gateway.route.RouteLocator;
import org.springframework.http.HttpMethod;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.mock.http.server.reactive.MockServerHttpRequest;
import org.springframework.mock.web.server.MockServerWebExchange;
import org.springframework.web.server.ServerWebExchange;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.cloud.gateway.support.ServerWebExchangeUtils.GATEWAY_ROUTE_ATTR;

/**
 * JMH benchmark comparing the route lookup of {@link RoutePredicateHandlerMapping}
 * (linear) and {@link IndexedRoutePredicateHandlerMapping} (indexed) through
 * {@code getHandler(exchange).block()}.
 * <p>
 * Route table for {@code routeCount} = N and {@code keyCount} = K: constrained route
 * {@code i} (0 to N - 1) has the predicate {@code Path=/k<i % K>/r<i>/**}, so keys are
 * assigned round-robin. {@code unconstrainedCount} routes with
 * {@code Path=/{segment}/unconstrained-<j>/**} (no literal first segment, never matching
 * the benchmark requests) are spread evenly between the constrained routes. Predicates
 * are created with {@link PathRoutePredicateFactory} and composed as
 * {@code RouteDefinitionRouteLocator} composes a YAML route definition.
 * <p>
 * The request targets constrained route 0 ({@code first}), N / 2 ({@code middle}), N - 1
 * ({@code last}), or no route ({@code none}: {@code /k0/none/x}, an existing key without
 * a matching route). A key count of {@value #PER_ROUTE} uses one key per route; a key
 * count greater than the route count is reduced to the route count.
 * <p>
 * The benchmark is not run by the test suite (it has no JUnit tests). Run it through
 * {@link #main(String[])} with the test class path and JMH options, for example
 * {@code -f 1 -wi 1 -i 3 -p routeCount=1000}.
 *
 * @author Sandeep Kumar
 */
@State(Scope.Benchmark)
@Fork(1)
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.MICROSECONDS)
@Warmup(iterations = 2, time = 1)
@Measurement(iterations = 5, time = 1)
public class RouteIndexBenchMarkTests {

	/**
	 * Key count value for one key per route.
	 */
	public static final String PER_ROUTE = "perRoute";

	private static final String HOST = "http://localhost";

	private static final String UNINDEXED_KEY_PATH = "/unindexed-key/x";

	@Param({ "100", "1000", "5000" })
	public int routeCount;

	@Param({ "1", "10", "100", PER_ROUTE })
	public String keyCount;

	@Param({ "0", "10" })
	public int unconstrainedCount;

	@Param({ "FIRST", "MIDDLE", "LAST", "NONE" })
	public MatchPosition matchPosition;

	private RoutePredicateHandlerMapping linear;

	private IndexedRoutePredicateHandlerMapping indexed;

	private URI requestUri;

	@Setup
	public void setup() {
		// The handler mappings log every lookup at DEBUG level
		LoggingSystem.get(getClass().getClassLoader()).setLogLevel(LoggingSystem.ROOT_LOGGER_NAME, LogLevel.INFO);

		int keys = effectiveKeyCount();
		PathRoutePredicateFactory factory = new PathRoutePredicateFactory(new WebFluxProperties());
		List<Route> routes = new ArrayList<>(this.routeCount + this.unconstrainedCount);
		Map<String, Integer> bucketSizes = new HashMap<>();
		int nextUnconstrained = 0;
		for (int i = 0; i < this.routeCount; i++) {
			while (nextUnconstrained < this.unconstrainedCount && unconstrainedPosition(nextUnconstrained) <= i) {
				routes.add(route("unconstrained-" + nextUnconstrained, factory,
						"/{segment}/unconstrained-" + nextUnconstrained + "/**"));
				nextUnconstrained++;
			}
			String key = "k" + (i % keys);
			routes.add(route("route-" + i, factory, "/" + key + "/r" + i + "/**"));
			bucketSizes.merge(key, 1, Integer::sum);
		}

		String expectedRouteId;
		String requestKey;
		if (this.matchPosition == MatchPosition.NONE) {
			requestKey = "k0";
			this.requestUri = URI.create(HOST + "/k0/none/x");
			expectedRouteId = null;
		}
		else {
			int position = this.matchPosition.of(this.routeCount);
			requestKey = "k" + (position % keys);
			this.requestUri = URI.create(HOST + "/" + requestKey + "/r" + position + "/x");
			expectedRouteId = "route-" + position;
		}

		RouteLocator routeLocator = () -> Flux.fromIterable(routes);
		FilteringWebHandler webHandler = new FilteringWebHandler(List.of(), false);
		GlobalCorsProperties cors = new GlobalCorsProperties();
		MockEnvironment environment = new MockEnvironment();
		this.linear = new RoutePredicateHandlerMapping(webHandler, routeLocator, cors, environment);
		this.indexed = new IndexedRoutePredicateHandlerMapping(webHandler, routeLocator, cors, environment);
		// Synchronous route locator: the index is built before the event delivery returns
		this.indexed.onApplicationEvent(new RefreshRoutesResultEvent(routeLocator));

		// Without an index, the candidates would be all routes
		assertThat(candidateCount(UNINDEXED_KEY_PATH)).as("index built").isEqualTo(this.unconstrainedCount);
		assertThat(candidateCount(this.requestUri.getRawPath())).as("candidates for %s", this.requestUri)
			.isEqualTo(bucketSizes.get(requestKey) + this.unconstrainedCount);
		assertThat(selectedRouteId(this.linear)).as("linear route for %s", this.requestUri).isEqualTo(expectedRouteId);
		assertThat(selectedRouteId(this.indexed)).as("indexed route for %s", this.requestUri)
			.isEqualTo(expectedRouteId);
	}

	@Benchmark
	public Object linear() {
		return this.linear.getHandler(exchange()).block();
	}

	@Benchmark
	public Object indexed() {
		return this.indexed.getHandler(exchange()).block();
	}

	private int effectiveKeyCount() {
		int keys = PER_ROUTE.equals(this.keyCount) ? this.routeCount : Integer.parseInt(this.keyCount);
		if (keys < 1) {
			throw new IllegalArgumentException("keyCount must be positive or " + PER_ROUTE + ": " + this.keyCount);
		}
		return Math.min(keys, this.routeCount);
	}

	/**
	 * Returns the constrained route index before which unconstrained route {@code j} is
	 * inserted, so that the unconstrained routes are spread evenly.
	 */
	private int unconstrainedPosition(int j) {
		return (int) ((2L * j + 1) * this.routeCount / (2L * this.unconstrainedCount));
	}

	private long candidateCount(String rawPath) {
		Long count = this.indexed.getCandidateRoutes(exchange(URI.create(HOST + rawPath))).count().block();
		return (count != null) ? count : 0;
	}

	private @Nullable String selectedRouteId(RoutePredicateHandlerMapping mapping) {
		ServerWebExchange exchange = exchange();
		mapping.getHandler(exchange).block();
		Route route = exchange.getAttribute(GATEWAY_ROUTE_ATTR);
		return (route != null) ? route.getId() : null;
	}

	/**
	 * Creates a fresh exchange: route predicates store attributes in the exchange.
	 */
	private ServerWebExchange exchange() {
		return exchange(this.requestUri);
	}

	private static ServerWebExchange exchange(URI uri) {
		return MockServerWebExchange.from(MockServerHttpRequest.method(HttpMethod.GET, uri).build());
	}

	private static Route route(String id, PathRoutePredicateFactory factory, String pattern) {
		AsyncPredicate<ServerWebExchange> path = factory
			.applyAsync(new PathRoutePredicateFactory.Config().setPatterns(List.of(pattern)));
		return Route.async().id(id).uri(HOST).asyncPredicate(AsyncPredicate.from(exchange -> true).and(path)).build();
	}

	public static void main(String[] args) throws Exception {
		org.openjdk.jmh.Main.main(args);
	}

	/**
	 * Position of the route matched by the benchmark request among the constrained
	 * routes.
	 */
	public enum MatchPosition {

		/**
		 * The first constrained route.
		 */
		FIRST,

		/**
		 * The constrained route in the middle of the route table.
		 */
		MIDDLE,

		/**
		 * The last constrained route.
		 */
		LAST,

		/**
		 * No route matches the request.
		 */
		NONE;

		int of(int routeCount) {
			return switch (this) {
				case FIRST -> 0;
				case MIDDLE -> routeCount / 2;
				case LAST -> routeCount - 1;
				case NONE -> -1;
			};
		}

	}

}
