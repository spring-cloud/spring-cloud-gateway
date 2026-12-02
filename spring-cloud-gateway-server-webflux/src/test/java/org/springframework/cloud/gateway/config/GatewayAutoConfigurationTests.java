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

package org.springframework.cloud.gateway.config;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Random;
import java.util.concurrent.atomic.AtomicBoolean;

import javax.net.ssl.TrustManagerFactory;

import io.netty.channel.ChannelOption;
import io.netty.handler.ssl.SslContextBuilder;
import io.netty.handler.ssl.util.InsecureTrustManagerFactory;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;
import reactor.netty.http.HttpProtocol;
import reactor.netty.http.client.HttpClient;
import reactor.netty.http.client.HttpClientConfig;
import reactor.netty.http.client.WebsocketClientSpec;
import reactor.netty.http.server.WebsocketServerSpec;
import reactor.netty.resources.ConnectionProvider;
import reactor.netty.tcp.SslProvider;
import reactor.netty.transport.ProxyProvider;

import org.springframework.aot.hint.RuntimeHints;
import org.springframework.aot.hint.TypeReference;
import org.springframework.aot.test.generate.TestGenerationContext;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.SpringBootConfiguration;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.autoconfigure.AutoConfigureBefore;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.autoconfigure.ssl.SslBundleRegistrar;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.micrometer.metrics.autoconfigure.MetricsAutoConfiguration;
import org.springframework.boot.micrometer.metrics.autoconfigure.export.simple.SimpleMetricsExportAutoConfiguration;
import org.springframework.boot.security.autoconfigure.web.reactive.ReactiveWebSecurityAutoConfiguration;
import org.springframework.boot.security.oauth2.client.autoconfigure.reactive.ReactiveOAuth2ClientAutoConfiguration;
import org.springframework.boot.ssl.DefaultSslBundleRegistry;
import org.springframework.boot.ssl.SslBundles;
import org.springframework.boot.test.context.assertj.AssertableReactiveWebApplicationContext;
import org.springframework.boot.test.context.runner.ReactiveWebApplicationContextRunner;
import org.springframework.boot.test.util.TestPropertyValues;
import org.springframework.boot.web.context.reactive.GenericReactiveWebApplicationContext;
import org.springframework.boot.web.server.autoconfigure.ServerProperties;
import org.springframework.boot.webflux.autoconfigure.WebFluxAutoConfiguration;
import org.springframework.cloud.gateway.actuate.GatewayControllerEndpoint;
import org.springframework.cloud.gateway.actuate.GatewayLegacyControllerEndpoint;
import org.springframework.cloud.gateway.config.GatewayAutoConfigurationTests.CustomHttpClientFactory.CustomSslConfigurer;
import org.springframework.cloud.gateway.config.HttpClientProperties.Pool.LeasingStrategy;
import org.springframework.cloud.gateway.filter.cors.CorsGatewayFilterApplicationListener;
import org.springframework.cloud.gateway.filter.factory.TokenRelayGatewayFilterFactory;
import org.springframework.cloud.gateway.filter.headers.ForwardedHeadersFilter;
import org.springframework.cloud.gateway.filter.headers.GRPCRequestHeadersFilter;
import org.springframework.cloud.gateway.filter.headers.GRPCResponseHeadersFilter;
import org.springframework.cloud.gateway.filter.headers.RemoveForwardedHeadersFilter;
import org.springframework.cloud.gateway.filter.headers.RemoveXForwardedHeadersFilter;
import org.springframework.cloud.gateway.filter.headers.XForwardedHeadersFilter;
import org.springframework.cloud.gateway.handler.FilteringWebHandler;
import org.springframework.cloud.gateway.handler.IndexedRoutePredicateHandlerMapping;
import org.springframework.cloud.gateway.handler.RoutePredicateHandlerMapping;
import org.springframework.cloud.gateway.route.RouteLocator;
import org.springframework.cloud.gateway.route.builder.GatewayFilterSpec;
import org.springframework.cloud.gateway.route.builder.RouteLocatorBuilder;
import org.springframework.context.ApplicationContextInitializer;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Primary;
import org.springframework.context.aot.ApplicationContextAotGenerator;
import org.springframework.context.support.AbstractApplicationContext;
import org.springframework.context.support.GenericApplicationContext;
import org.springframework.core.env.Environment;
import org.springframework.core.test.tools.CompileWithForkedClassLoader;
import org.springframework.core.test.tools.TestCompiler;
import org.springframework.javapoet.ClassName;
import org.springframework.security.oauth2.client.ReactiveOAuth2AuthorizedClientManager;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.web.filter.reactive.HiddenHttpMethodFilter;
import org.springframework.web.reactive.socket.client.ReactorNettyWebSocketClient;
import org.springframework.web.reactive.socket.server.upgrade.ReactorNettyRequestUpgradeStrategy;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.aot.hint.predicate.RuntimeHintsPredicates.reflection;

