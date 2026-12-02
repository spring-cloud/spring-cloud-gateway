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
import java.util.HashSet;
import java.util.List;
import java.util.Random;
import java.util.Set;

import org.junit.jupiter.api.Test;
import reactor.core.publisher.Mono;

import org.springframework.cloud.gateway.handler.RouteTableGenerators.RequestSpec;
import org.springframework.cloud.gateway.handler.RouteTableGenerators.Tree;
import org.springframework.cloud.gateway.handler.predicate.FirstPathSegmentConstraint;
import org.springframework.cloud.gateway.handler.predicate.GatewayPredicate;
import org.springframework.cloud.gateway.handler.predicate.PathRoutePredicateFactory;
import org.springframework.cloud.gateway.route.Route;
import org.springframework.http.HttpMethod;
import org.springframework.mock.web.server.MockServerWebExchange;
import org.springframework.web.server.ServerWebExchange;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.cloud.gateway.support.ServerWebExchangeUtils.GATEWAY_PREDICATE_MATCHED_PATH_ATTR;
import static org.springframework.cloud.gateway.support.ServerWebExchangeUtils.GATEWAY_PREDICATE_MATCHED_PATH_ROUTE_ID_ATTR;
import static org.springframework.cloud.gateway.support.ServerWebExchangeUtils.URI_TEMPLATE_VARIABLES_ATTRIBUTE;

/**
 * Sanity checks for {@link RouteTableGenerators}.
 *
 * @author Sandeep Kumar
 */
class RouteTableGeneratorsTests {

	@Test
	void sameSeedProducesSameOutput() {
		for (long seed = 0; seed < 20; seed++) {
			assertThat(sample(new Random(seed))).as("seed %d", seed).isEqualTo(sample(new Random(seed)));
		}
	}

	@Test
	void outputVariesAcrossSeeds() {
		Set<String> samples = new HashSet<>();
		for (long seed = 0; seed < 20; seed++) {
			samples.add(sample(new Random(seed)));
		}
		assertThat(samples).hasSize(20);
	}

	@Test
	void tablesContainConstrainedAndUnconstrainedRoutes() {
		for (long seed = 0; seed < 200; seed++) {
			Random random = new Random(seed);
			List<Route> routes = (seed % 2 == 0) ? RouteTableGenerators.routeTable(random)
					: RouteTableGenerators.sideEffectFreeRouteTable(random);
			assertThat(routes).as("seed %d", seed).isNotEmpty();
			assertThat(routes.stream().map(Route::getId).distinct().count()).as("seed %d", seed)
				.isEqualTo(routes.size());
			if (routes.size() >= 2) {
				assertThat(routes).as("seed %d: constrained route", seed)
					.anyMatch(route -> !RouteIndex.requiredFirstPathSegments(route.getPredicate()).isEmpty());
				assertThat(routes).as("seed %d: unconstrained route", seed)
					.anyMatch(route -> RouteIndex.requiredFirstPathSegments(route.getPredicate()).isEmpty());
			}
		}
	}

	@Test
	void modelKeysMatchAnalyzer() {
		long seed = 42;
		Random random = new Random(seed);
		for (int i = 0; i < 500; i++) {
			Tree<AsyncPredicate<ServerWebExchange>> tree = RouteTableGenerators.tree(random, 3);
			assertThat(RouteIndex.requiredFirstPathSegments(tree.predicate()))
				.as("seed %d, iteration %d: %s", seed, i, tree.predicate())
				.isEqualTo(tree.expectedKeys());
			Tree<GatewayPredicate> gatewayTree = RouteTableGenerators.gatewayTree(random, 3);
			assertThat(RouteIndex.requiredFirstPathSegments(gatewayTree.predicate()))
				.as("seed %d, iteration %d: %s", seed, i, gatewayTree.predicate())
				.isEqualTo(gatewayTree.expectedKeys());
		}
	}

