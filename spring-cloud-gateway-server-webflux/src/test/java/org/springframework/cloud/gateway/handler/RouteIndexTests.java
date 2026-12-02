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
import java.util.Collection;
import java.util.List;
import java.util.Random;
import java.util.Set;
import java.util.TreeSet;
import java.util.function.Predicate;

import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.reactivestreams.Publisher;
import reactor.core.publisher.Mono;

import org.springframework.boot.webflux.autoconfigure.WebFluxProperties;
import org.springframework.cloud.gateway.handler.AsyncPredicate.AndAsyncPredicate;
import org.springframework.cloud.gateway.handler.AsyncPredicate.DefaultAsyncPredicate;
import org.springframework.cloud.gateway.handler.AsyncPredicate.NegateAsyncPredicate;
import org.springframework.cloud.gateway.handler.AsyncPredicate.OrAsyncPredicate;
import org.springframework.cloud.gateway.handler.RouteTableGenerators.RequestSpec;
import org.springframework.cloud.gateway.handler.RouteTableGenerators.Tree;
import org.springframework.cloud.gateway.handler.predicate.FirstPathSegmentConstraint;
import org.springframework.cloud.gateway.handler.predicate.GatewayPredicate;
import org.springframework.cloud.gateway.handler.predicate.GatewayPredicate.AndGatewayPredicate;
import org.springframework.cloud.gateway.handler.predicate.GatewayPredicate.GatewayPredicateWrapper;
import org.springframework.cloud.gateway.handler.predicate.GatewayPredicate.NegateGatewayPredicate;
import org.springframework.cloud.gateway.handler.predicate.GatewayPredicate.OrGatewayPredicate;
import org.springframework.cloud.gateway.handler.predicate.HostRoutePredicateFactory;
import org.springframework.cloud.gateway.handler.predicate.MethodRoutePredicateFactory;
import org.springframework.cloud.gateway.handler.predicate.PathRoutePredicateFactory;
import org.springframework.cloud.gateway.route.Route;
import org.springframework.http.HttpMethod;
import org.springframework.web.server.ServerWebExchange;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.cloud.gateway.handler.RouteIndex.requiredFirstPathSegments;

/**
 * Tests for {@link RouteIndex}: classification of route predicates and candidate lists.
 *
 * @author Sandeep Kumar
 */
public class RouteIndexTests {

	private static final AsyncPredicate<ServerWebExchange> ASYNC_TRUE = AsyncPredicate.from(exchange -> true);

	private static final GatewayPredicate GATEWAY_TRUE = GatewayPredicate.wrapIfNeeded(exchange -> true);

	// Analysis: AsyncPredicate composition

	@Test
	public void asyncAndUsesFirstConstrainedOperand() {
		assertThat(requiredFirstPathSegments(new AndAsyncPredicate<>(asyncSpi("a"), asyncSpi("b"))))
			.containsExactly("a");
		assertThat(requiredFirstPathSegments(new AndAsyncPredicate<>(ASYNC_TRUE, asyncSpi("b")))).containsExactly("b");
		assertThat(requiredFirstPathSegments(new AndAsyncPredicate<>(asyncSpi("a"), ASYNC_TRUE))).containsExactly("a");
		assertThat(requiredFirstPathSegments(new AndAsyncPredicate<>(ASYNC_TRUE, ASYNC_TRUE))).isEmpty();
	}

	@Test
	public void asyncOrUnionsOnlyWhenBothOperandsConstrained() {
		assertThat(requiredFirstPathSegments(new OrAsyncPredicate<>(asyncSpi("a", "b"), asyncSpi("b", "c"))))
			.containsExactlyInAnyOrder("a", "b", "c");
		assertThat(requiredFirstPathSegments(new OrAsyncPredicate<>(asyncSpi("a"), ASYNC_TRUE))).isEmpty();
		assertThat(requiredFirstPathSegments(new OrAsyncPredicate<>(ASYNC_TRUE, asyncSpi("b")))).isEmpty();
		assertThat(requiredFirstPathSegments(new OrAsyncPredicate<>(ASYNC_TRUE, ASYNC_TRUE))).isEmpty();
	}

