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
import java.util.Collections;
import java.util.List;
import java.util.Queue;
import java.util.Set;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Sinks;

import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.boot.webflux.autoconfigure.WebFluxProperties;
import org.springframework.cloud.gateway.config.GlobalCorsProperties;
import org.springframework.cloud.gateway.event.RefreshRoutesEvent;
import org.springframework.cloud.gateway.event.RefreshRoutesResultEvent;
import org.springframework.cloud.gateway.handler.predicate.PathRoutePredicateFactory;
import org.springframework.cloud.gateway.route.CachingRouteLocator;
import org.springframework.cloud.gateway.route.Route;
import org.springframework.cloud.gateway.route.RouteLocator;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.mock.http.server.reactive.MockServerHttpRequest;
import org.springframework.mock.web.server.MockServerWebExchange;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Lifecycle tests for {@link IndexedRoutePredicateHandlerMapping}: lazy first build,
 * rebuild on refresh, failed refresh, overlapping rebuilds, build errors and whole-index
 * publication (Requirement 6).
 *
 * @author Sandeep Kumar
 */
@ExtendWith(OutputCaptureExtension.class)
class IndexedRoutePredicateHandlerMappingLifecycleTests {

	private static final Route ROUTE_A = pathRoute("a", "/a/**");

	private static final Route ROUTE_B = pathRoute("b", "/b/**");

	private static final Route ROUTE_C = pathRoute("c", "/c/**");

	private static final Route ROUTE_ANY = Route.async()
		.id("any")
		.uri("http://localhost")
		.predicate(swe -> true)
		.build();

	@Test
	void firstRequestBeforeAnyEventIsServedLinearlyAndTriggersOneBuild() {
		ScriptedRouteLocator locator = new ScriptedRouteLocator(ROUTE_A, ROUTE_B);
		Sinks.One<List<Route>> build = locator.holdNextCall();
		IndexedRoutePredicateHandlerMapping mapping = mapping(locator);

		// first request: one build subscription plus the linear lookup's own
		assertThat(candidateIds(mapping, "/a/x")).containsExactly("a", "b");
		assertThat(locator.subscriptions()).isEqualTo(2);

		// while the build is pending: linear lookup, no further build
		assertThat(lookupId(mapping, "/b/x")).isEqualTo("b");
		assertThat(locator.subscriptions()).isEqualTo(3);

		build.tryEmitValue(locator.routes()).orThrow();

		assertThat(candidateIds(mapping, "/a/x")).containsExactly("a");
		assertThat(lookupId(mapping, "/b/x")).isEqualTo("b");
		assertThat(locator.subscriptions()).isEqualTo(3);
	}

	@Test
	void successfulRefreshRebuildsIndexAndNewRouteIsReachable() {
		ScriptedRouteLocator locator = new ScriptedRouteLocator(ROUTE_A, ROUTE_B);
		IndexedRoutePredicateHandlerMapping mapping = mapping(locator);
		mapping.onApplicationEvent(success());

		assertThat(candidateIds(mapping, "/c/x")).isEmpty();
		assertThat(lookupId(mapping, "/c/x")).isNull();

		locator.setRoutes(ROUTE_A, ROUTE_B, ROUTE_C);
		mapping.onApplicationEvent(success());

		assertThat(candidateIds(mapping, "/c/x")).containsExactly("c");
		assertThat(lookupId(mapping, "/c/x")).isEqualTo("c");
		assertThat(lookupId(mapping, "/a/x")).isEqualTo("a");
	}

	@Test
	void failedRefreshKeepsExistingIndex() {
		ScriptedRouteLocator locator = new ScriptedRouteLocator(ROUTE_A, ROUTE_B);
		IndexedRoutePredicateHandlerMapping mapping = mapping(locator);
		mapping.onApplicationEvent(success());
		int subscriptions = locator.subscriptions();

		// a rebuild or a linear lookup would see route c
		locator.setRoutes(ROUTE_A, ROUTE_B, ROUTE_C);
		mapping.onApplicationEvent(failure());

		assertThat(locator.subscriptions()).isEqualTo(subscriptions);
		assertThat(candidateIds(mapping, "/c/x")).isEmpty();
		assertThat(candidateIds(mapping, "/a/x")).containsExactly("a");
		assertThat(locator.subscriptions()).isEqualTo(subscriptions);
	}