	@Test
	void treesCoverAllCompositionShapes() {
		Set<String> shapes = new HashSet<>();
		Random random = new Random(7);
		for (int i = 0; i < 500; i++) {
			collectShapes(RouteTableGenerators.predicateTree(random, 3), shapes);
		}
		for (Route route : RouteTableGenerators.routeTable(new Random(7), 200, false)) {
			collectShapes(route.getPredicate(), shapes);
		}
		assertThat(shapes).contains("AndAsyncPredicate", "OrAsyncPredicate", "NegateAsyncPredicate",
				"DefaultAsyncPredicate", "AndGatewayPredicate", "OrGatewayPredicate", "NegateGatewayPredicate",
				"GatewayPredicateWrapper", "gh-4338", "yaml", "path-constrained", "path-unconstrained", "spi-sync",
				"spi-gateway", "spi-async");
	}

	@Test
	void requestsCoverAllPathForms() {
		Random random = new Random(3);
		List<RequestSpec> requests = new ArrayList<>();
		for (int i = 0; i < 1000; i++) {
			requests.add(RouteTableGenerators.request(random));
		}
		assertThat(requests).anyMatch(r -> r.path().equals("/"))
			.anyMatch(r -> r.path().startsWith("//"))
			.anyMatch(r -> r.path().contains(";v=1"))
			.anyMatch(r -> r.path().contains("%2F"))
			.anyMatch(r -> r.path().contains("%20"))
			.anyMatch(r -> RouteTableGenerators.KNOWN_KEYS.contains(r.requestKey())
					&& !r.path().startsWith("/" + r.requestKey()) && r.path().contains("%"))
			.anyMatch(r -> RouteTableGenerators.KNOWN_KEYS.contains(r.requestKey()))
			.anyMatch(r -> RouteTableGenerators.UNKNOWN_KEYS.contains(r.requestKey()))
			.anyMatch(r -> r.headerValue() == null)
			.anyMatch(r -> r.headerValue() != null);
		assertThat(requests.stream().map(RequestSpec::method).distinct().count()).isGreaterThanOrEqualTo(3);
	}

	@Test
	void requestKeyIsDecodedFirstSegment() {
		assertThat(RouteTableGenerators.requestKey("/")).isEmpty();
		assertThat(RouteTableGenerators.requestKey("")).isEmpty();
		assertThat(RouteTableGenerators.requestKey("/api/x")).isEqualTo("api");
		assertThat(RouteTableGenerators.requestKey("/%61pi/x")).isEqualTo("api");
		assertThat(RouteTableGenerators.requestKey("/api;v=1/x")).isEqualTo("api");
		assertThat(RouteTableGenerators.requestKey("//api/x")).isEqualTo("api");
		assertThat(RouteTableGenerators.requestKey("/api%2Fother/x")).isEqualTo("api/other");
		RequestSpec request = new RequestSpec(HttpMethod.GET, "/%61pi/x", null);
		assertThat(RouteTableGenerators.requestKey(request.exchange())).isEqualTo("api");
	}

	@Test
	void exchangeIsFreshPerCall() {
		RequestSpec request = RouteTableGenerators.request(new Random(1));
		MockServerWebExchange first = request.exchange();
		first.getAttributes().put("marker", true);
		MockServerWebExchange second = request.exchange();
		assertThat(second).isNotSameAs(first);
		assertThat(second.getAttributes()).doesNotContainKey("marker");
		assertThat(second.getRequest().getURI().getRawPath()).isEqualTo(request.path());
	}

	@Test
	void sideEffectFreeTablesLeavePathAttributesUntouchedOnSkippedRoutes() {
		for (long seed = 0; seed < 100; seed++) {
			Random random = new Random(seed);
			List<Route> routes = RouteTableGenerators.sideEffectFreeRouteTable(random);
			for (int i = 0; i < 20; i++) {
				RequestSpec request = RouteTableGenerators.request(random);
				for (Route route : routes) {
					Set<String> keys = RouteIndex.requiredFirstPathSegments(route.getPredicate());
					if (keys.isEmpty() || keys.contains(request.requestKey())) {
						continue;
					}
					ServerWebExchange exchange = request.exchange();
					Mono.from(route.getPredicate().apply(exchange)).block();
					assertThat(exchange.getAttributes()).as("seed %d, %s, %s", seed, request, route)
						.doesNotContainKeys(URI_TEMPLATE_VARIABLES_ATTRIBUTE, GATEWAY_PREDICATE_MATCHED_PATH_ATTR,
								GATEWAY_PREDICATE_MATCHED_PATH_ROUTE_ID_ATTR);
				}
			}
		}
	}