	@Test
	public void asyncNegateIsUnconstrained() {
		assertThat(requiredFirstPathSegments(new NegateAsyncPredicate<>(asyncSpi("a")))).isEmpty();
		assertThat(requiredFirstPathSegments(asyncSpi("a").negate())).isEmpty();
		assertThat(requiredFirstPathSegments(
				new AndAsyncPredicate<>(new NegateAsyncPredicate<>(asyncSpi("a")), asyncSpi("b"))))
			.containsExactly("b");
	}

	@Test
	public void defaultAsyncPredicateDescendsIntoDelegate() {
		assertThat(requiredFirstPathSegments(new DefaultAsyncPredicate<>(gatewaySpi("a")))).containsExactly("a");
		assertThat(requiredFirstPathSegments(new DefaultAsyncPredicate<ServerWebExchange>(exchange -> true))).isEmpty();
	}

	// Analysis: GatewayPredicate composition

	@Test
	public void gatewayAndUsesFirstConstrainedOperand() {
		assertThat(requiredFirstPathSegments(new AndGatewayPredicate(gatewaySpi("a"), gatewaySpi("b"))))
			.containsExactly("a");
		assertThat(requiredFirstPathSegments(new AndGatewayPredicate(GATEWAY_TRUE, gatewaySpi("b"))))
			.containsExactly("b");
		assertThat(requiredFirstPathSegments(new AndGatewayPredicate(gatewaySpi("a"), GATEWAY_TRUE)))
			.containsExactly("a");
		assertThat(requiredFirstPathSegments(new AndGatewayPredicate(GATEWAY_TRUE, GATEWAY_TRUE))).isEmpty();
	}

	@Test
	public void gatewayOrUnionsOnlyWhenBothOperandsConstrained() {
		assertThat(requiredFirstPathSegments(new OrGatewayPredicate(gatewaySpi("a", "b"), gatewaySpi("b", "c"))))
			.containsExactlyInAnyOrder("a", "b", "c");
		assertThat(requiredFirstPathSegments(new OrGatewayPredicate(gatewaySpi("a"), GATEWAY_TRUE))).isEmpty();
		assertThat(requiredFirstPathSegments(new OrGatewayPredicate(GATEWAY_TRUE, gatewaySpi("b")))).isEmpty();
		assertThat(requiredFirstPathSegments(new OrGatewayPredicate(GATEWAY_TRUE, GATEWAY_TRUE))).isEmpty();
	}

	@Test
	public void gatewayNegateIsUnconstrained() {
		assertThat(requiredFirstPathSegments(new NegateGatewayPredicate(gatewaySpi("a")))).isEmpty();
		assertThat(requiredFirstPathSegments(gatewaySpi("a").negate())).isEmpty();
		assertThat(requiredFirstPathSegments(
				new AndGatewayPredicate(new NegateGatewayPredicate(gatewaySpi("a")), gatewaySpi("b"))))
			.containsExactly("b");
	}

	@Test
	public void gatewayPredicateWrapperDescendsIntoDelegate() {
		assertThat(requiredFirstPathSegments(new GatewayPredicateWrapper(new SyncSpi(Set.of("a")))))
			.containsExactly("a");
		assertThat(requiredFirstPathSegments(new GatewayPredicateWrapper(exchange -> true))).isEmpty();
	}

	// Analysis: composition shapes produced by route builders

	@Test
	public void yamlShapeAndOfTrueAndPathIsConstrained() {
		AsyncPredicate<ServerWebExchange> pathFirst = ASYNC_TRUE.and(path("/orders/{id}")).and(method(HttpMethod.POST));
		AsyncPredicate<ServerWebExchange> pathLast = ASYNC_TRUE.and(method(HttpMethod.POST)).and(path("/orders/{id}"));

		assertThat(pathFirst).isInstanceOf(AndAsyncPredicate.class);
		assertThat(((AndAsyncPredicate<ServerWebExchange>) pathFirst).getLeft()).isInstanceOf(AndAsyncPredicate.class);
		assertThat(requiredFirstPathSegments(pathFirst)).containsExactly("orders");
		assertThat(requiredFirstPathSegments(pathLast)).containsExactly("orders");
		assertThat(requiredFirstPathSegments(ASYNC_TRUE.and(method(HttpMethod.POST)))).isEmpty();
	}