public class GatewayAutoConfigurationTests {

	private static final String ROUTE_INDEX_ENABLED = "spring.cloud.gateway.server.webflux.route-index-enabled";

	/**
	 * Values of the route index property that leave the index disabled; {@code null}
	 * means the property is absent.
	 */
	private static final String[] DEFAULT_OFF_VALUES = { null, "false", "FALSE", "False", " false" };

	@Test
	public void noHiddenHttpMethodFilter() {
		try (ConfigurableApplicationContext ctx = SpringApplication.run(Config.class, "--spring.jmx.enabled=false",
				"--server.port=0")) {
			assertThat(ctx.getEnvironment().getProperty("spring.webflux.hiddenmethod.filter.enabled"))
				.isEqualTo("false");
			assertThat(ctx.getBeanNamesForType(HiddenHttpMethodFilter.class)).isEmpty();
		}
	}

	@Test
	public void nettyHttpClientDefaults() {
		new ReactiveWebApplicationContextRunner()
			.withConfiguration(AutoConfigurations.of(WebFluxAutoConfiguration.class, MetricsAutoConfiguration.class,
					SimpleMetricsExportAutoConfiguration.class, GatewayAutoConfiguration.class,
					ServerPropertiesConfig.class))
			.withPropertyValues("debug=true")
			.run(context -> {
				assertThat(context).hasSingleBean(HttpClient.class);
				HttpClient httpClient = context.getBean(HttpClient.class);
				CustomHttpClientFactory factory = context.getBean(CustomHttpClientFactory.class);

				assertThat(factory.connectionProvider).isNotNull();
				assertThat(factory.connectionProvider.maxConnections()).isEqualTo(Integer.MAX_VALUE); // elastic

				assertThat(factory.proxyProvider).isNull();
				assertThat(factory.isSslConfigured()).isFalse();

				assertThat(httpClient.configuration().isAcceptGzip()).isFalse();
				assertThat(httpClient.configuration().loggingHandler()).isNull();
				assertThat(httpClient.configuration().options())
					.doesNotContainKey(ChannelOption.CONNECT_TIMEOUT_MILLIS);
			});
	}

