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

import java.lang.reflect.Constructor;
import java.net.InetSocketAddress;
import java.util.Map;

import io.netty.handler.codec.http.DefaultHttpRequest;
import io.netty.handler.codec.http.HttpMethod;
import io.netty.handler.codec.http.HttpRequest;
import io.netty.handler.codec.http.HttpVersion;
import org.junit.jupiter.api.Test;
import reactor.netty.http.server.ConnectionInfo;

import static org.assertj.core.api.Assertions.assertThat;

public class DefaultNettyHttpForwardedHeaderHandlerTests {

	private static ConnectionInfo connectionInfo() throws Exception {
		Constructor<ConnectionInfo> constructor = ConnectionInfo.class
			.getDeclaredConstructor(java.net.SocketAddress.class, java.net.SocketAddress.class, boolean.class);
		constructor.setAccessible(true);
		return constructor.newInstance(new InetSocketAddress("gateway.local", 8080),
				new InetSocketAddress("10.0.0.1", 4000), true);
	}

	private static ConnectionInfo apply(String forwarded) throws Exception {
		HttpRequest request = new DefaultHttpRequest(HttpVersion.HTTP_1_1, HttpMethod.GET, "/");
		request.headers().set("Forwarded", forwarded);
		return DefaultNettyHttpForwardedHeaderHandler.INSTANCE.apply(connectionInfo(), request);
	}

	@Test
	public void plainForwardedIsParsed() throws Exception {
		ConnectionInfo info = apply("for=1.2.3.4;host=example.com;proto=https");

		assertThat(info.getRemoteAddress().getHostString()).isEqualTo("1.2.3.4");
		assertThat(info.getHostAddress().getHostString()).isEqualTo("example.com");
		assertThat(info.getScheme()).isEqualTo("https");
	}

	@Test
	public void quotedValuesAreUnquoted() throws Exception {
		ConnectionInfo info = apply("for=\"1.2.3.4:5678\";host=\"example.com:8443\";proto=https");

		assertThat(info.getRemoteAddress().getHostString()).isEqualTo("1.2.3.4");
		assertThat(info.getRemoteAddress().getPort()).isEqualTo(5678);
		assertThat(info.getHostAddress().getPort()).isEqualTo(8443);
	}

	@Test
	public void forInsideQuotedHostIsNotUsed() throws Exception {
		// what an upstream gateway emits for "Host: victim;for=1.2.3.4"
		ConnectionInfo info = apply("host=\"victim;for=1.2.3.4\";proto=http;for=\"10.0.0.9:1234\"");

		assertThat(info.getRemoteAddress().getHostString()).isEqualTo("10.0.0.9");
		assertThat(info.getRemoteAddress().getPort()).isEqualTo(1234);
	}

	@Test
	public void quotedCommaDoesNotEndTheFirstElement() {
		Map<String, String> params = DefaultNettyHttpForwardedHeaderHandler
			.parseFirstElement("host=\"a,b\";for=1.2.3.4, for=5.6.7.8");

		assertThat(params).containsEntry("host", "a,b").containsEntry("for", "1.2.3.4").hasSize(2);
	}

	@Test
	public void onlyFirstElementIsUsed() {
		Map<String, String> params = DefaultNettyHttpForwardedHeaderHandler
			.parseFirstElement("for=1.2.3.4, for=5.6.7.8;proto=https");

		assertThat(params).containsOnlyKeys("for").containsEntry("for", "1.2.3.4");
	}

	@Test
	public void parameterNamesAreMatchedExactly() {
		Map<String, String> params = DefaultNettyHttpForwardedHeaderHandler
			.parseFirstElement("xfor=1.1.1.1;afor=2.2.2.2;for=3.3.3.3;myhost=x;FOR=4.4.4.4");

		assertThat(params).containsEntry("for", "3.3.3.3").doesNotContainKey("host");
	}

	@Test
	public void firstOccurrenceOfDuplicateParameterWins() {
		assertThat(DefaultNettyHttpForwardedHeaderHandler.parseFirstElement("for=1.1.1.1;for=2.2.2.2"))
			.containsEntry("for", "1.1.1.1");
	}

	@Test
	public void escapesAreResolved() {
		assertThat(DefaultNettyHttpForwardedHeaderHandler.unquote("\"a\\\"b\\\\c\"")).isEqualTo("a\"b\\c");
		assertThat(DefaultNettyHttpForwardedHeaderHandler.unquote("plain")).isEqualTo("plain");
		assertThat(DefaultNettyHttpForwardedHeaderHandler.unquote("\"unterminated")).isEqualTo("\"unterminated");
	}

}
