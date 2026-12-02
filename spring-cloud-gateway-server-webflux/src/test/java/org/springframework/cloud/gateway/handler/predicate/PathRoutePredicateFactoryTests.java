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

package org.springframework.cloud.gateway.handler.predicate;

import java.net.URI;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Random;
import java.util.Set;
import java.util.function.Predicate;

import org.junit.jupiter.api.Disabled;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import org.springframework.beans.BeansException;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.beans.factory.config.BeanPostProcessor;
import org.springframework.boot.SpringBootConfiguration;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webflux.autoconfigure.WebFluxProperties;
import org.springframework.cloud.gateway.handler.RoutePredicateHandlerMapping;
import org.springframework.cloud.gateway.handler.predicate.PathRoutePredicateFactory.Config;
import org.springframework.cloud.gateway.route.RouteLocator;
import org.springframework.cloud.gateway.route.builder.RouteLocatorBuilder;
import org.springframework.cloud.gateway.test.BaseWebClientTests;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.server.PathContainer;
import org.springframework.mock.http.server.reactive.MockServerHttpRequest;
import org.springframework.mock.web.server.MockServerWebExchange;
import org.springframework.security.web.server.WebFilterChainProxy;
import org.springframework.security.web.server.firewall.StrictServerWebExchangeFirewall;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.web.server.ServerWebExchange;
import org.springframework.web.util.pattern.PathPatternParser;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.boot.test.context.SpringBootTest.WebEnvironment.RANDOM_PORT;

@SpringBootTest(webEnvironment = RANDOM_PORT, properties = "debug=true")
@DirtiesContext
public class PathRoutePredicateFactoryTests extends BaseWebClientTests {

	private static final String[] SOUNDNESS_BASE_PATHS = { "", "", "", "/gateway", "/gateway/", "/api" };

	private static final String[] SOUNDNESS_LITERALS = { "api", "orders", "v1", "gateway" };

	private static final String[] SOUNDNESS_FIXED_PATHS = { "/", "/api/123", "/api/123/", "/api;v=1/123", "/%61pi/123",
			"/api%2Fother/123", "//api/123", "/API/123", "/api%20test/123", "/unknown/123", "/gateway/api/123" };

	private static final String[] SOUNDNESS_PATH_KEYS = { "api", "orders", "v1", "gateway", "unknown", "API", "%61pi",
			"api%2Fother", "api;v=1", "api%20test", "a1", "" };

	private static final String[] SOUNDNESS_PATH_SUFFIXES = { "", "/", "/123", "/123/", "/x", "/123/function" };

	@Test
	public void pathRouteWorks() {
		expectPathRoute("/abc/123/function", "www.path.org", "path_test");
	}

	// FIXME: 5.0.0 trailing slash
	@Disabled
	@Test
	public void trailingSlashReturns404() {
		// since the configuration does not allow the trailing / to match this should fail
		testClient.get()
			.uri("/abc/123/function/")
			.header(HttpHeaders.HOST, "www.path.org")
			.exchange()
			.expectStatus()
			.isNotFound();
	}

	@Test
	public void defaultPathRouteWorks() {
		expectPathRoute("/get", "www.thispathshouldnotmatch.org", "default_path_to_httpbin");
	}

	private void expectPathRoute(String uri, String host, String routeId) {
		testClient.get()
			.uri(uri)
			.header(HttpHeaders.HOST, host)
			.exchange()
			.expectStatus()
			.isOk()
			.expectHeader()
			.valueEquals(HANDLER_MAPPER_HEADER, RoutePredicateHandlerMapping.class.getSimpleName())
			.expectHeader()
			.valueEquals(ROUTE_ID_HEADER, routeId);
	}

	@Test
	public void mulitPathRouteWorks() {
		expectPathRoute("/anything/multi11", "www.pathmulti.org", "path_multi");
		expectPathRoute("/anything/multi22", "www.pathmulti.org", "path_multi");
		expectPathRoute("/anything/multi33", "www.pathmulti.org", "default_path_to_httpbin");
	}

	@Test
	public void mulitPathDslRouteWorks() {
		expectPathRoute("/anything/multidsl1", "www.pathmultidsl.org", "path_multi_dsl");
		expectPathRoute("/anything/multidsl2", "www.pathmultidsl.org", "default_path_to_httpbin");
		expectPathRoute("/anything/multidsl3", "www.pathmultidsl.org", "path_multi_dsl");
	}