	@Test
	public void nettyHttpClientConfigured() {
		new ReactiveWebApplicationContextRunner()
			.withClassLoader(new org.springframework.boot.test.context.FilteredClassLoader(
					org.springframework.cloud.gateway.test.TestEnableWebfluxSecurityAutoConfiguration.class))
			.withConfiguration(AutoConfigurations.of(WebFluxAutoConfiguration.class, MetricsAutoConfiguration.class,
					SimpleMetricsExportAutoConfiguration.class, GatewayAutoConfiguration.class,
					HttpClientCustomizedConfig.class, ServerPropertiesConfig.class))
			.withPropertyValues("spring.cloud.gateway.server.webflux.httpclient.ssl.use-insecure-trust-manager=true",
					"spring.cloud.gateway.server.webflux.httpclient.ssl.ssl-bundle=mybundle",
					"spring.cloud.gateway.server.webflux.httpclient.connect-timeout=10",
					"spring.cloud.gateway.server.webflux.httpclient.response-timeout=10s",
					"spring.cloud.gateway.server.webflux.httpclient.pool.eviction-interval=10s",
					"spring.cloud.gateway.server.webflux.httpclient.pool.type=fixed",
					"spring.cloud.gateway.server.webflux.httpclient.pool.metrics=true",
					"spring.cloud.gateway.server.webflux.httpclient.pool.leasing-strategy=lifo",
					"spring.cloud.gateway.server.webflux.httpclient.compression=true",
					"spring.cloud.gateway.server.webflux.httpclient.wiretap=true",
					// greater than integer max value
					"spring.cloud.gateway.server.webflux.httpclient.max-initial-line-length=2147483647",
					"spring.cloud.gateway.server.webflux.httpclient.proxy.host=myhost",
					"spring.cloud.gateway.server.webflux.httpclient.websocket.max-frame-payload-length=1024")
			.run(context -> {
				assertThat(context).hasSingleBean(HttpClient.class);
				HttpClient httpClient = context.getBean(HttpClient.class);
				CustomHttpClientFactory factory = context.getBean(CustomHttpClientFactory.class);
				HttpClientProperties properties = context.getBean(HttpClientProperties.class);
				assertThat(properties.getMaxInitialLineLength().toBytes()).isLessThanOrEqualTo(Integer.MAX_VALUE);
				assertThat(properties.isCompression()).isEqualTo(true);
				assertThat(properties.getPool().getEvictionInterval()).hasSeconds(10);
				assertThat(properties.getPool().isMetrics()).isEqualTo(true);
				assertThat(properties.getPool().getLeasingStrategy()).isEqualTo(LeasingStrategy.LIFO);
				assertThat(properties.getSsl().getSslBundle()).isEqualTo("mybundle");

				assertThat(httpClient.configuration().isAcceptGzip()).isTrue();
				assertThat(httpClient.configuration().loggingHandler()).isNotNull();
				assertThat(httpClient.configuration().options()).containsKey(ChannelOption.CONNECT_TIMEOUT_MILLIS);
				assertThat(httpClient.configuration().options().get(ChannelOption.CONNECT_TIMEOUT_MILLIS))
					.isEqualTo(10);

				assertThat(factory.connectionProvider).isNotNull();
				// fixed pool
				assertThat(factory.connectionProvider.maxConnections())
					.isEqualTo(ConnectionProvider.DEFAULT_POOL_MAX_CONNECTIONS);

				assertThat(factory.proxyProvider).isNotNull();
				assertThat(factory.proxyProvider.build().getAddress().get().getHostName()).isEqualTo("myhost");

				assertThat(factory.isSslConfigured()).isTrue();
				assertThat(factory.isInsecureTrustManagerSet()).isTrue();

				assertThat(context).hasSingleBean(ReactorNettyRequestUpgradeStrategy.class);
				ReactorNettyRequestUpgradeStrategy upgradeStrategy = context
					.getBean(ReactorNettyRequestUpgradeStrategy.class);
				assertThat(upgradeStrategy.getWebsocketServerSpec().maxFramePayloadLength()).isEqualTo(1024);
				assertThat(upgradeStrategy.getWebsocketServerSpec().handlePing()).isTrue();
				assertThat(context).hasSingleBean(ReactorNettyWebSocketClient.class);
				ReactorNettyWebSocketClient webSocketClient = context.getBean(ReactorNettyWebSocketClient.class);
				assertThat(webSocketClient.getWebsocketClientSpec().maxFramePayloadLength()).isEqualTo(1024);
				HttpClientCustomizedConfig config = context.getBean(HttpClientCustomizedConfig.class);
				assertThat(config.called.get()).isTrue();
			});
	}

	@Test
	public void verboseActuatorEnabledByDefault() {
		try (ConfigurableApplicationContext ctx = SpringApplication.run(Config.class, "--spring.jmx.enabled=false",
				"--server.port=0", "--management.endpoint.gateway.enabled=true")) {
			assertThat(ctx.getBeanNamesForType(GatewayControllerEndpoint.class)).hasSize(1);
			assertThat(ctx.getBeanNamesForType(GatewayLegacyControllerEndpoint.class)).isEmpty();
		}
	}

	@Test
	public void verboseActuatorDisabled() {
		try (ConfigurableApplicationContext ctx = SpringApplication.run(Config.class, "--spring.jmx.enabled=false",
				"--server.port=0", "--spring.cloud.gateway.server.webflux.actuator.verbose.enabled=false",
				"--management.endpoint.gateway.enabled=true")) {
			assertThat(ctx.getBeanNamesForType(GatewayLegacyControllerEndpoint.class)).hasSize(1);
		}
	}

	@Test
	public void tokenRelayBeansAreCreated() {
		new ReactiveWebApplicationContextRunner()
			.withConfiguration(AutoConfigurations.of(ReactiveWebSecurityAutoConfiguration.class,
					ReactiveOAuth2ClientAutoConfiguration.class,
					GatewayAutoConfiguration.TokenRelayConfiguration.class))
			.withPropertyValues(
					"spring.security.oauth2.client.provider[testprovider].authorization-uri=http://localhost",
					"spring.security.oauth2.client.provider[testprovider].token-uri=http://localhost/token",
					"spring.security.oauth2.client.registration[test].provider=testprovider",
					"spring.security.oauth2.client.registration[test].authorization-grant-type=authorization_code",
					"spring.security.oauth2.client.registration[test].redirect-uri=http://localhost/redirect",
					"spring.security.oauth2.client.registration[test].client-id=login-client")
			.run(context -> {
				assertThat(context).hasSingleBean(ReactiveOAuth2AuthorizedClientManager.class)
					.hasSingleBean(TokenRelayGatewayFilterFactory.class);
			});
	}

