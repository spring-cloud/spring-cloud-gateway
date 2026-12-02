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

import java.time.Duration;
import java.util.List;
import java.util.function.Predicate;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.boot.webflux.autoconfigure.WebFluxProperties;
import org.springframework.cloud.gateway.config.GlobalCorsProperties;
import org.springframework.cloud.gateway.event.RefreshRoutesResultEvent;
import org.springframework.cloud.gateway.handler.predicate.GatewayPredicate;
import org.springframework.cloud.gateway.handler.predicate.PathRoutePredicateFactory;
import org.springframework.cloud.gateway.route.Route;
import org.springframework.cloud.gateway.route.RouteLocator;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.mock.http.server.reactive.MockServerHttpRequest;
import org.springframework.mock.web.server.MockServerWebExchange;
import org.springframework.web.server.ServerWebExchange;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Error parity between {@link IndexedRoutePredicateHandlerMapping} with a built index and
 * the linear {@link RoutePredicateHandlerMapping}, for the error scenarios of
 * {@link RoutePredicateHandlerMappingTests}: a synchronous predicate throwing, a
 * {@code Mono} predicate failing and {@code apply()} throwing, plus a predicate emitting
 * {@code Mono.error}. The failing routes are either constrained to the request's first
 * path segment or unconstrained, so the index evaluates them. Each mapping gets a fresh
 * exchange with the same request.
 *
 * @author Sandeep Kumar
 */
@ExtendWith(OutputCaptureExtension.class)
class IndexedRoutePredicateHandlerMappingErrorTests {

	private static final String REQUEST_PATH = "/api/x";

	private static final String ERROR_LOG = "Error applying predicate for route: ";

	private static final String EXCEPTION_LOG = IllegalStateException.class.getName() + ": ";

	private static final PathRoutePredicateFactory PATH_FACTORY = new PathRoutePredicateFactory(
			new WebFluxProperties());

	@Test
	void syncPredicateThrowingIsHandledAsByLinearLookup(CapturedOutput output) {
		Predicate<ServerWebExchange> boom = swe -> {
			throw new IllegalStateException("boom");
		};
		Predicate<ServerWebExchange> boomUnconstrained = swe -> {
			throw new IllegalStateException("boom-unconstrained");
		};
		List<Route> routes = List.of(syncRoute("routeOther", path("/other/**")),
				syncRoute("routeFalse", path("/api/**").and(swe -> false)),
				syncRoute("routeFail", path("/api/**").and(boom)),
				syncRoute("routeFailUnconstrained", boomUnconstrained),
				syncRoute("routeTrue", path("/api/**").and(swe -> true)));

		Comparison comparison = compare(routes, output, "routeFalse", "routeFail", "routeFailUnconstrained",
				"routeTrue");

		assertThat(comparison.indexed()).isEqualTo(comparison.linear());
		assertThat(comparison.indexed().signal()).isEqualTo("route:routeTrue");
		assertThat(comparison.indexed().errorLog()).containsExactly(ERROR_LOG + "routeFail", EXCEPTION_LOG + "boom",
				ERROR_LOG + "routeFailUnconstrained", EXCEPTION_LOG + "boom-unconstrained");
	}

	@Test
	void asyncPredicateFailingIsHandledAsByLinearLookup(CapturedOutput output) {
		AsyncPredicate<ServerWebExchange> apiPath = AsyncPredicate.from(path("/api/**"));
		// Mono.just(boom(...)) and a throwing lambda both throw from apply(); as the
		// left operand of an AND they still throw from apply() of the route predicate,
		// whose right operand (the Path predicate) constrains the route to "api"
		AsyncPredicate<ServerWebExchange> error = swe -> Mono.just(boom("boom1"));
		AsyncPredicate<ServerWebExchange> fail = swe -> {
			throw new IllegalStateException("boom2");
		};
		List<Route> routes = List.of(asyncRoute("routeOther", AsyncPredicate.from(path("/other/**"))),
				asyncRoute("routeFalse", apiPath.and(swe -> Mono.just(false))),
				asyncRoute("routeError", error.and(apiPath)), asyncRoute("routeFail", fail.and(apiPath)),
				asyncRoute("routeErrorUnconstrained", swe -> Mono.just(boom("boom1-unconstrained"))),
				asyncRoute("routeFailUnconstrained", swe -> {
					throw new IllegalStateException("boom2-unconstrained");
				}), asyncRoute("routeTrue", apiPath.and(swe -> Mono.just(true))));

		Comparison comparison = compare(routes, output, "routeFalse", "routeError", "routeFail",
				"routeErrorUnconstrained", "routeFailUnconstrained", "routeTrue");

		assertThat(comparison.indexed()).isEqualTo(comparison.linear());
		assertThat(comparison.indexed().signal()).isEqualTo("route:routeTrue");
		assertThat(comparison.indexed().errorLog()).containsExactly(ERROR_LOG + "routeError", EXCEPTION_LOG + "boom1",
				ERROR_LOG + "routeFail", EXCEPTION_LOG + "boom2", ERROR_LOG + "routeErrorUnconstrained",
				EXCEPTION_LOG + "boom1-unconstrained", ERROR_LOG + "routeFailUnconstrained",
				EXCEPTION_LOG + "boom2-unconstrained");
	}

