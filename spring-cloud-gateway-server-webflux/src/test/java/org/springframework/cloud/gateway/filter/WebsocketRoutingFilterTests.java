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

package org.springframework.cloud.gateway.filter;

import java.io.IOException;
import java.net.URI;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import org.junit.jupiter.api.Test;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.cloud.gateway.filter.headers.HttpHeadersFilter;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.mock.http.server.reactive.MockServerHttpRequest;
import org.springframework.mock.web.server.MockServerWebExchange;
import org.springframework.web.reactive.socket.CloseStatus;
import org.springframework.web.reactive.socket.WebSocketHandler;
import org.springframework.web.reactive.socket.WebSocketSession;
import org.springframework.web.reactive.socket.client.WebSocketClient;
import org.springframework.web.reactive.socket.server.WebSocketService;
import org.springframework.web.server.ServerWebExchange;

import reactor.core.publisher.Flux;
import reactor.core.publisher.Hooks;
import reactor.core.publisher.Mono;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.cloud.gateway.filter.WebsocketRoutingFilter.SEC_WEBSOCKET_PROTOCOL;
import static org.springframework.cloud.gateway.filter.WebsocketRoutingFilter.changeSchemeIfIsWebSocketUpgrade;
import static org.springframework.cloud.gateway.filter.WebsocketRoutingFilter.convertHttpToWs;
import static org.springframework.cloud.gateway.support.ServerWebExchangeUtils.GATEWAY_REQUEST_URL_ATTR;
import static org.springframework.cloud.gateway.support.ServerWebExchangeUtils.PRESERVE_HOST_HEADER_ATTRIBUTE;
import static org.springframework.http.HttpHeaders.HOST;
import static org.springframework.http.HttpHeaders.ORIGIN;
import static org.springframework.http.HttpHeaders.UPGRADE;

public class WebsocketRoutingFilterTests {

	@Test
	@SuppressWarnings("unchecked")
	public void testProtocolParsing() {
		ObjectProvider<List<HttpHeadersFilter>> headersFilters = mock(ObjectProvider.class);
		WebsocketRoutingFilter filter = new WebsocketRoutingFilter(mock(WebSocketClient.class),
				mock(WebSocketService.class), headersFilters);

		HttpHeaders headers = new HttpHeaders();
		headers.put(SEC_WEBSOCKET_PROTOCOL, Arrays.asList(" p1,p2", "p3 , p4 "));
		List<String> protocols = filter.getProtocols(headers);
		assertThat(protocols).containsExactly("p1", "p2", "p3", "p4");
	}

	@Test
	public void testConvertHttpToWs() {
		assertThat(convertHttpToWs("http")).isEqualTo("ws");
		assertThat(convertHttpToWs("HTTP")).isEqualTo("ws");
		assertThat(convertHttpToWs("https")).isEqualTo("wss");
		assertThat(convertHttpToWs("HTTPS")).isEqualTo("wss");
		assertThat(convertHttpToWs("tcp")).isEqualTo("tcp");
	}

	@Test
	public void testEncodedUrl() {
		MockServerHttpRequest request = MockServerHttpRequest.get("http://not-matters-that")
			.header(UPGRADE, "WebSocket")
			.build();
		ServerWebExchange exchange = MockServerWebExchange.from(request);
		exchange.getAttributes()
			.put(GATEWAY_REQUEST_URL_ATTR, URI.create("http://microservice/my-service/websocket%20upgrade"));
		changeSchemeIfIsWebSocketUpgrade(exchange);
		URI wsRequestUrl = exchange.getAttribute(GATEWAY_REQUEST_URL_ATTR);
		assertThat(wsRequestUrl).isEqualTo(URI.create("ws://microservice/my-service/websocket%20upgrade"));
	}

	@Test
	public void testHeadersFilter() {
		assertDefaultHeadersFilters(false);
	}

	@Test
	public void testHeadersFilterPreserveHost() {
		assertDefaultHeadersFilters(true);
	}