	@Test
	public void reactiveOAuth2AuthorizedClientManagerBacksOffForCustomBean() {
		new ReactiveWebApplicationContextRunner()
			.withConfiguration(AutoConfigurations.of(ReactiveWebSecurityAutoConfiguration.class,
					ReactiveOAuth2ClientAutoConfiguration.class))
			.withUserConfiguration(TestReactiveOAuth2AuthorizedClientManagerConfig.class)
			.withPropertyValues(
					"spring.security.oauth2.client.provider[testprovider].authorization-uri=http://localhost",
					"spring.security.oauth2.client.provider[testprovider].token-uri=http://localhost/token",
					"spring.security.oauth2.client.registration[test].provider=testprovider",
					"spring.security.oauth2.client.registration[test].authorization-grant-type=authorization_code",
					"spring.security.oauth2.client.registration[test].redirect-uri=http://localhost/redirect",
					"spring.security.oauth2.client.registration[test].client-id=login-client")
			.run(context -> {
				assertThat(context).hasSingleBean(ReactiveOAuth2AuthorizedClientManager.class)
					.hasBean("myReactiveOAuth2AuthorizedClientManager");
			});
	}

	@Test
	public void noTokenRelayFilter() {
		assertThatThrownBy(() -> {
			try (ConfigurableApplicationContext ctx = SpringApplication.run(RouteLocatorBuilderConfig.class,
					"--spring.jmx.enabled=false",
					"--spring.cloud.gateway.server.webflux.filter.token-relay.enabled=false",
					"--spring.security.oauth2.client.provider[testprovider].authorization-uri=http://localhost",
					"--spring.security.oauth2.client.provider[testprovider].token-uri=http://localhost/token",
					"--spring.security.oauth2.client.registration[test].provider=testprovider",
					"--spring.security.oauth2.client.registration[test].authorization-grant-type=authorization_code",
					"--spring.security.oauth2.client.registration[test].redirect-uri=http://localhost/redirect",
					"--spring.security.oauth2.client.registration[test].client-id=login-client", "--server.port=0",
					"--spring.cloud.gateway.actuator.verbose.enabled=false")) {
				assertThat(ctx.getBeanNamesForType(GatewayLegacyControllerEndpoint.class)).hasSize(1);
			}
		}).hasRootCauseInstanceOf(IllegalStateException.class)
			.hasMessageContaining("No TokenRelayGatewayFilterFactory bean was found. Did you include");
	}

	@Test // gh-2159
	public void reactorNettyRequestUpgradeStrategyWebSocketSpecBuilderIsUniquePerRequest()
			throws NoSuchMethodException, InvocationTargetException, IllegalAccessException {
		ReactorNettyRequestUpgradeStrategy strategy = new GatewayAutoConfiguration.NettyConfiguration()
			.reactorNettyRequestUpgradeStrategy(new HttpClientProperties());

		// Method "buildSpec" was introduced for Tests, but has only default visiblity
		Method buildSpec = ReactorNettyRequestUpgradeStrategy.class.getDeclaredMethod("buildSpec", String.class);
		buildSpec.setAccessible(true);
		WebsocketServerSpec spec1 = (WebsocketServerSpec) buildSpec.invoke(strategy, "p1");
		WebsocketServerSpec spec2 = strategy.getWebsocketServerSpec();

		assertThat(spec1.protocols()).isEqualTo("p1");
		assertThat(spec2.protocols()).isNull();
	}

	@Test // gh-2215
	public void webSocketClientSpecBuilderIsUniquePerReactorNettyWebSocketClient()
			throws NoSuchMethodException, InvocationTargetException, IllegalAccessException {
		ReactorNettyWebSocketClient websocketClient = new GatewayAutoConfiguration.NettyConfiguration()
			.reactorNettyWebSocketClient(new HttpClientProperties(), HttpClient.create());

		// Method "buildWebSocketClientSpec" has only private visibility
		Method buildSpec = ReactorNettyWebSocketClient.class.getDeclaredMethod("buildWebSocketClientSpec",
				String.class);
		buildSpec.setAccessible(true);
		WebsocketClientSpec spec1 = (WebsocketClientSpec) buildSpec.invoke(websocketClient, "p1");
		WebsocketClientSpec spec2 = websocketClient.getWebsocketClientSpec();

		assertThat(spec1.protocols()).isEqualTo("p1");
		// Protocols should not be cached between requests:
		assertThat(spec2.protocols()).isNull();
	}

