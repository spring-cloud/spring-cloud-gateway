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

package org.springframework.cloud.gateway.webflux;

import java.net.URI;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

public class ProxyExchangeForwardedTests {

	private static final URI URI_ = URI.create("http://localhost/get");

	@Test
	public void tokenHostIsNotQuoted() {
		assertThat(ProxyExchange.forwarded(URI_, "myhost")).isEqualTo("host=myhost");
		assertThat(ProxyExchange.forwarded(URI_, "my-host.example.com")).isEqualTo("host=my-host.example.com");
	}

	@Test
	public void hostWithPortOrIpv6KeepsLegacyUnquotedForm() {
		assertThat(ProxyExchange.forwarded(URI_, "example.com:8080")).isEqualTo("host=example.com:8080");
		assertThat(ProxyExchange.forwarded(URI_, "[::1]:80")).isEqualTo("host=[::1]:80");
	}

	@Test
	public void hostCannotInjectForwardedParametersOrElements() {
		assertThat(ProxyExchange.forwarded(URI_, "victim;for=1.2.3.4")).isEqualTo("host=\"victim;for=1.2.3.4\"");
		assertThat(ProxyExchange.forwarded(URI_, "victim, for=1.2.3.4")).isEqualTo("host=\"victim, for=1.2.3.4\"");
		assertThat(ProxyExchange.forwarded(URI_, "a=b")).isEqualTo("host=\"a=b\"");
		assertThat(ProxyExchange.forwarded(URI_, "victim;for=1.2.3.4:80")).isEqualTo("host=\"victim;for=1.2.3.4:80\"");
	}

	@Test
	public void quotesAndBackslashesAreEscaped() {
		assertThat(ProxyExchange.forwarded(URI_, "a\"b")).isEqualTo("host=\"a\\\"b\"");
		assertThat(ProxyExchange.forwarded(URI_, "a\\b")).isEqualTo("host=\"a\\\\b\"");
	}

}