	@Test
	void failedRefreshWithoutIndexBuildsOne() {
		ScriptedRouteLocator locator = new ScriptedRouteLocator(ROUTE_A, ROUTE_B);
		IndexedRoutePredicateHandlerMapping mapping = mapping(locator);

		mapping.onApplicationEvent(failure());

		assertThat(locator.subscriptions()).isEqualTo(1);
		assertThat(candidateIds(mapping, "/a/x")).containsExactly("a");
		assertThat(locator.subscriptions()).isEqualTo(1);
	}

	@Test
	void overlappingRebuildsPublishOnlyLatestWhenStaleBuildCompletesLast() {
		ScriptedRouteLocator locator = new ScriptedRouteLocator(ROUTE_A, ROUTE_B);
		IndexedRoutePredicateHandlerMapping mapping = mapping(locator);
		Sinks.One<List<Route>> first = locator.holdNextCall();
		Sinks.One<List<Route>> second = locator.holdNextCall();
		mapping.onApplicationEvent(success());
		locator.setRoutes(ROUTE_A, ROUTE_B, ROUTE_C);
		mapping.onApplicationEvent(success());

		second.tryEmitValue(List.of(ROUTE_A, ROUTE_B, ROUTE_C)).orThrow();
		assertThat(candidateIds(mapping, "/c/x")).containsExactly("c");

		first.tryEmitValue(List.of(ROUTE_A, ROUTE_B)).orThrow();
		assertThat(candidateIds(mapping, "/c/x")).containsExactly("c");
		assertThat(candidateIds(mapping, "/a/x")).containsExactly("a");
	}

	@Test
	void overlappingRebuildsPublishOnlyLatestWhenStaleBuildCompletesFirst() {
		ScriptedRouteLocator locator = new ScriptedRouteLocator(ROUTE_A, ROUTE_B);
		IndexedRoutePredicateHandlerMapping mapping = mapping(locator);
		Sinks.One<List<Route>> first = locator.holdNextCall();
		Sinks.One<List<Route>> second = locator.holdNextCall();
		mapping.onApplicationEvent(success());
		locator.setRoutes(ROUTE_A, ROUTE_B, ROUTE_C);
		mapping.onApplicationEvent(success());

		// the stale build is discarded, so the lookup stays linear
		first.tryEmitValue(List.of(ROUTE_A, ROUTE_B)).orThrow();
		assertThat(candidateIds(mapping, "/a/x")).containsExactly("a", "b", "c");

		second.tryEmitValue(List.of(ROUTE_A, ROUTE_B, ROUTE_C)).orThrow();
		assertThat(candidateIds(mapping, "/a/x")).containsExactly("a");
		assertThat(candidateIds(mapping, "/c/x")).containsExactly("c");
	}

	@Test
	void locatorErrorLogsWarningAndKeepsLinearLookup(CapturedOutput output) {
		ScriptedRouteLocator locator = new ScriptedRouteLocator(ROUTE_A, ROUTE_B);
		IndexedRoutePredicateHandlerMapping mapping = mapping(locator);
		locator.failNextCall(new IllegalStateException("locator boom"));

		mapping.onApplicationEvent(success());

		assertThat(output.getOut()).contains("Route index not built, using linear route lookup")
			.contains("java.lang.IllegalStateException: locator boom");
		assertThat(output.getOut().lines().filter(line -> line.contains("Route index not built")))
			.allMatch(line -> line.contains("WARN"));
		int subscriptions = locator.subscriptions();
		assertThat(candidateIds(mapping, "/a/x")).containsExactly("a", "b");
		assertThat(lookupId(mapping, "/b/x")).isEqualTo("b");
		// linear lookups only, no new build until the next refresh
		assertThat(locator.subscriptions()).isEqualTo(subscriptions + 2);

		mapping.onApplicationEvent(success());
		assertThat(candidateIds(mapping, "/a/x")).containsExactly("a");
	}