	@Test
	public void gRPCFiltersConfiguredWhenHTTP2Enabled() {
		new ReactiveWebApplicationContextRunner()
			.withConfiguration(AutoConfigurations.of(WebFluxAutoConfiguration.class, MetricsAutoConfiguration.class,
					SimpleMetricsExportAutoConfiguration.class, GatewayAutoConfiguration.class,
					HttpClientCustomizedConfig.class, ServerPropertiesConfig.class))
			.withPropertyValues("server.http2.enabled=true")
			.run(context -> {
				assertThat(context).hasSingleBean(GRPCRequestHeadersFilter.class)
					.hasSingleBean(GRPCResponseHeadersFilter.class);
				HttpClient httpClient = context.getBean(HttpClient.class);
				assertThat(httpClient.configuration().protocols()).contains(HttpProtocol.HTTP11, HttpProtocol.H2);
			});
	}

	@Test
	public void gRPCFiltersNotConfiguredWhenHTTP2Disabled() {
		new ReactiveWebApplicationContextRunner()
			.withConfiguration(AutoConfigurations.of(WebFluxAutoConfiguration.class, MetricsAutoConfiguration.class,
					SimpleMetricsExportAutoConfiguration.class, GatewayAutoConfiguration.class,
					HttpClientCustomizedConfig.class, ServerPropertiesConfig.class))
			.withPropertyValues("server.http2.enabled=false")
			.run(context -> {
				assertThat(context).doesNotHaveBean(GRPCRequestHeadersFilter.class)
					.doesNotHaveBean(GRPCResponseHeadersFilter.class);
			});
	}

	@Test
	public void insecureTrustManagerNotEnabledByDefaultWhenHTTP2Enabled() {
		new ReactiveWebApplicationContextRunner()
			.withConfiguration(AutoConfigurations.of(WebFluxAutoConfiguration.class, MetricsAutoConfiguration.class,
					SimpleMetricsExportAutoConfiguration.class, GatewayAutoConfiguration.class,
					HttpClientCustomizedConfig.class, ServerPropertiesConfig.class))
			.withPropertyValues("server.http2.enabled=true")
			.run(context -> {
				assertThat(context).hasSingleBean(HttpClient.class);
				CustomHttpClientFactory factory = context.getBean(CustomHttpClientFactory.class);
				assertThat(factory.isInsecureTrustManagerSet()).isFalse();
			});
	}

	@Test
	public void customHttpClientWorks() {
		new ReactiveWebApplicationContextRunner()
			.withConfiguration(AutoConfigurations.of(WebFluxAutoConfiguration.class, MetricsAutoConfiguration.class,
					SimpleMetricsExportAutoConfiguration.class, GatewayAutoConfiguration.class,
					HttpClientCustomizedConfig.class, CustomHttpClientConfig.class))
			.run(context -> {
				assertThat(context).hasSingleBean(HttpClient.class);
				HttpClient httpClient = context.getBean(HttpClient.class);
				assertThat(httpClient).isInstanceOf(CustomHttpClient.class);
			});
	}

	@Test
	public void forwardedHeaderFiltersNotEnabledByDefault() {
		new ReactiveWebApplicationContextRunner()
			.withConfiguration(AutoConfigurations.of(WebFluxAutoConfiguration.class, MetricsAutoConfiguration.class,
					SimpleMetricsExportAutoConfiguration.class, GatewayAutoConfiguration.class,
					ServerPropertiesConfig.class))
			.run(context -> {
				assertThat(context).doesNotHaveBean(XForwardedHeadersFilter.class)
					.doesNotHaveBean(ForwardedHeadersFilter.class)
					.hasSingleBean(RemoveXForwardedHeadersFilter.class)
					.hasSingleBean(RemoveForwardedHeadersFilter.class);
			});
	}

	@Test
	public void forwardedHeaderFiltersEnabledWithProperties() {
		new ReactiveWebApplicationContextRunner()
			.withConfiguration(AutoConfigurations.of(WebFluxAutoConfiguration.class, MetricsAutoConfiguration.class,
					SimpleMetricsExportAutoConfiguration.class, GatewayAutoConfiguration.class,
					ServerPropertiesConfig.class))
			.withPropertyValues("spring.cloud.gateway.server.webflux.forwarded.enabled=true",
					"spring.cloud.gateway.server.webflux.x-forwarded.enabled=true",
					"spring.cloud.gateway.server.webflux.trusted-proxies=.*")
			.run(context -> {
				assertThat(context).hasSingleBean(XForwardedHeadersFilter.class)
					.hasSingleBean(ForwardedHeadersFilter.class)
					.doesNotHaveBean(RemoveXForwardedHeadersFilter.class)
					.doesNotHaveBean(RemoveForwardedHeadersFilter.class);
			});
	}

	@Test
	public void routeIndexDisabledByDefault() {
		gatewayContextRunner().run(GatewayAutoConfigurationTests::assertLinearRoutePredicateHandlerMapping);
	}