	@Test
	public void gh4338ShapeDefaultAsyncPredicateWrappingAndGatewayPredicateIsConstrained() {
		Predicate<ServerWebExchange> path = pathFactory()
			.apply(new PathRoutePredicateFactory.Config().setPatterns(List.of("/orders/{id}")));
		Predicate<ServerWebExchange> method = methodFactory(HttpMethod.POST);
		AsyncPredicate<ServerWebExchange> predicate = AsyncPredicate.from(GATEWAY_TRUE.and(path).and(method));

		assertThat(predicate).isInstanceOf(DefaultAsyncPredicate.class);
		assertThat(((DefaultAsyncPredicate<ServerWebExchange>) predicate).getDelegate())
			.isInstanceOf(AndGatewayPredicate.class);
		assertThat(requiredFirstPathSegments(predicate)).containsExactly("orders");
	}

	// Analysis: SPI, unknown predicates, real Path predicates

	@Test
	public void customSyncPredicateImplementingSpiIsConstrained() {
		assertThat(requiredFirstPathSegments(gatewaySpi("a", "b"))).containsExactlyInAnyOrder("a", "b");
		assertThat(requiredFirstPathSegments(AsyncPredicate.from(gatewaySpi("a")))).containsExactly("a");
		// a plain Predicate is wrapped in
		// DefaultAsyncPredicate(GatewayPredicateWrapper(...))
		assertThat(requiredFirstPathSegments(AsyncPredicate.from(new SyncSpi(Set.of("a"))))).containsExactly("a");
	}

	@Test
	public void customAsyncPredicateImplementingSpiIsConstrained() {
		assertThat(requiredFirstPathSegments(asyncSpi("a", "b"))).containsExactlyInAnyOrder("a", "b");
		assertThat(requiredFirstPathSegments(ASYNC_TRUE.and(asyncSpi("a")))).containsExactly("a");
	}

	@Test
	public void spiWithEmptySetIsUnconstrained() {
		assertThat(requiredFirstPathSegments(asyncSpi())).isEmpty();
		assertThat(requiredFirstPathSegments(gatewaySpi())).isEmpty();
	}

	@Test
	public void unknownPredicateIsUnconstrained() {
		AsyncPredicate<ServerWebExchange> lambda = exchange -> Mono.just(true);
		Predicate<ServerWebExchange> host = new HostRoutePredicateFactory()
			.apply(new HostRoutePredicateFactory.Config().setPatterns(List.of("{t}.example.com")));

		assertThat(requiredFirstPathSegments(lambda)).isEmpty();
		assertThat(requiredFirstPathSegments(host)).isEmpty();
		assertThat(requiredFirstPathSegments(AsyncPredicate.from(host))).isEmpty();
		assertThat(requiredFirstPathSegments(new Object())).isEmpty();
		assertThat(requiredFirstPathSegments(null)).isEmpty();
	}

	@Test
	public void realPathPredicates() {
		assertThat(requiredFirstPathSegments(path("/orders/**", "/order-history/**")))
			.containsExactlyInAnyOrder("orders", "order-history");
		assertThat(requiredFirstPathSegments(path("/users/**"))).containsExactly("users");
		assertThat(requiredFirstPathSegments(path("/{service}/legacy/**"))).isEmpty();
		assertThat(requiredFirstPathSegments(path("/orders/**", "/{service}/**"))).isEmpty();
		assertThat(requiredFirstPathSegments(path("/orders/**").or(path("/users/**"))))
			.containsExactlyInAnyOrder("orders", "users");
	}

	// Property 2: composition analysis soundness

