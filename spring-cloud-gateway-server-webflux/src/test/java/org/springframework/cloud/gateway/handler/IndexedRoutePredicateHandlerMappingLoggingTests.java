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

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.LoggerContext;
import ch.qos.logback.classic.encoder.PatternLayoutEncoder;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.ConsoleAppender;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.slf4j.LoggerFactory;
import reactor.core.publisher.Flux;

import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.boot.webflux.autoconfigure.WebFluxProperties;
import org.springframework.cloud.gateway.config.GlobalCorsProperties;
import org.springframework.cloud.gateway.event.RefreshRoutesResultEvent;
import org.springframework.cloud.gateway.handler.predicate.HostRoutePredicateFactory;
import org.springframework.cloud.gateway.handler.predicate.MethodRoutePredicateFactory;
import org.springframework.cloud.gateway.handler.predicate.PathRoutePredicateFactory;
import org.springframework.cloud.gateway.route.Route;
import org.springframework.cloud.gateway.route.RouteLocator;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.mock.http.server.reactive.MockServerHttpRequest;
import org.springframework.mock.web.server.MockServerWebExchange;
import org.springframework.web.server.ServerWebExchange;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Logging tests for {@link IndexedRoutePredicateHandlerMapping} (Requirement 10): the
 * INFO line written when an index is published, and per-request logging that is identical
 * in content and level to {@link RoutePredicateHandlerMapping}.
 * <p>
 * The inherited {@code logger} of both mappings is named after the runtime class. During
 * each test, both loggers are set to TRACE and write through a console appender with a
 * fixed, marked pattern ({@code level|logger|message}, no timestamp or thread), which
 * {@link OutputCaptureExtension} captures. Logger levels, appenders and additivity are
 * restored after each test. Only the mapping loggers are compared: the {@code Path}
 * predicate logs at TRACE under its own logger, and predicates of skipped routes are not
 * evaluated by design.
 *
 * @author Sandeep Kumar
 */
@ExtendWith(OutputCaptureExtension.class)
public class IndexedRoutePredicateHandlerMappingLoggingTests {

	private static final String MARKER = "ROUTE-INDEX-LOGGING-TEST";

	private static final String LINEAR_LOGGER = RoutePredicateHandlerMapping.class.getName();

	private static final String INDEXED_LOGGER = IndexedRoutePredicateHandlerMapping.class.getName();

	private final List<Runnable> restoreActions = new ArrayList<>();

	private final FilteringWebHandler webHandler = new FilteringWebHandler(List.of(), false);

	private final List<Route> routes = routeTable();

	private final RouteLocator routeLocator = () -> Flux.fromIterable(this.routes);

	@BeforeEach
	public void captureMappingLoggers() {
		LoggerContext context = (LoggerContext) LoggerFactory.getILoggerFactory();
		PatternLayoutEncoder encoder = new PatternLayoutEncoder();
		encoder.setContext(context);
		encoder.setPattern(MARKER + "|%level|%logger|%msg%n");
		encoder.start();
		ConsoleAppender<ILoggingEvent> appender = new ConsoleAppender<>();
		appender.setContext(context);
		appender.setName(MARKER);
		appender.setEncoder(encoder);
		appender.start();
		for (String name : List.of(LINEAR_LOGGER, INDEXED_LOGGER)) {
			Logger logger = context.getLogger(name);
			Level previousLevel = logger.getLevel();
			boolean previousAdditivity = logger.isAdditive();
			logger.setLevel(Level.TRACE);
			logger.setAdditive(false);
			logger.addAppender(appender);
			this.restoreActions.add(() -> {
				logger.detachAppender(appender);
				logger.setAdditive(previousAdditivity);
				logger.setLevel(previousLevel);
			});
		}
		this.restoreActions.add(appender::stop);
	}

	@AfterEach
	public void restoreMappingLoggers() {
		this.restoreActions.forEach(Runnable::run);
		this.restoreActions.clear();
	}

	@Test
	public void indexPublicationLogsOneInfoLineWithStatistics(CapturedOutput output) {
		IndexedRoutePredicateHandlerMapping mapping = indexedMapping();

		List<LogLine> lines = captured(output, () -> mapping.onApplicationEvent(new RefreshRoutesResultEvent(this)));

		// orders, users-admin and users are constrained; tenant and health are not.
		// Keys: orders, users, members. Largest list: users -> tenant, users-admin,
		// users, health.
		assertThat(lines).containsExactly(new LogLine("INFO", INDEXED_LOGGER,
				"Route index built: routes=5, constrained=3, unconstrained=2, keys=3, maxCandidates=4"));
	}