	@Test
	public void routeIndexDisabledWhenPropertyFalse() {
		gatewayContextRunner().withPropertyValues(ROUTE_INDEX_ENABLED + "=false")
			.run(GatewayAutoConfigurationTests::assertLinearRoutePredicateHandlerMapping);
	}

	@Test
	public void routeIndexEnabledWhenPropertyTrue() {
		gatewayContextRunner().withPropertyValues(ROUTE_INDEX_ENABLED + "=true").run(context -> {
			assertThat(context).hasSingleBean(RoutePredicateHandlerMapping.class);
			RoutePredicateHandlerMapping mapping = context.getBean(RoutePredicateHandlerMapping.class);
			assertThat(mapping).isExactlyInstanceOf(IndexedRoutePredicateHandlerMapping.class);
			// registered by ApplicationListenerDetector from the bean instance
			assertIsApplicationListener((AbstractApplicationContext) context.getSourceApplicationContext(), mapping);
		});
	}

	@Test
	public void routeIndexEnabledCorsListenerUsesIndexedMapping() {
		gatewayContextRunner().withPropertyValues(ROUTE_INDEX_ENABLED + "=true").run(context -> {
			assertThat(context).hasSingleBean(CorsGatewayFilterApplicationListener.class);
			RoutePredicateHandlerMapping mapping = context.getBean(RoutePredicateHandlerMapping.class);
			CorsGatewayFilterApplicationListener corsListener = context
				.getBean(CorsGatewayFilterApplicationListener.class);
			assertThat(ReflectionTestUtils.getField(corsListener, "routePredicateHandlerMapping")).isSameAs(mapping)
				.isInstanceOf(IndexedRoutePredicateHandlerMapping.class);
		});
	}

	@ParameterizedTest
	@NullSource
	@ValueSource(strings = { "false", "true" })
	public void userDefinedRoutePredicateHandlerMappingWins(String routeIndexEnabled) {
		ReactiveWebApplicationContextRunner contextRunner = gatewayContextRunner()
			.withUserConfiguration(CustomRoutePredicateHandlerMappingConfig.class);
		if (routeIndexEnabled != null) {
			contextRunner = contextRunner.withPropertyValues(ROUTE_INDEX_ENABLED + "=" + routeIndexEnabled);
		}
		contextRunner.run(context -> {
			assertThat(context).hasSingleBean(RoutePredicateHandlerMapping.class);
			assertThat(context.getBean(RoutePredicateHandlerMapping.class))
				.isSameAs(context.getBean("customRoutePredicateHandlerMapping"))
				.isExactlyInstanceOf(CustomRoutePredicateHandlerMapping.class);
		});
	}

	@Test
	@CompileWithForkedClassLoader
	public void routeIndexEnabledWorksWithAotWithoutReflectionHints() {
		gatewayContextRunner().withPropertyValues(ROUTE_INDEX_ENABLED + "=true").prepare(context -> {
			TestGenerationContext generationContext = new TestGenerationContext(GatewayAutoConfigurationTests.class);
			ClassName initializerClassName = new ApplicationContextAotGenerator().processAheadOfTime(
					(GenericApplicationContext) context.getSourceApplicationContext(), generationContext);
			generationContext.writeGeneratedContent();

			RuntimeHints hints = generationContext.getRuntimeHints();
			assertThat(reflection().onType(IndexedRoutePredicateHandlerMapping.class)).rejects(hints);
			assertThat(reflection().onType(TypeReference.of("org.springframework.cloud.gateway.handler.RouteIndex")))
				.rejects(hints);

			TestCompiler.forSystem().with(generationContext).compile(compiled -> {
				try (GenericReactiveWebApplicationContext aotContext = new GenericReactiveWebApplicationContext()) {
					TestPropertyValues.of(ROUTE_INDEX_ENABLED + "=true").applyTo(aotContext);
					@SuppressWarnings("unchecked")
					ApplicationContextInitializer<GenericApplicationContext> initializer = compiled
						.getInstance(ApplicationContextInitializer.class, initializerClassName.toString());
					initializer.initialize(aotContext);
					aotContext.refresh();
					RoutePredicateHandlerMapping mapping = aotContext.getBean(RoutePredicateHandlerMapping.class);
					assertThat(mapping).isExactlyInstanceOf(IndexedRoutePredicateHandlerMapping.class);
					assertIsApplicationListener(aotContext, mapping);
				}
			});
		});
	}

	// Property 5: default-off identity