	@Test
	@DisplayName("Feature: route-index, Property 2: Composition analysis soundness")
	public void compositionAnalysisSoundness() {
		long seed = System.nanoTime();
		Random random = new Random(seed);
		// constrained trees that matched at least one request, per form
		int constrainedAsyncMatches = 0;
		int constrainedGatewayMatches = 0;
		for (int iteration = 0; iteration < 200; iteration++) {
			Tree<AsyncPredicate<ServerWebExchange>> tree = RouteTableGenerators.tree(random,
					1 + random.nextInt(RouteTableGenerators.MAX_DEPTH));
			AsyncPredicate<ServerWebExchange> async = tree.predicate();
			if (checkSoundness(random, async, exchange -> Boolean.TRUE.equals(Mono.from(async.apply(exchange)).block()),
					"seed=" + seed + ", iteration=" + iteration + ", async tree=" + async)) {
				constrainedAsyncMatches++;
			}

			Tree<GatewayPredicate> gatewayTree = RouteTableGenerators.gatewayTree(random,
					1 + random.nextInt(RouteTableGenerators.MAX_DEPTH));
			GatewayPredicate gateway = gatewayTree.predicate();
			if (checkSoundness(random, gateway, gateway,
					"seed=" + seed + ", iteration=" + iteration + ", gateway tree=" + gateway)) {
				constrainedGatewayMatches++;
			}
		}
		// guard against generators that never produce a constrained tree that matches
		assertThat(constrainedAsyncMatches).as("seed=" + seed + ": constrained async trees that matched").isPositive();
		assertThat(constrainedGatewayMatches).as("seed=" + seed + ": constrained gateway trees that matched")
			.isPositive();
	}

	/**
	 * Evaluates the tree on several generated requests, each on a fresh exchange, and
	 * asserts that every matching request has its key in the analyzer's set or that the
	 * set is empty.
	 * @return whether the tree is constrained and matched at least one request
	 */
	private static boolean checkSoundness(Random random, Object tree, Predicate<ServerWebExchange> evaluate,
			String context) {
		Set<String> analyzed = requiredFirstPathSegments(tree);
		boolean constrainedMatch = false;
		for (int i = 0; i < 8; i++) {
			// bias toward the declared keys, but also draw other known keys
			Collection<String> keys = (analyzed.isEmpty() || i % 2 == 1) ? RouteTableGenerators.KNOWN_KEYS : analyzed;
			RequestSpec request = RouteTableGenerators.request(random, keys);
			if (!evaluate.test(request.exchange())) {
				continue;
			}
			// key from the raw path, independent of predicate side effects
			String key = request.requestKey();
			if (!analyzed.isEmpty()) {
				assertThat(analyzed).as(context + ", analyzed=" + analyzed + ", request=" + request + ", key=" + key)
					.contains(key);
				constrainedMatch = true;
			}
		}
		return constrainedMatch;
	}

	// Candidate lists

	@Test
	public void workedExampleCandidateLists() {
		RouteIndex index = RouteIndex.of(workedExampleRoutes());

		assertThat(ids(index.getCandidates("orders"))).containsExactly("orders-post", "tenant", "svc", "orders");
		assertThat(ids(index.getCandidates("order-history"))).containsExactly("tenant", "svc", "orders");
		assertThat(ids(index.getCandidates("users"))).containsExactly("tenant", "users", "svc");
		assertThat(ids(index.getCandidates("other"))).containsExactly("tenant", "svc");
		assertThat(ids(index.getCandidates(""))).containsExactly("tenant", "svc");
	}

	@Test
	public void workedExampleStatistics() {
		RouteIndex index = RouteIndex.of(workedExampleRoutes());

		assertThat(index.getRouteCount()).isEqualTo(5);
		assertThat(index.getConstrainedRouteCount()).isEqualTo(3);
		assertThat(index.getKeyCount()).isEqualTo(3);
		assertThat(index.getMaxCandidateCount()).isEqualTo(4);
	}

	@Test
	public void routeUnderSeveralKeysAppearsOncePerList() {
		Route multi = route("multi", asyncSpi("a", "b", "c"));
		Route a = route("a", asyncSpi("a"));
		Route any = route("any", ASYNC_TRUE);
		RouteIndex index = RouteIndex.of(List.of(a, multi, any));

		for (String key : List.of("a", "b", "c", "other")) {
			assertThat(index.getCandidates(key)).doesNotHaveDuplicates();
		}
		assertThat(ids(index.getCandidates("a"))).containsExactly("a", "multi", "any");
		assertThat(ids(index.getCandidates("b"))).containsExactly("multi", "any");
		assertThat(ids(index.getCandidates("c"))).containsExactly("multi", "any");
		assertThat(ids(index.getCandidates("other"))).containsExactly("any");
		assertThat(index.getKeyCount()).isEqualTo(3);
		assertThat(index.getConstrainedRouteCount()).isEqualTo(2);
		assertThat(index.getMaxCandidateCount()).isEqualTo(3);
	}