	// filterWhen delays a Mono.error of a predicate: a later matching route is still
	// selected by next(), and the error is signalled only if no route matches

	@Test
	void monoErrorBeforeMatchingRouteGivesSameRoute(CapturedOutput output) {
		List<Route> routes = List.of(asyncRoute("routeOther", AsyncPredicate.from(path("/other/**"))),
				asyncRoute("routeFalse", AsyncPredicate.from(path("/api/**").and(swe -> false))),
				asyncRoute("routeMonoError", monoError("/api/**", "boom3")),
				asyncRoute("routeTrue", AsyncPredicate.from(path("/api/**"))));

		Comparison comparison = compare(routes, output, "routeFalse", "routeMonoError", "routeTrue");

		assertThat(comparison.indexed()).isEqualTo(comparison.linear());
		assertThat(comparison.indexed().signal()).isEqualTo("route:routeTrue");
		assertThat(comparison.indexed().errorLog()).noneMatch(entry -> entry.startsWith(ERROR_LOG));
	}

	@Test
	void unconstrainedMonoErrorBeforeMatchingRouteGivesSameRoute(CapturedOutput output) {
		List<Route> routes = List.of(asyncRoute("routeOther", AsyncPredicate.from(path("/other/**"))),
				asyncRoute("routeFalse", AsyncPredicate.from(path("/api/**").and(swe -> false))),
				asyncRoute("routeMonoError", swe -> Mono.error(new IllegalStateException("boom4"))),
				asyncRoute("routeTrue", AsyncPredicate.from(path("/api/**"))));

		Comparison comparison = compare(routes, output, "routeFalse", "routeMonoError", "routeTrue");

		assertThat(comparison.indexed()).isEqualTo(comparison.linear());
		assertThat(comparison.indexed().signal()).isEqualTo("route:routeTrue");
		assertThat(comparison.indexed().errorLog()).noneMatch(entry -> entry.startsWith(ERROR_LOG));
	}

	@Test
	void monoErrorAfterMatchingRouteGivesSameRoute(CapturedOutput output) {
		List<Route> routes = List.of(asyncRoute("routeOther", AsyncPredicate.from(path("/other/**"))),
				asyncRoute("routeTrue", AsyncPredicate.from(path("/api/**"))),
				asyncRoute("routeMonoError", monoError("/api/**", "boom5")));

		Comparison comparison = compare(routes, output, "routeTrue", "routeMonoError");

		assertThat(comparison.indexed()).isEqualTo(comparison.linear());
		assertThat(comparison.indexed().signal()).isEqualTo("route:routeTrue");
		assertThat(comparison.indexed().errorLog()).noneMatch(entry -> entry.startsWith(ERROR_LOG));
	}

	@Test
	void monoErrorWithoutMatchingRouteGivesSameErrorSignal(CapturedOutput output) {
		List<Route> routes = List.of(asyncRoute("routeOther", AsyncPredicate.from(path("/other/**"))),
				asyncRoute("routeFalse", AsyncPredicate.from(path("/api/**").and(swe -> false))),
				asyncRoute("routeMonoError", monoError("/api/**", "boom6")),
				asyncRoute("routeMonoErrorUnconstrained", swe -> Mono.error(new IllegalStateException("boom7"))));

		Comparison comparison = compare(routes, output, "routeFalse", "routeMonoError", "routeMonoErrorUnconstrained");

		assertThat(comparison.indexed()).isEqualTo(comparison.linear());
		assertThat(comparison.indexed().signal()).startsWith("error:");
		assertThat(comparison.indexed().errorLog()).noneMatch(entry -> entry.startsWith(ERROR_LOG));
	}