	@Test
	// @Disabled
	public void pathRouteWorksWithPercent() {
		testClient.get()
			.uri("/abc/123%/function")
			.header(HttpHeaders.HOST, "www.path.org")
			.exchange()
			.expectStatus()
			.isOk()
			.expectHeader()
			.valueEquals(HANDLER_MAPPER_HEADER, RoutePredicateHandlerMapping.class.getSimpleName())
			.expectHeader()
			.valueEquals(ROUTE_ID_HEADER, "path_test");
	}

	@Test
	public void pathRouteWorksWithRegex() {
		testClient.get()
			.uri("/regex/123")
			.header(HttpHeaders.HOST, "www.pathregex.org")
			.exchange()
			.expectStatus()
			.isOk()
			.expectHeader()
			.valueEquals(HANDLER_MAPPER_HEADER, RoutePredicateHandlerMapping.class.getSimpleName())
			.expectHeader()
			.valueEquals(ROUTE_ID_HEADER, "path_regex");
	}

	@Test
	public void matchOptionalTrailingSeparatorCopiedToMatchTrailingSlash() {
		Config config = new Config().setPatterns(Arrays.asList("patternA", "patternB")).setMatchTrailingSlash(false);
		assertThat(config.isMatchTrailingSlash()).isEqualTo(false);
	}

	@Test
	public void toStringFormat() {
		Config config = new Config().setPatterns(Arrays.asList("patternA", "patternB")).setMatchTrailingSlash(false);
		Predicate predicate = new PathRoutePredicateFactory(new WebFluxProperties()).apply(config);
		assertThat(predicate.toString()).contains("patternA").contains("patternB").contains("false");
	}

	@Test
	public void toStringFormatMatchTrailingSlashTrue() {
		Config config = new Config().setPatterns(Arrays.asList("patternA", "patternB")).setMatchTrailingSlash(true);
		Predicate<ServerWebExchange> predicate = new PathRoutePredicateFactory(new WebFluxProperties()).apply(config);
		assertThat(predicate.toString()).contains("patternA").contains("patternB").contains("true");
	}

	@Test
	public void requiredFirstPathSegmentsForLiteralFirstSegment() {
		assertThat(requiredFirstPathSegments("/api/**")).containsExactly("api");
		assertThat(requiredFirstPathSegments("/api")).containsExactly("api");
		assertThat(requiredFirstPathSegments("/api/")).containsExactly("api");
		assertThat(requiredFirstPathSegments("/orders/{id}")).containsExactly("orders");
		assertThat(requiredFirstPathSegments("/api/{id:\\d+}")).containsExactly("api");
		assertThat(requiredFirstPathSegments("/api/*/x/**")).containsExactly("api");
	}

	@Test
	public void requiredFirstPathSegmentsForMultiplePatterns() {
		assertThat(requiredFirstPathSegments("/api/**", "/orders/{id}")).containsExactlyInAnyOrder("api", "orders");
		assertThat(requiredFirstPathSegments("/api/a", "/api/b")).containsExactly("api");
		assertThat(requiredFirstPathSegments("/api/**", "/{service}/x")).isEmpty();
		assertThat(requiredFirstPathSegments("/a*/x", "/api/**")).isEmpty();
	}

	@ParameterizedTest
	@ValueSource(strings = { "/**", "/", "//api/x", "//api", "/api%20x/**", "/api;v=1/**", "/{service}/x",
			"/{id:[0-9]+}/x", "/{*rest}", "/a*/x", "/a?i/x", "/*", "api/**", "" })
	public void noRequiredFirstPathSegmentsWithoutLiteralFirstSegment(String pattern) {
		assertThat(requiredFirstPathSegments(pattern)).isEmpty();
	}

	@Test
	public void requiredFirstPathSegmentsWithBasePath() {
		WebFluxProperties webFluxProperties = new WebFluxProperties();
		webFluxProperties.setBasePath("/gateway");
		assertThat(requiredFirstPathSegments(new PathRoutePredicateFactory(webFluxProperties), "/api/**"))
			.containsExactly("gateway");
		assertThat(requiredFirstPathSegments(new PathRoutePredicateFactory(webFluxProperties), "api/**"))
			.containsExactly("gateway");
		assertThat(requiredFirstPathSegments(new PathRoutePredicateFactory(webFluxProperties), "/**"))
			.containsExactly("gateway");
	}