	@Test
	public void emptyRouteList() {
		RouteIndex index = RouteIndex.of(List.of());

		assertThat(index.getCandidates("orders")).isEmpty();
		assertThat(index.getCandidates("")).isEmpty();
		assertThat(index.getRouteCount()).isZero();
		assertThat(index.getConstrainedRouteCount()).isZero();
		assertThat(index.getKeyCount()).isZero();
		assertThat(index.getMaxCandidateCount()).isZero();
	}

	@Test
	public void onlyUnconstrainedRoutes() {
		RouteIndex index = RouteIndex.of(List.of(route("x", ASYNC_TRUE), route("y", ASYNC_TRUE)));

		assertThat(ids(index.getCandidates("anything"))).containsExactly("x", "y");
		assertThat(index.getKeyCount()).isZero();
		assertThat(index.getConstrainedRouteCount()).isZero();
		assertThat(index.getMaxCandidateCount()).isEqualTo(2);
	}

	@Test
	public void candidateListsAreImmutable() {
		RouteIndex index = RouteIndex.of(workedExampleRoutes());
		Route extra = route("extra", ASYNC_TRUE);

		assertThatThrownBy(() -> index.getCandidates("orders").add(extra))
			.isInstanceOf(UnsupportedOperationException.class);
		assertThatThrownBy(() -> index.getCandidates("other").add(extra))
			.isInstanceOf(UnsupportedOperationException.class);
	}

	// Property 3: candidate list correctness

	@Test
	@DisplayName("Feature: route-index, Property 3: Candidate list correctness")
	public void candidateListCorrectness() {
		long seed = System.nanoTime();
		Random random = new Random(seed);
		int declaredKeysChecked = 0;
		for (int iteration = 0; iteration < 200; iteration++) {
			List<Route> routes = (iteration % 20 == 0) ? RouteTableGenerators.routeTable(random, 0, false)
					: RouteTableGenerators.routeTable(random);
			// expected lists computed independently from the analyzer, per route
			List<Set<String>> keysPerRoute = routes.stream()
				.map(route -> requiredFirstPathSegments(route.getPredicate()))
				.toList();
			Set<String> declared = new TreeSet<>();
			keysPerRoute.forEach(declared::addAll);
			List<String> unconstrained = expectedCandidates(routes, keysPerRoute, null);
			String context = "seed=" + seed + ", iteration=" + iteration + ", routes=" + describe(routes, keysPerRoute);

			RouteIndex index = RouteIndex.of(routes);

			int maxCandidates = unconstrained.size();
			for (String key : declared) {
				List<String> expected = expectedCandidates(routes, keysPerRoute, key);
				List<Route> actual = index.getCandidates(key);
				assertThat(actual).as(context + ", key=" + key).doesNotHaveDuplicates();
				assertThat(ids(actual)).as(context + ", key=" + key).isEqualTo(expected);
				maxCandidates = Math.max(maxCandidates, expected.size());
				declaredKeysChecked++;
			}
			List<String> undeclared = new ArrayList<>();
			undeclared.add("");
			undeclared.addAll(RouteTableGenerators.UNKNOWN_KEYS);
			RouteTableGenerators.KNOWN_KEYS.stream().filter(key -> !declared.contains(key)).forEach(undeclared::add);
			for (String key : undeclared) {
				assertThat(ids(index.getCandidates(key))).as(context + ", undeclared key=" + key)
					.isEqualTo(unconstrained);
			}

			long constrainedCount = keysPerRoute.stream().filter(keys -> !keys.isEmpty()).count();
			assertThat(index.getRouteCount()).as(context + ": route count").isEqualTo(routes.size());
			assertThat(index.getConstrainedRouteCount()).as(context + ": constrained route count")
				.isEqualTo(constrainedCount);
			assertThat(index.getKeyCount()).as(context + ": key count").isEqualTo(declared.size());
			assertThat(index.getMaxCandidateCount()).as(context + ": max candidate count").isEqualTo(maxCandidates);
		}
		// guard against generators that never produce a constrained route
		assertThat(declaredKeysChecked).as("seed=" + seed + ": declared keys checked").isPositive();
	}