	/**
	 * Looks up a route for {@link #REQUEST_PATH} with the linear mapping and with the
	 * indexed mapping after its index is built, each on a fresh exchange.
	 * @param routes the routes, in evaluation order
	 * @param output the captured output
	 * @param expectedCandidates ids of the routes the index must evaluate for the request
	 * @return the outcomes of both lookups
	 */
	private static Comparison compare(List<Route> routes, CapturedOutput output, String... expectedCandidates) {
		RouteLocator routeLocator = () -> Flux.fromIterable(routes).hide();
		RoutePredicateHandlerMapping linear = new RoutePredicateHandlerMapping(null, routeLocator,
				new GlobalCorsProperties(), new MockEnvironment());
		IndexedRoutePredicateHandlerMapping indexed = new IndexedRoutePredicateHandlerMapping(null, routeLocator,
				new GlobalCorsProperties(), new MockEnvironment());
		indexed.onApplicationEvent(new RefreshRoutesResultEvent(routeLocator));

		// all routes would be candidates without an index: the excluded "routeOther"
		// shows the index is built, and the failing routes are among the candidates
		List<String> candidates = indexed.getCandidateRoutes(exchange())
			.map(Route::getId)
			.collectList()
			.block(Duration.ofSeconds(5));
		assertThat(candidates).containsExactly(expectedCandidates);
		assertThat(candidates).doesNotContain("routeOther");

		Outcome linearOutcome = lookup(linear, output);
		Outcome indexedOutcome = lookup(indexed, output);
		return new Comparison(linearOutcome, indexedOutcome);
	}

	private static Outcome lookup(RoutePredicateHandlerMapping mapping, CapturedOutput output) {
		int start = output.getOut().length();
		String signal = mapping.lookupRoute(exchange())
			.map(route -> "route:" + route.getId())
			.defaultIfEmpty("empty")
			.onErrorResume(e -> Mono.just("error:" + e.getClass().getName() + ": " + e.getMessage()))
			.block(Duration.ofSeconds(5));
		List<String> errorLog = output.getOut()
			.substring(start)
			.lines()
			.map(IndexedRoutePredicateHandlerMappingErrorTests::errorLogEntry)
			.filter(line -> !line.isEmpty())
			.toList();
		return new Outcome(signal, errorLog);
	}

	/**
	 * Returns the predicate error message or the exception line of a log line, without
	 * the timestamp, thread and logger prefix, or {@code ""} for other lines.
	 */
	private static String errorLogEntry(String line) {
		int index = line.indexOf(ERROR_LOG);
		if (index >= 0) {
			return line.substring(index);
		}
		String trimmed = line.trim();
		return trimmed.startsWith(EXCEPTION_LOG) ? trimmed : "";
	}

	private static MockServerWebExchange exchange() {
		return MockServerWebExchange.from(MockServerHttpRequest.get(REQUEST_PATH).build());
	}

	private static GatewayPredicate path(String pattern) {
		return GatewayPredicate
			.wrapIfNeeded(PATH_FACTORY.apply(new PathRoutePredicateFactory.Config().setPatterns(List.of(pattern))));
	}

	private static AsyncPredicate<ServerWebExchange> monoError(String pattern, String message) {
		return AsyncPredicate.from(path(pattern)).and(swe -> Mono.error(new IllegalStateException(message)));
	}

	private static Route syncRoute(String id, Predicate<ServerWebExchange> predicate) {
		return Route.async().id(id).uri("http://localhost").predicate(predicate).build();
	}

	private static Route asyncRoute(String id, AsyncPredicate<ServerWebExchange> predicate) {
		return Route.async().id(id).uri("http://localhost").asyncPredicate(predicate).build();
	}

	private static boolean boom(String message) {
		throw new IllegalStateException(message);
	}

	/**
	 * Outcome of a lookup.
	 *
	 * @param signal {@code route:<id>}, {@code empty} or {@code error:<exception>}
	 * @param errorLog the predicate error log lines and exception lines written during
	 * the lookup, in order
	 */
	private record Outcome(String signal, List<String> errorLog) {
	}

	private record Comparison(Outcome linear, Outcome indexed) {
	}

}