	@Test
	@SuppressWarnings("unchecked")
	public void defaultOriginCheckAllowsSameOriginOnly() {
		WebsocketRoutingFilter filter = new WebsocketRoutingFilter(mock(WebSocketClient.class),
				mock(WebSocketService.class), mock(ObjectProvider.class));

		assertThat(filter.isOriginAllowed(MockServerHttpRequest.get("http://gateway.example/ws").build())).isTrue();
		assertThat(filter.isOriginAllowed(originRequest("http://gateway.example"))).isTrue();
		assertThat(filter.isOriginAllowed(originRequest("https://gateway.example"))).isFalse();
		assertThat(filter.isOriginAllowed(originRequest("http://evil.example"))).isFalse();
	}

	@Test
	@SuppressWarnings("unchecked")
	public void configuredOriginsAreAllowed() {
		WebsocketRoutingFilter filter = new WebsocketRoutingFilter(mock(WebSocketClient.class),
				mock(WebSocketService.class), mock(ObjectProvider.class));
		filter.setAllowedOrigins(List.of("https://app.allowed.example"));

		assertThat(filter.getAllowedOrigins()).containsExactly("https://app.allowed.example");
		assertThat(filter.isOriginAllowed(originRequest("http://gateway.example"))).isTrue();
		assertThat(filter.isOriginAllowed(originRequest("https://app.allowed.example"))).isTrue();
		assertThat(filter.isOriginAllowed(originRequest("https://other.allowed.example"))).isFalse();
	}

	@Test
	@SuppressWarnings("unchecked")
	public void configuredOriginPatternsAreAllowed() {
		WebsocketRoutingFilter filter = new WebsocketRoutingFilter(mock(WebSocketClient.class),
				mock(WebSocketService.class), mock(ObjectProvider.class));
		filter.setAllowedOriginPatterns(List.of("https://*.allowed.example"));

		assertThat(filter.getAllowedOriginPatterns()).containsExactly("https://*.allowed.example");

		assertThat(filter.isOriginAllowed(originRequest("http://gateway.example"))).isTrue();
		assertThat(filter.isOriginAllowed(originRequest("https://app.allowed.example"))).isTrue();
		assertThat(filter.isOriginAllowed(originRequest("https://allowed.example.evil"))).isFalse();
	}

	@Test
	@SuppressWarnings("unchecked")
	public void wildcardAllowsAllOrigins() {
		WebsocketRoutingFilter filter = new WebsocketRoutingFilter(mock(WebSocketClient.class),
				mock(WebSocketService.class), mock(ObjectProvider.class));
		filter.setAllowedOriginPatterns(List.of("*"));

		assertThat(filter.isOriginAllowed(originRequest("http://evil.example"))).isTrue();
	}