	@Test
	public void perRequestLoggingIsIdenticalToLinearLookup(CapturedOutput output) {
		IndexedRoutePredicateHandlerMapping indexed = indexedMapping();
		// publish the index before capturing the per-request part
		indexed.onApplicationEvent(new RefreshRoutesResultEvent(this));
		assertThat(ids(indexed.getCandidateRoutes(request(HttpMethod.POST, "/orders/1"))))
			.as("index is used and skips routes")
			.containsExactly("orders", "tenant", "health");
		RoutePredicateHandlerMapping linear = new RoutePredicateHandlerMapping(this.webHandler, this.routeLocator,
				new GlobalCorsProperties(), new MockEnvironment());

		List<LogLine> indexedLines = captured(output, () -> handleRequests(indexed));
		List<LogLine> linearLines = captured(output, () -> handleRequests(linear));

		assertThat(linearLines).extracting(LogLine::logger).containsOnly(LINEAR_LOGGER);
		assertThat(indexedLines).extracting(LogLine::logger).containsOnly(INDEXED_LOGGER);
		assertThat(normalize(indexedLines)).isEqualTo(normalize(linearLines));
		// the comparison covers the matched, unmatched and handler log lines and levels
		assertThat(normalize(linearLines)).contains(new LogLine("DEBUG", "", "Route matched: users-admin"),
				new LogLine("DEBUG", "", "Route matched: users"), new LogLine("DEBUG", "", "Route matched: orders"),
				new LogLine("DEBUG", "", "Route matched: tenant"), new LogLine("DEBUG", "", "Route matched: health"),
				new LogLine("TRACE", "", "No RouteDefinition found for [Exchange: POST /missing/1]"),
				new LogLine("TRACE", "", "No RouteDefinition found for [Exchange: POST /]"),
				new LogLine("DEBUG", "", "Mapped to " + this.webHandler));
		assertThat(normalize(linearLines)).extracting(LogLine::message)
			.anyMatch(
					message -> message.startsWith("Mapping [Exchange: GET /users/admin/x] to Route{id='users-admin'"));
	}

	private void handleRequests(RoutePredicateHandlerMapping mapping) {
		List<ServerWebExchange> exchanges = List.of(request(HttpMethod.GET, "/users/admin/x"),
				request(HttpMethod.GET, "/members/1"), request(HttpMethod.POST, "/orders/1"),
				request(HttpMethod.POST, "/anything", "a.example.com"), request(HttpMethod.GET, "/anything"),
				request(HttpMethod.POST, "/missing/1"), request(HttpMethod.POST, "/"));
		for (ServerWebExchange exchange : exchanges) {
			mapping.getHandler(exchange).block();
		}
	}

	private IndexedRoutePredicateHandlerMapping indexedMapping() {
		return new IndexedRoutePredicateHandlerMapping(this.webHandler, this.routeLocator, new GlobalCorsProperties(),
				new MockEnvironment());
	}

	private static List<LogLine> captured(CapturedOutput output, Runnable action) {
		int start = output.getOut().length();
		action.run();
		List<LogLine> lines = new ArrayList<>();
		for (String line : output.getOut().substring(start).split("\\R")) {
			if (line.startsWith(MARKER + "|")) {
				String[] parts = line.split("\\|", 4);
				lines.add(new LogLine(parts[1], parts[2], parts[3]));
			}
		}
		return lines;
	}

	/**
	 * Removes the logger name and the exchange log prefix ({@code [id] }), which differ
	 * between runs for reasons unrelated to the lookup.
	 */
	private static List<LogLine> normalize(List<LogLine> lines) {
		return lines.stream()
			.map(line -> new LogLine(line.level(), "", line.message().replaceFirst("^\\[[^\\]\\s]+\\] ", "")))
			.toList();
	}

	private static List<String> ids(Flux<Route> routes) {
		List<String> ids = routes.map(Route::getId).collectList().block();
		return (ids != null) ? ids : List.of();
	}

	private static ServerWebExchange request(HttpMethod method, String path) {
		return request(method, path, null);
	}

	private static ServerWebExchange request(HttpMethod method, String path, @Nullable String host) {
		MockServerHttpRequest.BaseBuilder<?> builder = MockServerHttpRequest.method(method, path);
		if (host != null) {
			builder.header(HttpHeaders.HOST, host);
		}
		return MockServerWebExchange.from(builder.build());
	}

	/**
	 * Route table in the shape built by RouteDefinitionRouteLocator: And(true, P...).
	 */
	private static List<Route> routeTable() {
		AsyncPredicate<ServerWebExchange> alwaysTrue = AsyncPredicate.from(exchange -> true);
		AsyncPredicate<ServerWebExchange> tenantHost = new HostRoutePredicateFactory()
			.applyAsync(new HostRoutePredicateFactory.Config().setPatterns(List.of("{t}.example.com")));
		MethodRoutePredicateFactory.Config get = new MethodRoutePredicateFactory.Config();
		get.setMethods(HttpMethod.GET);
		AsyncPredicate<ServerWebExchange> getMethod = new MethodRoutePredicateFactory().applyAsync(get);
		return List.of(route("orders", alwaysTrue.and(path("/orders/**"))), route("tenant", alwaysTrue.and(tenantHost)),
				route("users-admin", alwaysTrue.and(path("/users/admin/**"))),
				route("users", alwaysTrue.and(path("/users/**", "/members/**"))),
				route("health", alwaysTrue.and(getMethod)));
	}

	private static AsyncPredicate<ServerWebExchange> path(String... patterns) {
		return new PathRoutePredicateFactory(new WebFluxProperties())
			.applyAsync(new PathRoutePredicateFactory.Config().setPatterns(Arrays.asList(patterns)));
	}

	private static Route route(String id, AsyncPredicate<ServerWebExchange> predicate) {
		return Route.async().id(id).uri("http://localhost").asyncPredicate(predicate).build();
	}

	private record LogLine(String level, String logger, String message) {

	}

}