	/**
	 * Ids of the routes, in order, that are unconstrained or declare the given key.
	 * @param key the key, or {@code null} for the unconstrained routes only
	 */
	private static List<String> expectedCandidates(List<Route> routes, List<Set<String>> keysPerRoute,
			@Nullable String key) {
		List<String> expected = new ArrayList<>();
		for (int i = 0; i < routes.size(); i++) {
			Set<String> keys = keysPerRoute.get(i);
			if (keys.isEmpty() || (key != null && keys.contains(key))) {
				expected.add(routes.get(i).getId());
			}
		}
		return expected;
	}

	private static String describe(List<Route> routes, List<Set<String>> keysPerRoute) {
		StringBuilder description = new StringBuilder("[");
		for (int i = 0; i < routes.size(); i++) {
			if (i > 0) {
				description.append(", ");
			}
			description.append(routes.get(i).getId()).append('=').append(new TreeSet<>(keysPerRoute.get(i)));
		}
		return description.append(']').toString();
	}

	// Helpers

	/**
	 * Routes of the design "Worked example", in the shape built by
	 * RouteDefinitionRouteLocator: And(...And(true, P1)..., Pn).
	 */
	private static List<Route> workedExampleRoutes() {
		AsyncPredicate<ServerWebExchange> host = new HostRoutePredicateFactory()
			.applyAsync(new HostRoutePredicateFactory.Config().setPatterns(List.of("{t}.example.com")));
		return List.of(route("orders-post", ASYNC_TRUE.and(path("/orders/{id}")).and(method(HttpMethod.POST))),
				route("tenant", ASYNC_TRUE.and(host)), route("users", ASYNC_TRUE.and(path("/users/**"))),
				route("svc", ASYNC_TRUE.and(path("/{service}/legacy/**"))),
				route("orders", ASYNC_TRUE.and(path("/orders/**", "/order-history/**"))));
	}

	private static Route route(String id, AsyncPredicate<ServerWebExchange> predicate) {
		return Route.async().id(id).uri("http://localhost").asyncPredicate(predicate).build();
	}

	private static List<String> ids(List<Route> routes) {
		return routes.stream().map(Route::getId).toList();
	}

	private static PathRoutePredicateFactory pathFactory() {
		return new PathRoutePredicateFactory(new WebFluxProperties());
	}

	private static AsyncPredicate<ServerWebExchange> path(String... patterns) {
		return pathFactory().applyAsync(new PathRoutePredicateFactory.Config().setPatterns(Arrays.asList(patterns)));
	}

	private static Predicate<ServerWebExchange> methodFactory(HttpMethod... methods) {
		MethodRoutePredicateFactory.Config config = new MethodRoutePredicateFactory.Config();
		config.setMethods(methods);
		return new MethodRoutePredicateFactory().apply(config);
	}

	private static AsyncPredicate<ServerWebExchange> method(HttpMethod... methods) {
		return AsyncPredicate.from(methodFactory(methods));
	}

	private static AsyncPredicate<ServerWebExchange> asyncSpi(String... segments) {
		return new AsyncSpi(Set.of(segments));
	}

	private static GatewayPredicate gatewaySpi(String... segments) {
		return new GatewaySpi(Set.of(segments));
	}

	/**
	 * Plain synchronous predicate implementing the SPI.
	 */
	private record SyncSpi(Set<String> segments) implements Predicate<ServerWebExchange>, FirstPathSegmentConstraint {

		@Override
		public boolean test(ServerWebExchange exchange) {
			return true;
		}

		@Override
		public Set<String> getRequiredFirstPathSegments() {
			return this.segments;
		}

	}

	/**
	 * {@link GatewayPredicate} implementing the SPI.
	 */
	private record GatewaySpi(Set<String> segments) implements GatewayPredicate, FirstPathSegmentConstraint {

		@Override
		public boolean test(ServerWebExchange exchange) {
			return true;
		}

		@Override
		public Set<String> getRequiredFirstPathSegments() {
			return this.segments;
		}

	}

	/**
	 * {@link AsyncPredicate} implementing the SPI.
	 */
	private record AsyncSpi(
			Set<String> segments) implements AsyncPredicate<ServerWebExchange>, FirstPathSegmentConstraint {

		@Override
		public Publisher<Boolean> apply(ServerWebExchange exchange) {
			return Mono.just(true);
		}

		@Override
		public Set<String> getRequiredFirstPathSegments() {
			return this.segments;
		}

	}

}