	@Test
	@DisplayName("Feature: route-index, Property 5: Default-off identity")
	public void defaultOffIdentity() {
		long seed = System.nanoTime();
		Random random = new Random(seed);
		ReactiveWebApplicationContextRunner contextRunner = gatewayContextRunner();
		for (int iteration = 0; iteration < 100; iteration++) {
			List<String> properties = defaultOffProperties(random);
			String description = "seed=" + seed + ", iteration=" + iteration + ", properties=" + properties;
			contextRunner.withPropertyValues(properties.toArray(String[]::new)).run(context -> {
				assertThat(context).as(description).hasNotFailed();
				assertThat(context).as(description).hasSingleBean(RoutePredicateHandlerMapping.class);
				RoutePredicateHandlerMapping mapping = context.getBean(RoutePredicateHandlerMapping.class);
				assertThat(mapping.getClass()).as(description).isSameAs(RoutePredicateHandlerMapping.class);
				assertThat(context.getBean(GatewayProperties.class).isRouteIndexEnabled()).as(description).isFalse();
			});
		}
	}

	/**
	 * Generates properties that leave the route index disabled: the route index property
	 * absent or a {@code false} spelling, combined with unrelated gateway properties that
	 * keep the context startable.
	 */
	private static List<String> defaultOffProperties(Random random) {
		String prefix = GatewayProperties.PREFIX;
		List<String> properties = new ArrayList<>();
		String routeIndexEnabled = DEFAULT_OFF_VALUES[random.nextInt(DEFAULT_OFF_VALUES.length)];
		if (routeIndexEnabled != null) {
			properties.add(ROUTE_INDEX_ENABLED + "=" + routeIndexEnabled);
		}
		if (random.nextBoolean()) {
			properties.add(prefix + ".route-filter-cache-enabled=" + random.nextBoolean());
		}
		if (random.nextBoolean()) {
			properties.add(prefix + ".handler-mapping.order=" + (random.nextInt(21) - 10));
		}
		if (random.nextBoolean()) {
			properties.add(prefix + ".fail-on-route-definition-error=" + random.nextBoolean());
		}
		int routeCount = random.nextInt(4);
		for (int i = 0; i < routeCount; i++) {
			properties.add(prefix + ".routes[" + i + "].id=route" + i);
			properties.add(prefix + ".routes[" + i + "].uri=https://example.org");
			properties.add(prefix + ".routes[" + i + "].predicates[0]=Path=/x" + i + "/**");
		}
		Collections.shuffle(properties, random);
		return properties;
	}

	/**
	 * Returns a runner with the auto-configurations needed to create the gateway's
	 * {@link RoutePredicateHandlerMapping}.
	 * @return the context runner
	 */
	static ReactiveWebApplicationContextRunner gatewayContextRunner() {
		return new ReactiveWebApplicationContextRunner()
			.withConfiguration(AutoConfigurations.of(WebFluxAutoConfiguration.class, MetricsAutoConfiguration.class,
					SimpleMetricsExportAutoConfiguration.class, GatewayAutoConfiguration.class,
					ServerPropertiesConfig.class));
	}

	private static void assertLinearRoutePredicateHandlerMapping(AssertableReactiveWebApplicationContext context) {
		assertThat(context).hasSingleBean(RoutePredicateHandlerMapping.class);
		assertThat(context.getBean(RoutePredicateHandlerMapping.class))
			.isExactlyInstanceOf(RoutePredicateHandlerMapping.class);
	}

	private static void assertIsApplicationListener(AbstractApplicationContext context, Object bean) {
		assertThat(context.getApplicationListeners()).anySatisfy(listener -> assertThat(listener).isSameAs(bean));
	}

	@Configuration
	@EnableConfigurationProperties(ServerProperties.class)
	@AutoConfigureBefore(GatewayAutoConfiguration.class)
	protected static class ServerPropertiesConfig {

		@Bean
		@Primary
		CustomHttpClientFactory customHttpClientFactory(HttpClientProperties properties,
				ServerProperties serverProperties, List<HttpClientCustomizer> customizers,
				HttpClientSslConfigurer sslConfigurer) {
			return new CustomHttpClientFactory(properties, serverProperties, sslConfigurer, customizers);
		}

		@Bean
		@Primary
		CustomSslConfigurer customSslContextFactory(ServerProperties serverProperties,
				HttpClientProperties httpClientProperties, SslBundles bundles) {
			return new CustomSslConfigurer(httpClientProperties.getSsl(), serverProperties, bundles);
		}

		@Bean
		@Primary
		SslBundles sslBundleRegistry(ObjectProvider<SslBundleRegistrar> sslBundleRegistrars) {
			DefaultSslBundleRegistry registry = new DefaultSslBundleRegistry();
			sslBundleRegistrars.orderedStream().forEach((registrar) -> {
				registrar.registerBundles(registry);
			});
			return registry;
		}

	}