	@Test
	public void requiredFirstPathSegmentsWithBasePathTrailingSlash() {
		WebFluxProperties webFluxProperties = new WebFluxProperties();
		webFluxProperties.setBasePath("/gateway/");
		assertThat(requiredFirstPathSegments(new PathRoutePredicateFactory(webFluxProperties), "/api/**"))
			.containsExactly("gateway");
		assertThat(requiredFirstPathSegments(new PathRoutePredicateFactory(webFluxProperties), "api/**"))
			.containsExactly("gateway");
	}

	@Test
	public void noRequiredFirstPathSegmentsWithCaseInsensitiveParser() {
		PathPatternParser parser = new PathPatternParser();
		parser.setCaseSensitive(false);
		PathRoutePredicateFactory factory = new PathRoutePredicateFactory(new WebFluxProperties());
		factory.setPathPatternParser(parser);
		assertThat(requiredFirstPathSegments(factory, "/api/**")).isEmpty();
	}

	@Test
	public void noRequiredFirstPathSegmentsWithCustomPathOptions() {
		PathPatternParser parser = new PathPatternParser();
		parser.setPathOptions(PathContainer.Options.create('/', false));
		PathRoutePredicateFactory factory = new PathRoutePredicateFactory(new WebFluxProperties());
		factory.setPathPatternParser(parser);
		assertThat(requiredFirstPathSegments(factory, "/api/**")).isEmpty();
	}

	@Test
	public void requiredFirstPathSegmentsWithCustomDefaultParser() {
		PathRoutePredicateFactory factory = new PathRoutePredicateFactory(new WebFluxProperties());
		factory.setPathPatternParser(new PathPatternParser());
		assertThat(requiredFirstPathSegments(factory, "/api/**")).containsExactly("api");
	}

	@Test
	public void requiredFirstPathSegmentsComputedOnce() {
		PathRoutePredicateFactory factory = new PathRoutePredicateFactory(new WebFluxProperties());
		Predicate<ServerWebExchange> predicate = factory
			.apply(new Config().setPatterns(Arrays.asList("/api/**", "/orders/{id}")));
		FirstPathSegmentConstraint constraint = (FirstPathSegmentConstraint) predicate;
		Set<String> segments = constraint.getRequiredFirstPathSegments();
		assertThat(constraint.getRequiredFirstPathSegments()).isSameAs(segments);
		assertThat(segments).containsExactlyInAnyOrder("api", "orders");
	}

	/**
	 * Property 1: whenever a Path predicate matches, the request key (decoded value of
	 * the first path segment) is in the declared set, or the declared set is empty.
	 * <p>
	 * <b>Validates: Requirements 3.5, 12.2, 12.3</b>
	 */
	@Test
	@DisplayName("Feature: route-index, Property 1: Path key soundness")
	public void pathKeySoundness() {
		long seed = System.nanoTime();
		Random random = new Random(seed);
		int matches = 0;
		for (int iteration = 0; iteration < 200; iteration++) {
			String basePath = SOUNDNESS_BASE_PATHS[random.nextInt(SOUNDNESS_BASE_PATHS.length)];
			int parserVariant = random.nextInt(6);
			List<String> patterns = new ArrayList<>();
			int patternCount = 1 + random.nextInt(3);
			for (int i = 0; i < patternCount; i++) {
				patterns.add(randomPattern(random));
			}

			WebFluxProperties webFluxProperties = new WebFluxProperties();
			webFluxProperties.setBasePath(basePath);
			PathRoutePredicateFactory factory = new PathRoutePredicateFactory(webFluxProperties);
			if (parserVariant == 0) {
				PathPatternParser parser = new PathPatternParser();
				parser.setCaseSensitive(false);
				factory.setPathPatternParser(parser);
			}
			else if (parserVariant == 1) {
				PathPatternParser parser = new PathPatternParser();
				parser.setPathOptions(PathContainer.Options.create('/', false));
				factory.setPathPatternParser(parser);
			}
			Predicate<ServerWebExchange> predicate = factory.apply(new Config().setPatterns(patterns));
			Set<String> declared = ((FirstPathSegmentConstraint) predicate).getRequiredFirstPathSegments();
			String context = "seed=" + seed + ", iteration=" + iteration + ", basePath=" + basePath + ", parserVariant="
					+ parserVariant + ", patterns=" + patterns + ", declared=" + declared;

			if (parserVariant <= 1) {
				assertThat(declared).as(context).isEmpty();
			}

			List<String> paths = new ArrayList<>(Arrays.asList(SOUNDNESS_FIXED_PATHS));
			for (String key : declared) {
				paths.add("/" + key + "/123");
			}
			for (int i = 0; i < 10; i++) {
				paths.add(randomPath(random, declared));
			}
			for (String path : paths) {
				ServerWebExchange exchange = MockServerWebExchange
					.from(MockServerHttpRequest.method(HttpMethod.GET, URI.create("http://localhost" + path)).build());
				String requestKey = requestKey(exchange);
				if (predicate.test(exchange)) {
					matches++;
					if (!declared.isEmpty()) {
						assertThat(declared).as(context + ", path=" + path + ", requestKey=" + requestKey)
							.contains(requestKey);
					}
				}
			}
		}
		// guard against a generator that never produces a match
		assertThat(matches).as("seed=" + seed).isPositive();
	}