	private static String sample(Random random) {
		StringBuilder sample = new StringBuilder();
		sample.append(RouteTableGenerators.routeTable(random));
		sample.append(RouteTableGenerators.sideEffectFreeRouteTable(random));
		sample.append(RouteTableGenerators.predicateTree(random, 3));
		for (int i = 0; i < 10; i++) {
			sample.append(RouteTableGenerators.request(random, Set.of("api", "orders")));
		}
		return sample.toString();
	}

	private static void collectShapes(Object predicate, Set<String> shapes) {
		if (predicate instanceof FirstPathSegmentConstraint constraint) {
			if (predicate instanceof GatewayPredicate gatewayPredicate
					&& gatewayPredicate.getConfig() instanceof PathRoutePredicateFactory.Config) {
				shapes.add(constraint.getRequiredFirstPathSegments().isEmpty() ? "path-unconstrained"
						: "path-constrained");
			}
			else if (predicate instanceof GatewayPredicate) {
				shapes.add("spi-gateway");
			}
			else if (predicate instanceof AsyncPredicate) {
				shapes.add("spi-async");
			}
			else {
				shapes.add("spi-sync");
			}
		}
		if (predicate instanceof AsyncPredicate.AndAsyncPredicate<?> and) {
			shapes.add("AndAsyncPredicate");
			if (and.getLeft() instanceof AsyncPredicate.AndAsyncPredicate<?> inner
					&& inner.getLeft() instanceof AsyncPredicate.DefaultAsyncPredicate<?> first
					&& first.getDelegate() instanceof GatewayPredicate.GatewayPredicateWrapper wrapper
					&& wrapper.getDelegate() instanceof RouteTableGenerators.AlwaysTrue) {
				shapes.add("yaml");
			}
			collectShapes(and.getLeft(), shapes);
			collectShapes(and.getRight(), shapes);
		}
		else if (predicate instanceof AsyncPredicate.OrAsyncPredicate<?> or) {
			shapes.add("OrAsyncPredicate");
			collectShapes(or.getLeft(), shapes);
			collectShapes(or.getRight(), shapes);
		}
		else if (predicate instanceof AsyncPredicate.NegateAsyncPredicate<?> negate) {
			shapes.add("NegateAsyncPredicate");
			collectShapes(negate.getPredicate(), shapes);
		}
		else if (predicate instanceof AsyncPredicate.DefaultAsyncPredicate<?> wrapper) {
			shapes.add("DefaultAsyncPredicate");
			if (wrapper.getDelegate() instanceof GatewayPredicate.AndGatewayPredicate) {
				shapes.add("gh-4338");
			}
			collectShapes(wrapper.getDelegate(), shapes);
		}
		else if (predicate instanceof GatewayPredicate.AndGatewayPredicate and) {
			shapes.add("AndGatewayPredicate");
			collectShapes(and.getLeft(), shapes);
			collectShapes(and.getRight(), shapes);
		}
		else if (predicate instanceof GatewayPredicate.OrGatewayPredicate or) {
			shapes.add("OrGatewayPredicate");
			collectShapes(or.getLeft(), shapes);
			collectShapes(or.getRight(), shapes);
		}
		else if (predicate instanceof GatewayPredicate.NegateGatewayPredicate negate) {
			shapes.add("NegateGatewayPredicate");
			collectShapes(negate.getPredicate(), shapes);
		}
		else if (predicate instanceof GatewayPredicate.GatewayPredicateWrapper wrapper) {
			shapes.add("GatewayPredicateWrapper");
			collectShapes(wrapper.getDelegate(), shapes);
		}
	}

}