	protected static class CustomHttpClientFactory extends HttpClientFactory {

		private ConnectionProvider connectionProvider;

		private ProxyProvider.Builder proxyProvider;

		private CustomSslConfigurer customSslContextFactory;

		public CustomHttpClientFactory(HttpClientProperties properties, ServerProperties serverProperties,
				HttpClientSslConfigurer sslConfigurer, List<HttpClientCustomizer> customizers) {
			super(properties, serverProperties, sslConfigurer, customizers);
			this.customSslContextFactory = (CustomSslConfigurer) sslConfigurer;
		}

		@Override
		protected ConnectionProvider buildConnectionProvider(HttpClientProperties properties) {
			connectionProvider = super.buildConnectionProvider(properties);
			return connectionProvider;
		}

		@Override
		protected ProxyProvider.Builder configureProxyProvider(HttpClientProperties.Proxy proxy,
				ProxyProvider.TypeSpec proxySpec) {
			proxyProvider = super.configureProxyProvider(proxy, proxySpec);
			return proxyProvider;
		}

		public boolean isSslConfigured() {
			return customSslContextFactory.sslConfigured;
		}

		public boolean isInsecureTrustManagerSet() {
			return customSslContextFactory.insecureTrustManagerSet;
		}

		protected static class CustomSslConfigurer extends HttpClientSslConfigurer {

			boolean sslConfigured;

			boolean insecureTrustManagerSet;

			protected CustomSslConfigurer(HttpClientProperties.Ssl sslProperties, ServerProperties serverProperties,
					SslBundles bundles) {
				super(sslProperties, serverProperties, bundles);
			}

			@Override
			protected void configureSslContext(HttpClientProperties.Ssl ssl,
					SslProvider.SslContextSpec sslContextSpec) {
				sslConfigured = true;
				super.configureSslContext(getSslProperties(), sslContextSpec);
			}

			@Override
			protected void setTrustManager(SslContextBuilder sslContextBuilder, TrustManagerFactory factory) {
				insecureTrustManagerSet = factory == InsecureTrustManagerFactory.INSTANCE;
				super.setTrustManager(sslContextBuilder, factory);
			}

		}

	}

	@EnableAutoConfiguration
	@SpringBootConfiguration
	protected static class Config {

	}

	@EnableAutoConfiguration
	@SpringBootConfiguration
	@EnableConfigurationProperties(ServerProperties.class)
	@AutoConfigureBefore(GatewayAutoConfiguration.class)
	protected static class CustomHttpClientConfig {

		@Bean
		public HttpClient customHttpClient() {
			return new CustomHttpClient();
		}

	}

	protected static class CustomHttpClient extends HttpClient {

		@Override
		public HttpClientConfig configuration() {
			return null;
		}

		@Override
		protected HttpClient duplicate() {
			return this;
		}

	}

	@EnableAutoConfiguration
	@SpringBootConfiguration
	protected static class RouteLocatorBuilderConfig {

		@Bean
		public RouteLocator myRouteLocator(RouteLocatorBuilder builder) {
			return builder.routes()
				.route("test", r -> r.alwaysTrue().filters(GatewayFilterSpec::tokenRelay).uri("http://localhost"))
				.build();
		}

	}

	@Configuration
	protected static class HttpClientCustomizedConfig {

		private final AtomicBoolean called = new AtomicBoolean();

		@Bean
		HttpClientCustomizer myCustomCustomizer() {
			return httpClient -> {
				called.compareAndSet(false, true);
				return httpClient;
			};
		}

	}

	@Configuration
	protected static class TestReactiveOAuth2AuthorizedClientManagerConfig {

		@Bean
		ReactiveOAuth2AuthorizedClientManager myReactiveOAuth2AuthorizedClientManager() {
			return authorizeRequest -> null;
		}

	}

	@Configuration
	protected static class CustomRoutePredicateHandlerMappingConfig {

		@Bean
		RoutePredicateHandlerMapping customRoutePredicateHandlerMapping(FilteringWebHandler webHandler,
				RouteLocator routeLocator, GlobalCorsProperties globalCorsProperties, Environment environment) {
			return new CustomRoutePredicateHandlerMapping(webHandler, routeLocator, globalCorsProperties, environment);
		}

	}

	protected static class CustomRoutePredicateHandlerMapping extends RoutePredicateHandlerMapping {

		CustomRoutePredicateHandlerMapping(FilteringWebHandler webHandler, RouteLocator routeLocator,
				GlobalCorsProperties globalCorsProperties, Environment environment) {
			super(webHandler, routeLocator, globalCorsProperties, environment);
		}

	}

}
