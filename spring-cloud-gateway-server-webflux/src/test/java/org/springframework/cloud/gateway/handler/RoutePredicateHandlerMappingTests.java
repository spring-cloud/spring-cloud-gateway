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

import java.util.List;
import java.util.function.Predicate;

import io.micrometer.core.instrument.observation.DefaultMeterObservationHandler;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.micrometer.observation.ObservationRegistry;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.Mockito;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.test.StepVerifier;

import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.boot.webflux.autoconfigure.WebFluxProperties;
import org.springframework.cloud.gateway.config.GlobalCorsProperties;
import org.springframework.cloud.gateway.handler.predicate.PathRoutePredicateFactory;
import org.springframework.cloud.gateway.route.Route;
import org.springframework.cloud.gateway.route.RouteLocator;
import org.springframework.http.HttpStatus;
import org.springframework.http.server.reactive.observation.OpenTelemetryServerRequestObservationConvention;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.mock.http.server.reactive.MockServerHttpRequest;
import org.springframework.mock.http.server.reactive.MockServerHttpResponse;
import org.springframework.web.server.ServerWebExchange;
import org.springframework.web.server.adapter.HttpWebHandlerAdapter;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.cloud.gateway.support.ServerWebExchangeUtils.GATEWAY_ROUTE_ATTR;

/**
 * @author Simon Baslé
 */
@ExtendWith(OutputCaptureExtension.class)
public class RoutePredicateHandlerMappingTests {

	@Test
	public void lookupRouteFromSyncPredicates(CapturedOutput capturedOutput) {
		Route routeFalse = Route.async().id("routeFalse").uri("http://localhost").predicate(swe -> false).build();
		Route routeFail = Route.async().id("routeFail").uri("http://localhost").predicate(swe -> {
			throw new IllegalStateException("boom");
		}).build();
		Route routeTrue = Route.async().id("routeTrue").uri("http://localhost").predicate(swe -> true).build();
		RouteLocator routeLocator = new RouteLocator() {
			@Override
			public Flux<Route> getRoutes() {
				return Flux.just(routeFalse, routeFail, routeTrue).hide();
			}
		};
		RoutePredicateHandlerMapping mapping = new RoutePredicateHandlerMapping(null, routeLocator,
				new GlobalCorsProperties(), new MockEnvironment());

		final Mono<Route> routeMono = mapping.lookupRoute(Mockito.mock(ServerWebExchange.class));

		StepVerifier.create(routeMono.map(Route::getId)).expectNext("routeTrue").verifyComplete();
		assertThat(capturedOutput.getOut().contains("Error applying predicate for route: routeFail")).isTrue();
		assertThat(capturedOutput.getOut().contains("java.lang.IllegalStateException: boom")).isTrue();
	}

	@Test
	public void lookupRouteFromAsyncPredicates(CapturedOutput capturedOutput) {
		Route routeFalse = Route.async()
			.id("routeFalse")
			.uri("http://localhost")
			.asyncPredicate(swe -> Mono.just(false))
			.build();
		Route routeError = Route.async()
			.id("routeError")
			.uri("http://localhost")
			.asyncPredicate(swe -> Mono.just(boom1()))
			.build();
		Route routeFail = Route.async().id("routeFail").uri("http://localhost").asyncPredicate(swe -> {
			throw new IllegalStateException("boom2");
		}).build();
		Route routeTrue = Route.async()
			.id("routeTrue")
			.uri("http://localhost")
			.asyncPredicate(swe -> Mono.just(true))
			.build();
		RouteLocator routeLocator = () -> Flux.just(routeFalse, routeError, routeFail, routeTrue).hide();
		RoutePredicateHandlerMapping mapping = new RoutePredicateHandlerMapping(null, routeLocator,
				new GlobalCorsProperties(), new MockEnvironment());

		final Mono<Route> routeMono = mapping.lookupRoute(Mockito.mock(ServerWebExchange.class));

		StepVerifier.create(routeMono.map(Route::getId)).expectNext("routeTrue").verifyComplete();

		assertThat(capturedOutput.getOut().contains("Error applying predicate for route: routeError")).isTrue();
		assertThat(capturedOutput.getOut().contains("java.lang.IllegalStateException: boom1")).isTrue();

		assertThat(capturedOutput.getOut().contains("Error applying predicate for route: routeFail")).isTrue();
		assertThat(capturedOutput.getOut().contains("java.lang.IllegalStateException: boom2")).isTrue();
	}

