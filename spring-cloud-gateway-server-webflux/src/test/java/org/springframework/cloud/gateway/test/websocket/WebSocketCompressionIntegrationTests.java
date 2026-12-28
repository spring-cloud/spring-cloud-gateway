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

package org.springframework.cloud.gateway.test.websocket;

import java.net.URI;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Mono;
import reactor.netty.http.client.HttpClient;
import reactor.netty.http.client.WebsocketClientSpec;
import reactor.netty.http.server.WebsocketServerSpec;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.cloud.gateway.route.RouteLocator;
import org.springframework.cloud.gateway.route.builder.RouteLocatorBuilder;
import org.springframework.cloud.gateway.test.PermitAllSecurityConfiguration;
import org.springframework.cloud.gateway.test.support.HttpServer;
import org.springframework.cloud.gateway.test.support.ReactorHttpServer;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.core.env.ConfigurableEnvironment;
import org.springframework.http.server.reactive.HttpHandler;
import org.springframework.web.reactive.DispatcherHandler;
import org.springframework.web.reactive.HandlerMapping;
import org.springframework.web.reactive.handler.SimpleUrlHandlerMapping;
import org.springframework.web.reactive.socket.HandshakeInfo;
import org.springframework.web.reactive.socket.WebSocketHandler;
import org.springframework.web.reactive.socket.WebSocketMessage;
import org.springframework.web.reactive.socket.WebSocketSession;
import org.springframework.web.reactive.socket.client.ReactorNettyWebSocketClient;
import org.springframework.web.reactive.socket.server.support.HandshakeWebSocketService;
import org.springframework.web.reactive.socket.server.support.WebSocketHandlerAdapter;
import org.springframework.web.reactive.socket.server.upgrade.ReactorNettyRequestUpgradeStrategy;
import org.springframework.web.server.adapter.WebHttpHandlerBuilder;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Integration tests for WebSocket compression (permessage-deflate) through the gateway.
 *
 * @author Hyeonjun Park
 */
public class WebSocketCompressionIntegrationTests {

	private static final Duration TIMEOUT = Duration.ofSeconds(5);

	private static final String SEC_WEBSOCKET_EXTENSIONS = "Sec-WebSocket-Extensions";

	private static final String PERMESSAGE_DEFLATE = "permessage-deflate";

	private ReactorNettyWebSocketClient client;

	private HttpServer server;

	private ConfigurableApplicationContext gatewayContext;

	@BeforeEach
	public void setup() throws Exception {
		// the client always offers permessage-deflate
		this.client = new ReactorNettyWebSocketClient(HttpClient.create(),
				() -> WebsocketClientSpec.builder().compress(true));

		this.server = new ReactorHttpServer();
		this.server.setHandler(createBackendHttpHandler());
		this.server.afterPropertiesSet();
		this.server.start();
	}

	@AfterEach
	public void stop() throws Exception {
		this.server.stop();
		if (this.gatewayContext != null) {
			this.gatewayContext.close();
		}
	}

	@Test
	public void compressionNegotiatedOnBothConnectionsWhenEnabled() {
		int gatewayPort = startGateway("spring.cloud.gateway.server.webflux.httpclient.websocket.compress=true");

		Result result = exchange(gatewayPort);

		// client <-> gateway
		assertThat(result.handshakeInfo.getHeaders().getFirst(SEC_WEBSOCKET_EXTENSIONS)).contains(PERMESSAGE_DEFLATE);
		// gateway <-> downstream service: the gateway offered permessage-deflate
		assertThat(result.backendExtensionsHeader).contains(PERMESSAGE_DEFLATE);
		assertThat(result.echo).isEqualTo(largePayload());
	}

	@Test
	public void compressionNotNegotiatedByDefault() {
		int gatewayPort = startGateway();

		Result result = exchange(gatewayPort);

		assertThat(result.handshakeInfo.getHeaders().containsHeader(SEC_WEBSOCKET_EXTENSIONS)).isFalse();
		assertThat(result.backendExtensionsHeader).isEqualTo("none");
		assertThat(result.echo).isEqualTo(largePayload());
	}

	private int startGateway(String... properties) {
		this.gatewayContext = new SpringApplicationBuilder(GatewayConfig.class)
			.properties("ws.server.port:" + this.server.getPort(), "server.port=0", "spring.jmx.enabled=false")
			.properties(properties)
			.run();
		ConfigurableEnvironment env = this.gatewayContext.getBean(ConfigurableEnvironment.class);
		return Integer.parseInt(env.getProperty("local.server.port"));
	}

	private Result exchange(int gatewayPort) {
		AtomicReference<HandshakeInfo> handshakeInfo = new AtomicReference<>();
		AtomicReference<List<String>> received = new AtomicReference<>();
		String payload = largePayload();
		this.client.execute(URI.create("ws://localhost:" + gatewayPort + "/compression"), session -> {
			handshakeInfo.set(session.getHandshakeInfo());
			return session.send(Mono.just(session.textMessage(payload)))
				.thenMany(session.receive().take(2).map(WebSocketMessage::getPayloadAsText))
				.collectList()
				.doOnNext(received::set)
				.then();
		}).block(TIMEOUT);
		assertThat(received.get()).hasSize(2);
		return new Result(handshakeInfo.get(), received.get().get(0), received.get().get(1));
	}

	private static String largePayload() {
		return "compressible-".repeat(1000);
	}

	private HttpHandler createBackendHttpHandler() {
		AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext();
		context.register(BackendConfig.class);
		context.refresh();
		return WebHttpHandlerBuilder.applicationContext(context).build();
	}

	private record Result(HandshakeInfo handshakeInfo, String backendExtensionsHeader, String echo) {
	}

	@Configuration(proxyBeanMethods = false)
	static class BackendConfig {

		@Bean
		public DispatcherHandler webHandler() {
			return new DispatcherHandler();
		}

		@Bean
		public WebSocketHandlerAdapter handlerAdapter() {
			return new WebSocketHandlerAdapter(new HandshakeWebSocketService(
					new ReactorNettyRequestUpgradeStrategy(() -> WebsocketServerSpec.builder().compress(true))));
		}

		@Bean
		public HandlerMapping handlerMapping() {
			SimpleUrlHandlerMapping mapping = new SimpleUrlHandlerMapping();
			mapping.setUrlMap(Map.of("/compression", new ExtensionsEchoHandler()));
			return mapping;
		}

	}

	/**
	 * Sends the {@code Sec-WebSocket-Extensions} request header received from the
	 * gateway, then echoes the first message.
	 */
	private static final class ExtensionsEchoHandler implements WebSocketHandler {

		@Override
		public Mono<Void> handle(WebSocketSession session) {
			String extensions = session.getHandshakeInfo().getHeaders().getFirst(SEC_WEBSOCKET_EXTENSIONS);
			WebSocketMessage header = session.textMessage(extensions != null ? extensions : "none");
			// Use retain() for Reactor Netty
			return session
				.send(Mono.just(header).concatWith(session.receive().take(1).doOnNext(WebSocketMessage::retain)));
		}

	}

	@Configuration(proxyBeanMethods = false)
	@EnableAutoConfiguration
	@Import(PermitAllSecurityConfiguration.class)
	protected static class GatewayConfig {

		@Bean
		public RouteLocator wsRouteLocator(RouteLocatorBuilder builder, @Value("${ws.server.port}") int wsPort) {
			return builder.routes().route(r -> r.alwaysTrue().uri("ws://localhost:" + wsPort)).build();
		}

	}

}