	@Test
	void pendingRebuildUsesFullLinearListAndPublishedIndexReplacesItAsAWhole() {
		ScriptedRouteLocator locator = new ScriptedRouteLocator(ROUTE_A, ROUTE_B, ROUTE_ANY);
		IndexedRoutePredicateHandlerMapping mapping = mapping(locator);
		mapping.onApplicationEvent(success());
		assertThat(candidateIds(mapping, "/a/x")).containsExactly("a", "any");

		List<Route> newRoutes = List.of(ROUTE_A, ROUTE_B, ROUTE_C, ROUTE_ANY);
		locator.setRoutes(newRoutes.toArray(new Route[0]));
		Sinks.One<List<Route>> build = locator.holdNextCall();
		mapping.onApplicationEvent(success());

		for (String path : List.of("/a/x", "/c/x", "/other", "/")) {
			assertThat(candidateIds(mapping, path)).as(path).isEqualTo(ids(newRoutes));
		}

		build.tryEmitValue(newRoutes).orThrow();

		RouteIndex expected = RouteIndex.of(newRoutes);
		for (String key : List.of("a", "b", "c", "other", "")) {
			assertThat(candidateIds(mapping, "/" + key)).as(key).isEqualTo(ids(expected.getCandidates(key)));
		}
	}

	@Test
	void concurrentRequestsObserveOnlyCompleteRouteSets() throws Exception {
		Route[] oldRoutes = { ROUTE_A, ROUTE_ANY };
		Route[] newRoutes = { ROUTE_A, ROUTE_B, ROUTE_ANY };
		Set<List<String>> allowed = Set.of(List.of("any"), List.of("b", "any"), List.of("a", "any"),
				List.of("a", "b", "any"));
		ScriptedRouteLocator locator = new ScriptedRouteLocator(oldRoutes);
		IndexedRoutePredicateHandlerMapping mapping = mapping(locator);
		mapping.onApplicationEvent(success());

		AtomicBoolean done = new AtomicBoolean();
		Queue<List<String>> observed = new ConcurrentLinkedQueue<>();
		ExecutorService executor = Executors.newFixedThreadPool(2);
		try {
			List<Future<?>> readers = new ArrayList<>();
			for (int i = 0; i < 2; i++) {
				readers.add(executor.submit(() -> {
					while (!done.get()) {
						List<String> candidates = candidateIds(mapping, "/b/x");
						if (!allowed.contains(candidates)) {
							observed.add(candidates);
						}
					}
				}));
			}
			for (int i = 0; i < 500; i++) {
				locator.setRoutes((i % 2 == 0) ? newRoutes : oldRoutes);
				mapping.onApplicationEvent(success());
			}
			done.set(true);
			for (Future<?> reader : readers) {
				reader.get(10, TimeUnit.SECONDS);
			}
		}
		finally {
			done.set(true);
			executor.shutdownNow();
		}
		assertThat(observed).isEmpty();
	}

	@Test
	void requestInRefreshWindowIsRoutedByPreviousRouteSet() {
		// B adds a route earlier in order for key a, adds a route for key b and removes
		// the route for key c, so every path below selects a different route in A and B
		List<Route> setA = List.of(ROUTE_A, ROUTE_C, ROUTE_ANY);
		List<Route> setB = List.of(pathRoute("a2", "/a/**"), ROUTE_A, ROUTE_B, ROUTE_ANY);
		List<String> paths = List.of("/a/x", "/b/x", "/c/x");
		RoutePredicateHandlerMapping linearA = linearMapping(setA);
		RoutePredicateHandlerMapping linearB = linearMapping(setB);
		for (String path : paths) {
			assertThat(lookupId(linearB, path)).as(path).isNotEqualTo(lookupId(linearA, path));
		}

		ScriptedRouteLocator delegate = new ScriptedRouteLocator(setA.toArray(new Route[0]));
		CachingRouteLocator cachingLocator = new CachingRouteLocator(delegate);
		List<RefreshRoutesResultEvent> published = new ArrayList<>();
		cachingLocator.setApplicationEventPublisher(event -> published.add((RefreshRoutesResultEvent) event));
		IndexedRoutePredicateHandlerMapping mapping = mapping(cachingLocator);

		cachingLocator.onApplicationEvent(new RefreshRoutesEvent(this));
		assertThat(published).hasSize(1);
		mapping.onApplicationEvent(published.remove(0));
		assertThat(candidateIds(mapping, "/a/x")).containsExactly("a", "any");

		// refresh window: the cache holds B, the result event is not yet delivered
		delegate.setRoutes(setB.toArray(new Route[0]));
		cachingLocator.onApplicationEvent(new RefreshRoutesEvent(this));
		assertThat(published).hasSize(1);
		assertThat(published.get(0).isSuccess()).isTrue();
		List<Route> cached = cachingLocator.getRoutes().collectList().block();
		assertThat(ids((cached != null) ? cached : Collections.emptyList())).isEqualTo(ids(setB));
		for (String path : paths) {
			assertThat(lookupId(mapping, path)).as(path).isEqualTo(lookupId(linearA, path));
		}

		mapping.onApplicationEvent(published.remove(0));
		for (String path : paths) {
			assertThat(lookupId(mapping, path)).as(path).isEqualTo(lookupId(linearB, path));
		}
	}