	private static String randomPattern(Random random) {
		String literal = SOUNDNESS_LITERALS[random.nextInt(SOUNDNESS_LITERALS.length)];
		return switch (random.nextInt(14)) {
			case 0 -> "/" + literal + "/**";
			case 1 -> "/" + literal;
			case 2 -> "/" + literal + "/";
			case 3 -> "/" + literal + "/{id}";
			case 4 -> "/" + literal + "/{id:\\d+}";
			case 5 -> "/" + literal + "/*/x";
			case 6 -> "/{service}/**";
			case 7 -> "/a*/x";
			case 8 -> "/**";
			case 9 -> "/{segment:[a-z]+}/123";
			case 10 -> "/{*rest}";
			case 11 -> "/ap?/123";
			case 12 -> literal + "/**";
			default -> "/";
		};
	}

	private static String randomPath(Random random, Set<String> declared) {
		String key;
		if (!declared.isEmpty() && random.nextBoolean()) {
			List<String> keys = new ArrayList<>(declared);
			key = keys.get(random.nextInt(keys.size()));
		}
		else {
			key = SOUNDNESS_PATH_KEYS[random.nextInt(SOUNDNESS_PATH_KEYS.length)];
		}
		String prefix = switch (random.nextInt(6)) {
			case 0 -> "/gateway";
			case 1 -> "/api";
			case 2 -> "/";
			default -> "";
		};
		return prefix + "/" + key + SOUNDNESS_PATH_SUFFIXES[random.nextInt(SOUNDNESS_PATH_SUFFIXES.length)];
	}

	/**
	 * Request key as derived by the indexed handler mapping: decoded value of the first
	 * path segment of the raw request path, or {@code ""} if there is none.
	 */
	private static String requestKey(ServerWebExchange exchange) {
		for (PathContainer.Element element : PathContainer.parsePath(exchange.getRequest().getURI().getRawPath())
			.elements()) {
			if (element instanceof PathContainer.PathSegment segment) {
				return segment.valueToMatch();
			}
		}
		return "";
	}

	private static Set<String> requiredFirstPathSegments(String... patterns) {
		return requiredFirstPathSegments(new PathRoutePredicateFactory(new WebFluxProperties()), patterns);
	}

	private static Set<String> requiredFirstPathSegments(PathRoutePredicateFactory factory, String... patterns) {
		Predicate<ServerWebExchange> predicate = factory.apply(new Config().setPatterns(Arrays.asList(patterns)));
		assertThat(predicate).isInstanceOf(FirstPathSegmentConstraint.class);
		return ((FirstPathSegmentConstraint) predicate).getRequiredFirstPathSegments();
	}

	@EnableAutoConfiguration
	@SpringBootConfiguration
	@Import(DefaultTestConfig.class)
	public static class TestConfig {

		@Value("${test.uri}")
		String uri;

		// TODO: move to bean of StrictServerWebExchangeFirewall
		@Bean
		public BeanPostProcessor firewallPostProcessor() {
			return new BeanPostProcessor() {
				@Override
				public Object postProcessBeforeInitialization(Object bean, String beanName) throws BeansException {
					if (bean instanceof WebFilterChainProxy webFilterChainProxy) {
						StrictServerWebExchangeFirewall firewall = new StrictServerWebExchangeFirewall();
						firewall.setAllowUrlEncodedPercent(true);
						webFilterChainProxy.setFirewall(firewall);
					}
					return bean;
				}
			};
		}

		@Bean
		public RouteLocator testRouteLocator(RouteLocatorBuilder builder) {
			return builder.routes()
				.route("path_multi_dsl",
						r -> r.host("**.pathmultidsl.org")
							.and()
							.path(false, "/anything/multidsl1", "/anything/multidsl3")
							.filters(f -> f.prefixPath("/httpbin"))
							.uri(uri))
				.build();
		}

	}

}