	@ParameterizedTest
	@ValueSource(booleans = { false, true })
	void serverObservationUsesMatchedPath(boolean openTelemetry) {
		Route route = Route.async()
			.id("users")
			.uri("http://localhost")
			.predicate(pathPredicate())
			.build();

		assertObservedRoute(openTelemetry, List.of(route), "users", "/users/**");
	}

	@ParameterizedTest
	@ValueSource(booleans = { false, true })
	void serverObservationIgnoresPathFromRejectedRoute(boolean openTelemetry) {
		Route rejected = Route.async()
			.id("rejected")
			.uri("http://localhost")
			.predicate(pathPredicate().and(exchange -> exchange.getRequest().getHeaders().getFirst("X-Canary") != null))
			.build();
		Route fallback = Route.async()
			.id("fallback")
			.uri("http://localhost")
			.predicate(exchange -> true)
			.build();

		assertObservedRoute(openTelemetry, List.of(rejected, fallback), "fallback", "UNKNOWN");
	}

	private Predicate<ServerWebExchange> pathPredicate() {
		return new PathRoutePredicateFactory(new WebFluxProperties())
			.apply(new PathRoutePredicateFactory.Config().setPatterns(List.of("/unused/**", "/users/**")));
	}

	private void assertObservedRoute(boolean openTelemetry, List<Route> routes, String expectedRouteId,
			String expectedPattern) {
		SimpleMeterRegistry meterRegistry = new SimpleMeterRegistry();
		try {
			ObservationRegistry registry = ObservationRegistry.create();
			registry.observationConfig().observationHandler(new DefaultMeterObservationHandler(meterRegistry));
			FilteringWebHandler handler = new FilteringWebHandler(List.of((exchange, chain) -> {
				Route route = exchange.getRequiredAttribute(GATEWAY_ROUTE_ATTR);
				assertThat(route.getId()).isEqualTo(expectedRouteId);
				exchange.getResponse().setStatusCode(HttpStatus.OK);
				return exchange.getResponse().setComplete();
			}), false);
			RoutePredicateHandlerMapping mapping = new RoutePredicateHandlerMapping(handler,
					() -> Flux.fromIterable(routes), new GlobalCorsProperties(), new MockEnvironment());
			HttpWebHandlerAdapter adapter = new HttpWebHandlerAdapter(
					exchange -> mapping.getHandler(exchange).cast(FilteringWebHandler.class)
						.flatMap(webHandler -> webHandler.handle(exchange)));
			adapter.setObservationRegistry(registry);
			if (openTelemetry) {
				adapter.setObservationConvention(new OpenTelemetryServerRequestObservationConvention());
			}
			adapter.afterPropertiesSet();
			MockServerHttpResponse response = new MockServerHttpResponse();
			StepVerifier.create(adapter.handle(MockServerHttpRequest.get("/users/42").build(), response))
				.verifyComplete();
			assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);

			String meterName = openTelemetry ? "http.server.request.duration" : "http.server.requests";
			String tagName = openTelemetry ? "http.route" : "uri";
			assertThat(meterRegistry.find(meterName).timers()).singleElement().satisfies(timer -> {
				assertThat(timer.getId().getTag(tagName)).isEqualTo(expectedPattern);
				assertThat(timer.count()).isEqualTo(1);
			});
		}
		finally {
			meterRegistry.close();
		}
	}

	boolean boom1() {
		throw new IllegalStateException("boom1");
	}

}