	static IndexedRoutePredicateHandlerMapping mapping(RouteLocator locator) {
		return new IndexedRoutePredicateHandlerMapping(null, locator, new GlobalCorsProperties(),
				new MockEnvironment());
	}

	static MockServerWebExchange exchange(String path) {
		return MockServerWebExchange.from(MockServerHttpRequest.get(path).build());
	}

	static List<String> candidateIds(IndexedRoutePredicateHandlerMapping mapping, String path) {
		List<Route> routes = mapping.getCandidateRoutes(exchange(path)).collectList().block();
		return ids((routes != null) ? routes : Collections.emptyList());
	}

	static RoutePredicateHandlerMapping linearMapping(List<Route> routes) {
		return new RoutePredicateHandlerMapping(null, () -> Flux.fromIterable(routes), new GlobalCorsProperties(),
				new MockEnvironment());
	}

	static @Nullable String lookupId(RoutePredicateHandlerMapping mapping, String path) {
		return mapping.lookupRoute(exchange(path)).map(Route::getId).block();
	}

	static List<String> ids(List<Route> routes) {
		return routes.stream().map(Route::getId).toList();
	}

	static RefreshRoutesResultEvent success() {
		return new RefreshRoutesResultEvent(IndexedRoutePredicateHandlerMappingLifecycleTests.class);
	}

	static RefreshRoutesResultEvent failure() {
		return new RefreshRoutesResultEvent(IndexedRoutePredicateHandlerMappingLifecycleTests.class,
				new IllegalStateException("refresh failed"));
	}

	static Route pathRoute(String id, String pattern) {
		PathRoutePredicateFactory factory = new PathRoutePredicateFactory(new WebFluxProperties());
		return Route.async()
			.id(id)
			.uri("http://localhost")
			.asyncPredicate(factory.applyAsync(new PathRoutePredicateFactory.Config().setPatterns(List.of(pattern))))
			.build();
	}

	/**
	 * {@link RouteLocator} whose routes can be replaced and whose next
	 * {@link #getRoutes()} calls can be scripted, for example to hold an index build
	 * until the test completes it. {@link IndexedRoutePredicateHandlerMapping} calls
	 * {@code getRoutes()} for a build before the linear lookup of the same request, so a
	 * scripted call is taken by the build. Counts subscriptions to the returned routes.
	 */
	static final class ScriptedRouteLocator implements RouteLocator {

		private final Queue<Flux<Route>> scripted = new ConcurrentLinkedQueue<>();

		private final AtomicInteger subscriptions = new AtomicInteger();

		private volatile List<Route> routes;

		ScriptedRouteLocator(Route... routes) {
			this.routes = List.of(routes);
		}

		void setRoutes(Route... routes) {
			this.routes = List.of(routes);
		}

		List<Route> routes() {
			return this.routes;
		}

		/**
		 * Makes the next {@code getRoutes()} call return routes that are emitted only
		 * once the returned sink receives a value.
		 * @return the sink completing the held call
		 */
		Sinks.One<List<Route>> holdNextCall() {
			Sinks.One<List<Route>> sink = Sinks.one();
			this.scripted.add(sink.asMono().flatMapIterable(routes -> routes));
			return sink;
		}

		/**
		 * Makes the next {@code getRoutes()} call fail with the given error.
		 * @param error the error to signal
		 */
		void failNextCall(Throwable error) {
			this.scripted.add(Flux.error(error));
		}

		int subscriptions() {
			return this.subscriptions.get();
		}

		@Override
		public Flux<Route> getRoutes() {
			Flux<Route> next = this.scripted.poll();
			Flux<Route> source = (next != null) ? next : Flux.defer(() -> Flux.fromIterable(this.routes));
			return source.doOnSubscribe(subscription -> this.subscriptions.incrementAndGet());
		}

	}

}