	@Test
	@SuppressWarnings("unchecked")
	public void crossOriginHandshakeIsRejected() {
		ObjectProvider<List<HttpHeadersFilter>> headersFilters = mock(ObjectProvider.class);
		when(headersFilters.getIfAvailable(any())).thenReturn(new ArrayList<>());
		WebSocketService webSocketService = mock(WebSocketService.class);
		WebsocketRoutingFilter filter = new WebsocketRoutingFilter(mock(WebSocketClient.class), webSocketService,
				headersFilters);

		MockServerWebExchange exchange = MockServerWebExchange.from(originRequest("http://evil.example"));
		exchange.getAttributes().put(GATEWAY_REQUEST_URL_ATTR, URI.create("ws://backend/ws"));
		GatewayFilterChain chain = mock(GatewayFilterChain.class);

		filter.filter(exchange, chain).block();

		assertThat(exchange.getResponse().getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
		verifyNoInteractions(webSocketService, chain);
	}

	@Test
	@SuppressWarnings("unchecked")
	public void closePropagationFailureIsNotDroppedAsError() {
		ObjectProvider<List<HttpHeadersFilter>> headersFilters = mock(ObjectProvider.class);
		when(headersFilters.getIfAvailable(any())).thenReturn(new ArrayList<>());
		WebSocketClient webSocketClient = mock(WebSocketClient.class);
		WebSocketService webSocketService = mock(WebSocketService.class);
		WebsocketRoutingFilter filter = new WebsocketRoutingFilter(webSocketClient, webSocketService,
				headersFilters);

		WebSocketSession clientSession = mock(WebSocketSession.class);
		when(clientSession.getId()).thenReturn("client");
		when(clientSession.isOpen()).thenReturn(true);
		when(clientSession.closeStatus()).thenReturn(Mono.just(CloseStatus.NORMAL));
		// Writing the close frame to the already broken client connection fails
		when(clientSession.close(any())).thenReturn(Mono.error(new IOException("Broken pipe")));
		when(clientSession.receive()).thenReturn(Flux.empty());
		when(clientSession.send(any())).thenReturn(Mono.empty());

		WebSocketSession proxySession = mock(WebSocketSession.class);
		when(proxySession.getId()).thenReturn("proxy");
		when(proxySession.isOpen()).thenReturn(true);
		when(proxySession.closeStatus()).thenReturn(Mono.just(CloseStatus.NORMAL));
		when(proxySession.close(any())).thenReturn(Mono.empty());
		when(proxySession.receive()).thenReturn(Flux.empty());
		when(proxySession.send(any())).thenReturn(Mono.empty());

		when(webSocketClient.execute(any(), any(), any())).thenAnswer(invocation -> invocation
			.getArgument(2, WebSocketHandler.class).handle(proxySession));
		List<WebSocketHandler> handlers = new ArrayList<>();
		when(webSocketService.handleRequest(any(), any())).thenAnswer(invocation -> {
			handlers.add(invocation.getArgument(1, WebSocketHandler.class));
			return Mono.empty();
		});

		MockServerWebExchange exchange = MockServerWebExchange
			.from(MockServerHttpRequest.get("http://gateway.example/ws").header(UPGRADE, "WebSocket"));
		exchange.getAttributes().put(GATEWAY_REQUEST_URL_ATTR, URI.create("ws://backend/ws"));
		filter.filter(exchange, mock(GatewayFilterChain.class)).block();

		List<Throwable> dropped = new CopyOnWriteArrayList<>();
		Hooks.onErrorDropped(dropped::add);
		try {
			handlers.get(0).handle(clientSession).block();
		}
		finally {
			Hooks.resetOnErrorDropped();
		}
		assertThat(dropped).isEmpty();
	}

	private static MockServerHttpRequest originRequest(String origin) {
		return MockServerHttpRequest.get("http://gateway.example/ws")
			.header(UPGRADE, "WebSocket")
			.header(ORIGIN, origin)
			.build();
	}

	@SuppressWarnings("unchecked")
	private void assertDefaultHeadersFilters(boolean preserveHostHeader) {
		ObjectProvider<List<HttpHeadersFilter>> headersFilters = mock(ObjectProvider.class);
		when(headersFilters.getIfAvailable(any())).thenReturn(new ArrayList<>());
		WebsocketRoutingFilter filter = new WebsocketRoutingFilter(mock(WebSocketClient.class),
				mock(WebSocketService.class), headersFilters);
		List<HttpHeadersFilter> filters = filter.getHeadersFilters();
		MockServerHttpRequest request = MockServerHttpRequest.get("ws://not-matters-that")
			.header(HOST, "MyHost")
			.header("Sec-Websocket-Something", "someval")
			.header("x-foo", "bar")
			.build();
		MockServerWebExchange exchange = MockServerWebExchange.from(request);
		exchange.getAttributes().put(PRESERVE_HOST_HEADER_ATTRIBUTE, preserveHostHeader);
		HttpHeaders httpHeaders = HttpHeadersFilter.filterRequest(filters, exchange);
		assertThat(httpHeaders.headerNames()).doesNotContain("Sec-Websocket-Something").contains("x-foo");
		if (preserveHostHeader) {
			assertThat(httpHeaders.headerNames()).contains(HOST);
		}
		else {
			assertThat(httpHeaders.headerNames()).doesNotContain(HOST);
		}
	}

}
