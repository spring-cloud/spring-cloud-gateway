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

package org.springframework.cloud.gateway.server.mvc.filter;

import java.net.InetAddress;
import java.net.UnknownHostException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import jakarta.servlet.http.HttpServletRequest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.autoconfigure.ssl.SslAutoConfiguration;
import org.springframework.boot.restclient.autoconfigure.RestClientAutoConfiguration;
import org.springframework.boot.test.context.runner.WebApplicationContextRunner;
import org.springframework.boot.tomcat.autoconfigure.servlet.TomcatServletWebServerAutoConfiguration;
import org.springframework.boot.webmvc.autoconfigure.WebMvcAutoConfiguration;
import org.springframework.cloud.gateway.server.mvc.GatewayServerMvcAutoConfiguration;
import org.springframework.cloud.gateway.server.mvc.config.GatewayMvcProperties;
import org.springframework.cloud.gateway.server.mvc.filter.ForwardedRequestHeadersFilter.Forwarded;
import org.springframework.cloud.gateway.server.mvc.predicate.PredicateAutoConfiguration;
import org.springframework.http.HttpHeaders;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders;
import org.springframework.util.StringUtils;
import org.springframework.web.filter.ForwardedHeaderFilter;
import org.springframework.web.servlet.function.ServerRequest;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.cloud.gateway.server.mvc.filter.ForwardedRequestHeadersFilter.FORWARDED_HEADER;

/**
 * @author Spencer Gibb
 * @author raccoonback
 */
public class ForwardedRequestHeadersFilterTests {

	static Map<String, String> map(String... values) {
		if (values.length % 2 != 0) {
			throw new IllegalArgumentException("values must have even number of items: " + Arrays.asList(values));
		}
		HashMap<String, String> map = new HashMap<>();
		for (int i = 0; i < values.length; i++) {
			map.put(values[i], values[++i]);
		}
		return map;
	}

	@Test
	public void trustedProxiesConditionMatches() {
		new WebApplicationContextRunner()
			.withConfiguration(AutoConfigurations.of(WebMvcAutoConfiguration.class, RestClientAutoConfiguration.class,
					SslAutoConfiguration.class, TomcatServletWebServerAutoConfiguration.class,
					GatewayServerMvcAutoConfiguration.class, FilterAutoConfiguration.class,
					PredicateAutoConfiguration.class))
			.withPropertyValues(GatewayMvcProperties.PREFIX + ".trusted-proxies=11\\.0\\.0\\..*")
			.run(context -> {
				assertThat(context).hasSingleBean(ForwardedRequestHeadersFilter.class);
			});
	}

	@Test
	public void forwardedByEnabledFromProperties() {
		new WebApplicationContextRunner()
			.withConfiguration(AutoConfigurations.of(WebMvcAutoConfiguration.class, RestClientAutoConfiguration.class,
					SslAutoConfiguration.class, TomcatServletWebServerAutoConfiguration.class,
					GatewayServerMvcAutoConfiguration.class, FilterAutoConfiguration.class,
					PredicateAutoConfiguration.class))
			.withPropertyValues(GatewayMvcProperties.PREFIX + ".trusted-proxies=.*",
					GatewayMvcProperties.PREFIX + ".forwarded-by-enabled=true")
			.run(context -> {
				assertThat(context).hasSingleBean(ForwardedRequestHeadersFilter.class);
				ForwardedRequestHeadersFilter filter = context.getBean(ForwardedRequestHeadersFilter.class);

				MockHttpServletRequest servletRequest = MockMvcRequestBuilders.get("http://localhost/get")
					.remoteAddress("10.0.0.1:80")
					.header(HttpHeaders.HOST, "myhost")
					.buildRequest(null);
				servletRequest.setRemoteHost("10.0.0.1");
				ServerRequest request = ServerRequest.create(servletRequest, Collections.emptyList());

				HttpHeaders headers = filter.apply(request.headers().asHttpHeaders(), request);
				List<Forwarded> forwardeds = ForwardedRequestHeadersFilter.parse(headers.get(FORWARDED_HEADER));
				assertThat(forwardeds).hasSize(1);
				assertThat(forwardeds.get(0).get("by")).isNotNull();
			});
	}

	@Test
	public void trustedProxiesConditionDoesNotMatch() {
		new WebApplicationContextRunner()
			.withConfiguration(AutoConfigurations.of(WebMvcAutoConfiguration.class, RestClientAutoConfiguration.class,
					SslAutoConfiguration.class, TomcatServletWebServerAutoConfiguration.class,
					GatewayServerMvcAutoConfiguration.class, FilterAutoConfiguration.class,
					PredicateAutoConfiguration.class))
			.run(context -> {
				assertThat(context).doesNotHaveBean(ForwardedRequestHeadersFilter.class);
			});
	}

	@Test
	public void splitOutsideQuotesIgnoresQuotedDelimiters() {
		assertThat(ForwardedRequestHeadersFilter.splitOutsideQuotes("a=1;b=\"x;y,z\";c=3", ';')).containsExactly("a=1",
				"b=\"x;y,z\"", "c=3");
		assertThat(ForwardedRequestHeadersFilter.splitOutsideQuotes("for=1.1.1.1, host=\"a,b\" , for=2.2.2.2", ','))
			.containsExactly("for=1.1.1.1", "host=\"a,b\"", "for=2.2.2.2");
		// escaped quote does not terminate the quoted-string
		assertThat(ForwardedRequestHeadersFilter.splitOutsideQuotes("host=\"a\\\";b\";proto=http", ';'))
			.containsExactly("host=\"a\\\";b\"", "proto=http");
		// unterminated quote swallows the rest
		assertThat(ForwardedRequestHeadersFilter.splitOutsideQuotes("host=\"a;for=1.2.3.4", ';'))
			.containsExactly("host=\"a;for=1.2.3.4");
		assertThat(ForwardedRequestHeadersFilter.splitOutsideQuotes(" ; ;", ';')).isEmpty();
	}

	@Test
	public void parseDoesNotSplitInsideQuotedStrings() {
		List<Forwarded> forwardeds = ForwardedRequestHeadersFilter
			.parse(Arrays.asList("for=1.1.1.1;host=\"victim;for=9.9.9.9, for=8.8.8.8\";proto=https, for=2.2.2.2"));

		assertThat(forwardeds).hasSize(2);
		assertThat(forwardeds.get(0).getValues()).hasSize(3)
			.containsEntry("for", "1.1.1.1")
			.containsEntry("host", "\"victim;for=9.9.9.9, for=8.8.8.8\"")
			.containsEntry("proto", "https");
		assertThat(forwardeds.get(1).getValues()).hasSize(1).containsEntry("for", "2.2.2.2");
	}

	@ParameterizedTest
	@ValueSource(strings = { "victim;for=1.2.3.4", "victim;for=1.2.3.4:80", "host=x" })
	public void hostHeaderCannotInjectForwardedParameters(String hostHeader) {
		MockHttpServletRequest servletRequest = MockMvcRequestBuilders.get("http://localhost/get")
			.remoteAddress("10.0.0.1:80")
			.header(HttpHeaders.HOST, hostHeader)
			.buildRequest(null);
		servletRequest.setRemoteHost("10.0.0.1");
		ServerRequest request = ServerRequest.create(servletRequest, Collections.emptyList());
		ForwardedRequestHeadersFilter filter = new ForwardedRequestHeadersFilter(".*");
		HttpHeaders headers = filter.apply(request.headers().asHttpHeaders(), request);

		assertThat(headers.get(FORWARDED_HEADER)).hasSize(1);
		String value = headers.getFirst(FORWARDED_HEADER);
		// host is emitted as a single quoted-string
		assertThat(value).contains("host=\"" + hostHeader + "\"");
		// outside of quoted-strings there is exactly the one real "for" parameter
		String unquoted = value.replaceAll("\"(?:[^\"\\\\]|\\\\.)*\"", "\"\"");
		assertThat(unquoted.split("for=", -1)).hasSize(2);
		assertThat(unquoted).doesNotContain(",");
	}

	@Test
	public void hostValuesAreQuotedOnlyWhenNeededAndEscaped() {
		assertThat(new Forwarded().put("host", "myhost").toHeaderValue()).isEqualTo("host=myhost");
		assertThat(new Forwarded().put("host", "my-host.example.com").toHeaderValue())
			.isEqualTo("host=my-host.example.com");
		assertThat(new Forwarded().put("host", "example.com:8080").toHeaderValue())
			.isEqualTo("host=\"example.com:8080\"");
		assertThat(new Forwarded().put("host", "[::1]").toHeaderValue()).isEqualTo("host=\"[::1]\"");
		assertThat(new Forwarded().put("host", "a;b,c=d").toHeaderValue()).isEqualTo("host=\"a;b,c=d\"");
		assertThat(new Forwarded().put("host", "a\"b").toHeaderValue()).isEqualTo("host=\"a\\\"b\"");
		assertThat(new Forwarded().put("host", "a\\b").toHeaderValue()).isEqualTo("host=\"a\\\\b\"");
		assertThat(new Forwarded().put("host", "").toHeaderValue()).isEqualTo("host=\"\"");
	}

	@Test
	public void forwardedHeaderDoesNotExist() {
		MockHttpServletRequest servletRequest = MockMvcRequestBuilders.get("http://localhost/get")
			.remoteAddress("10.0.0.1:80")
			.header(HttpHeaders.HOST, "myhost")
			.buildRequest(null);
		servletRequest.setRemoteHost("10.0.0.1");
		ServerRequest request = ServerRequest.create(servletRequest, Collections.emptyList());

		ForwardedRequestHeadersFilter filter = new ForwardedRequestHeadersFilter(".*");

		HttpHeaders headers = filter.apply(request.headers().asHttpHeaders(), request);

		assertThat(headers.get(FORWARDED_HEADER)).hasSize(1);

		List<Forwarded> forwardeds = ForwardedRequestHeadersFilter.parse(headers.get(FORWARDED_HEADER));

		assertThat(forwardeds).hasSize(1);
		Forwarded forwarded = forwardeds.get(0);

		assertThat(forwarded.getValues()).containsEntry("host", "myhost")
			.containsEntry("proto", "http")
			.containsEntry("for", "\"10.0.0.1:80\"");
	}

	@Test
	public void hostIsTakenFromRequestUriRewrittenByForwardedHeaderFilter() throws Exception {
		// simulates server.forward-headers-strategy=framework: the filter rewrites the
		// request URL and hides the Forwarded header, but keeps the Host header
		MockHttpServletRequest servletRequest = MockMvcRequestBuilders.get("http://gateway-internal:8080/get")
			.remoteAddress("10.0.0.1:80")
			.header(HttpHeaders.HOST, "gateway-internal:8080")
			.header(FORWARDED_HEADER, "proto=https;host=original.example.com;for=12.34.56.78")
			.buildRequest(null);
		servletRequest.setRemoteHost("10.0.0.1");
		MockFilterChain chain = new MockFilterChain();
		new ForwardedHeaderFilter().doFilter(servletRequest, new MockHttpServletResponse(), chain);
		HttpServletRequest forwardedRequest = (HttpServletRequest) chain.getRequest();
		assertThat(forwardedRequest.getHeader(HttpHeaders.HOST)).isEqualTo("gateway-internal:8080");
		ServerRequest request = ServerRequest.create(forwardedRequest, Collections.emptyList());

		ForwardedRequestHeadersFilter filter = new ForwardedRequestHeadersFilter(".*");

		HttpHeaders headers = filter.apply(request.headers().asHttpHeaders(), request);

		List<Forwarded> forwardeds = ForwardedRequestHeadersFilter.parse(headers.get(FORWARDED_HEADER));

		assertThat(forwardeds).hasSize(1);
		assertThat(forwardeds.get(0).getValues()).containsEntry("host", "original.example.com")
			.containsEntry("proto", "https");
	}

	@Test
	public void hostFromRequestUriKeepsNonDefaultPort() {
		MockHttpServletRequest servletRequest = MockMvcRequestBuilders.get("https://myhost:8443/get")
			.remoteAddress("10.0.0.1:80")
			.header(HttpHeaders.HOST, "myhost:8443")
			.buildRequest(null);
		servletRequest.setRemoteHost("10.0.0.1");
		ServerRequest request = ServerRequest.create(servletRequest, Collections.emptyList());

		ForwardedRequestHeadersFilter filter = new ForwardedRequestHeadersFilter(".*");

		HttpHeaders headers = filter.apply(request.headers().asHttpHeaders(), request);

		List<Forwarded> forwardeds = ForwardedRequestHeadersFilter.parse(headers.get(FORWARDED_HEADER));

		assertThat(forwardeds).hasSize(1);
		assertThat(forwardeds.get(0).getValues()).containsEntry("host", "\"myhost:8443\"")
			.containsEntry("proto", "https");
	}

	@Test
	public void hostMatchesHostHeaderWithoutForwardedHeaderProcessing() {
		// no ForwardedHeaderFilter: the request URI reflects the Host header, so the host
		// value is the same as before deriving it from the URI
		MockHttpServletRequest servletRequest = MockMvcRequestBuilders.get("http://myhost:8080/get")
			.remoteAddress("10.0.0.1:80")
			.header(HttpHeaders.HOST, "myhost:8080")
			.buildRequest(null);
		servletRequest.setRemoteHost("10.0.0.1");
		ServerRequest request = ServerRequest.create(servletRequest, Collections.emptyList());
		assertThat(request.uri().getHost()).isEqualTo("myhost");
		assertThat(request.uri().getPort()).isEqualTo(8080);

		ForwardedRequestHeadersFilter filter = new ForwardedRequestHeadersFilter(".*");

		HttpHeaders headers = filter.apply(request.headers().asHttpHeaders(), request);

		List<Forwarded> forwardeds = ForwardedRequestHeadersFilter.parse(headers.get(FORWARDED_HEADER));

		assertThat(forwardeds).hasSize(1);
		assertThat(forwardeds.get(0).getValues()).containsEntry("host", "\"myhost:8080\"")
			.containsEntry("proto", "http");
	}

	@Test
	public void hostFromRequestUriWithIpv6Literal() {
		MockHttpServletRequest servletRequest = MockMvcRequestBuilders.get("http://[2001:db8::1]:8080/get")
			.remoteAddress("10.0.0.1:80")
			.header(HttpHeaders.HOST, "[2001:db8::1]:8080")
			.buildRequest(null);
		servletRequest.setRemoteHost("10.0.0.1");
		ServerRequest request = ServerRequest.create(servletRequest, Collections.emptyList());

		ForwardedRequestHeadersFilter filter = new ForwardedRequestHeadersFilter(".*");

		HttpHeaders headers = filter.apply(request.headers().asHttpHeaders(), request);

		List<Forwarded> forwardeds = ForwardedRequestHeadersFilter.parse(headers.get(FORWARDED_HEADER));

		assertThat(forwardeds).hasSize(1);
		assertThat(forwardeds.get(0).getValues()).containsEntry("host", "\"[2001:db8::1]:8080\"");
	}

	@Test
	public void hostFromRequestUriWithIpv6LiteralRewrittenByForwardedHeaderFilter() throws Exception {
		ServerRequest request = applyForwardedHeaderFilter("proto=https;host=\"[2001:db8::1]\";for=12.34.56.78");

		ForwardedRequestHeadersFilter filter = new ForwardedRequestHeadersFilter(".*");

		HttpHeaders headers = filter.apply(request.headers().asHttpHeaders(), request);

		List<Forwarded> forwardeds = ForwardedRequestHeadersFilter.parse(headers.get(FORWARDED_HEADER));

		assertThat(forwardeds).hasSize(1);
		assertThat(forwardeds.get(0).getValues()).containsEntry("host", "\"[2001:db8::1]\"")
			.containsEntry("proto", "https");
	}

	@Test
	public void hostWithNonDefaultPortRewrittenByForwardedHeaderFilter() throws Exception {
		ServerRequest request = applyForwardedHeaderFilter("proto=https;host=\"example.com:8443\";for=12.34.56.78");
		assertThat(request.uri().getPort()).isEqualTo(8443);

		ForwardedRequestHeadersFilter filter = new ForwardedRequestHeadersFilter(".*");

		HttpHeaders headers = filter.apply(request.headers().asHttpHeaders(), request);

		List<Forwarded> forwardeds = ForwardedRequestHeadersFilter.parse(headers.get(FORWARDED_HEADER));

		assertThat(forwardeds).hasSize(1);
		assertThat(forwardeds.get(0).getValues()).containsEntry("host", "\"example.com:8443\"")
			.containsEntry("proto", "https");
	}

	private static ServerRequest applyForwardedHeaderFilter(String forwardedHeader) throws Exception {
		MockHttpServletRequest servletRequest = MockMvcRequestBuilders.get("http://gateway-internal:8080/get")
			.remoteAddress("10.0.0.1:80")
			.header(HttpHeaders.HOST, "gateway-internal:8080")
			.header(FORWARDED_HEADER, forwardedHeader)
			.buildRequest(null);
		servletRequest.setRemoteHost("10.0.0.1");
		MockFilterChain chain = new MockFilterChain();
		new ForwardedHeaderFilter().doFilter(servletRequest, new MockHttpServletResponse(), chain);
		return ServerRequest.create((HttpServletRequest) chain.getRequest(), Collections.emptyList());
	}

	@Test
	public void forwardedHeaderExists() {
		MockHttpServletRequest servletRequest = MockMvcRequestBuilders.get("http://localhost/get")
			.remoteAddress("10.0.0.1:80")
			.header(FORWARDED_HEADER, "for=12.34.56.78;host=example.com;proto=https, for=23.45.67.89")
			.buildRequest(null);
		servletRequest.setRemoteHost("10.0.0.1");
		ServerRequest request = ServerRequest.create(servletRequest, Collections.emptyList());

		ForwardedRequestHeadersFilter filter = new ForwardedRequestHeadersFilter(".*");

		HttpHeaders headers = filter.apply(request.headers().asHttpHeaders(), request);

		assertThat(headers.get(FORWARDED_HEADER)).hasSize(3);

		List<Forwarded> forwardeds = ForwardedRequestHeadersFilter.parse(headers.get(FORWARDED_HEADER));

		assertThat(forwardeds).hasSize(3);
		Optional<Forwarded> added = forwardeds.stream()
			.filter(forwarded -> forwarded.get("for").contains("10.0.0.1:80"))
			.findFirst();
		assertThat(added).isPresent();
		added.ifPresent(forwarded -> {
			assertThat(forwarded.getValues()).containsEntry("proto", "http").containsEntry("for", "\"10.0.0.1:80\"");
		});
		Optional<Forwarded> existing = forwardeds.stream()
			.filter(forwarded -> forwarded.get("for").equals("23.45.67.89"))
			.findFirst();
		assertThat(existing).isPresent();
		existing.ifPresent(forwarded -> {
			assertThat(forwarded.getValues()).containsEntry("for", "23.45.67.89");
		});
		existing = forwardeds.stream().filter(forwarded -> forwarded.get("for").equals("12.34.56.78")).findFirst();
		assertThat(existing).isPresent();
		existing.ifPresent(forwarded -> {
			assertThat(forwarded.getValues()).containsEntry("proto", "https").containsEntry("for", "12.34.56.78");
		});
	}

	@Test
	public void forwardedHeaderWithoutForIsPreserved() {
		MockHttpServletRequest servletRequest = MockMvcRequestBuilders.get("http://localhost/get")
			.remoteAddress("10.0.0.1:80")
			.header(FORWARDED_HEADER, "proto=http;host=example.com, for=23.45.67.89")
			.buildRequest(null);
		servletRequest.setRemoteHost("10.0.0.1");
		ServerRequest request = ServerRequest.create(servletRequest, Collections.emptyList());

		ForwardedRequestHeadersFilter filter = new ForwardedRequestHeadersFilter(".*");

		HttpHeaders headers = filter.apply(request.headers().asHttpHeaders(), request);

		assertThat(headers.get(FORWARDED_HEADER)).hasSize(3);

		List<Forwarded> forwardeds = ForwardedRequestHeadersFilter.parse(headers.get(FORWARDED_HEADER));

		assertThat(forwardeds)
			.anyMatch(forwarded -> "example.com".equals(forwarded.get("host")) && forwarded.get("for") == null);
	}

	@Test
	public void noHostHeader() throws UnknownHostException {
		MockHttpServletRequest servletRequest = MockMvcRequestBuilders.get("http://localhost/get")
			.remoteAddress("10.0.0.1:80")
			.buildRequest(null);
		servletRequest.setRemoteHost("10.0.0.1");
		ServerRequest request = ServerRequest.create(servletRequest, Collections.emptyList());

		ForwardedRequestHeadersFilter filter = new ForwardedRequestHeadersFilter(".*");

		HttpHeaders headers = filter.apply(request.headers().asHttpHeaders(), request);

		assertThat(headers.get(FORWARDED_HEADER)).hasSize(1);

		List<Forwarded> forwardeds = ForwardedRequestHeadersFilter.parse(headers.get(FORWARDED_HEADER));

		assertThat(forwardeds).hasSize(1);
		Forwarded forwarded = forwardeds.get(0);

		assertThat(forwarded.getValues()).containsEntry("proto", "http").containsEntry("for", "\"10.0.0.1:80\"");
	}

	@Test
	public void correctIPv6RemoteAddressMapping() throws UnknownHostException {
		MockHttpServletRequest servletRequest = MockMvcRequestBuilders.get("http://localhost/get")
			.remoteAddress("2001:db8:cafe:0:0:0:0:17")
			.header(HttpHeaders.HOST, "myhost")
			.buildRequest(null);
		servletRequest.setRemoteHost("2001:db8:cafe:0:0:0:0:17");
		ServerRequest request = ServerRequest.create(servletRequest, Collections.emptyList());

		ForwardedRequestHeadersFilter filter = new ForwardedRequestHeadersFilter(".*");

		HttpHeaders headers = filter.apply(request.headers().asHttpHeaders(), request);

		assertThat(headers.get(FORWARDED_HEADER)).hasSize(1);

		List<Forwarded> forwardeds = ForwardedRequestHeadersFilter.parse(headers.get(FORWARDED_HEADER));

		assertThat(forwardeds).hasSize(1);
		Forwarded forwarded = forwardeds.get(0);

		assertThat(forwarded.getValues()).containsEntry("for", "\"[2001:db8:cafe:0:0:0:0:17]:80\"");
	}

	@Test
	public void unresolvedRemoteAddressFallsBackToHostName() throws UnknownHostException {
		MockHttpServletRequest servletRequest = MockMvcRequestBuilders.get("http://localhost/get")
			.remoteAddress("unresolvable-hostname:80")
			.buildRequest(null);
		servletRequest.setRemoteHost("unresolvable-hostname");
		ServerRequest request = ServerRequest.create(servletRequest, Collections.emptyList());

		ForwardedRequestHeadersFilter filter = new ForwardedRequestHeadersFilter(".*");

		HttpHeaders headers = filter.apply(request.headers().asHttpHeaders(), request);

		assertThat(headers.get(FORWARDED_HEADER)).hasSize(1);

		List<Forwarded> forwardeds = ForwardedRequestHeadersFilter.parse(headers.get(FORWARDED_HEADER));

		assertThat(forwardeds).hasSize(1);
		Forwarded forwarded = forwardeds.get(0);

		assertThat(forwarded.getValues()).containsEntry("proto", "http")
			.containsEntry("for", "\"unresolvable-hostname:80\"");
	}

	@Test
	public void forwardedParsedCorrectly() {
		String[] valid = new String[] { "for=\"_gazonk\"", "for=192.0.2.60;proto=http;by=203.0.113.43",
				"for=192.0.2.43, for=198.51.100.17", "for=12.34.56.78;host=example.com;proto=https, for=23.45.67.89",
				"for=12.34.56.78, for=23.45.67.89;secret=egah2CGj55fSJFs, for=10.1.2.3",
				"For=\"[2001:db8:cafe::17]:4711\"", };

		List<List<Map<String, String>>> expectedFor = new ArrayList<>();
		expectedFor.add(Arrays.asList(map("for", "\"_gazonk\"")));
		expectedFor.add(Arrays.asList(map("for", "192.0.2.60", "proto", "http", "by", "203.0.113.43")));
		expectedFor.add(Arrays.asList(map("for", "192.0.2.43"), map("for", "198.51.100.17")));
		expectedFor.add(Arrays.asList(map("for", "12.34.56.78", "host", "example.com", "proto", "https"),
				map("for", "23.45.67.89")));
		expectedFor.add(Arrays.asList(map("for", "12.34.56.78"), map("for", "23.45.67.89", "secret", "egah2CGj55fSJFs"),
				map("for", "10.1.2.3")));
		expectedFor.add(Arrays.asList(map("for", "\"[2001:db8:cafe::17]:4711\"")));

		for (int i = 0; i < valid.length; i++) {
			String value = valid[i];
			// simulate spring's parsed headers
			String[] values = StringUtils.tokenizeToStringArray(value, ",");
			List<Forwarded> results = ForwardedRequestHeadersFilter.parse(Arrays.asList(values));
			// System.out.println("results: "+results);

			assertThat(results).hasSize(values.length);
			assertThat(results.get(0)).isNotNull();

			List<Map<String, String>> expected = expectedFor.get(i);
			// System.out.println("expected: "+Arrays.asList(expected));
			assertThat(expected).hasSize(results.size());

			for (int j = 0; j < results.size(); j++) {
				Forwarded forwarded = results.get(j);
				assertThat(forwarded.getValues()).hasSize(expected.get(j).size()).containsAllEntriesOf(expected.get(j));
			}
		}
	}

	@Test
	public void forwardedHeadersNotTrusted() throws Exception {
		MockHttpServletRequest servletRequest = MockMvcRequestBuilders.get("http://localhost/get")
			.remoteAddress("10.0.0.1:80")
			.header(HttpHeaders.HOST, "myhost")
			.buildRequest(null);
		servletRequest.setRemoteHost("10.0.0.1");
		ServerRequest request = ServerRequest.create(servletRequest, Collections.emptyList());

		ForwardedRequestHeadersFilter filter = new ForwardedRequestHeadersFilter("11\\.0\\.0\\..*");

		HttpHeaders headers = filter.apply(request.headers().asHttpHeaders(), request);

		assertThat(headers.headerNames()).contains(FORWARDED_HEADER);

		List<Forwarded> forwardeds = ForwardedRequestHeadersFilter.parse(headers.get(FORWARDED_HEADER));
		assertThat(forwardeds).hasSize(1);
		Forwarded forwarded = forwardeds.get(0);

		// check for appending the gateway's address
		assertThat(forwarded.getValues()).containsEntry("host", "myhost")
			.containsEntry("proto", "http")
			.containsEntry("for", "\"10.0.0.1:80\"");
	}

	// verify that existing forwarded header is not forwarded if not trusted
	@Test
	public void untrustedForwardedForNotAppended() throws Exception {
		MockHttpServletRequest servletRequest = MockMvcRequestBuilders.get("http://localhost/get")
			.remoteAddress("10.0.0.1:80")
			.header(HttpHeaders.HOST, "myhost")
			.header(FORWARDED_HEADER, "proto=http;host=myhost;for=\"127.0.0.1:80\",for=10.0.0.11")
			.buildRequest(null);
		servletRequest.setRemoteHost("10.0.0.1");
		ServerRequest request = ServerRequest.create(servletRequest, Collections.emptyList());

		ForwardedRequestHeadersFilter filter = new ForwardedRequestHeadersFilter("10\\.0\\.0\\..*");

		HttpHeaders headers = filter.apply(request.headers().asHttpHeaders(), request);

		assertThat(headers.headerNames()).contains(FORWARDED_HEADER);
		List<String> forwardedHeaders = headers.get(FORWARDED_HEADER);
		Optional<String> filtered = forwardedHeaders.stream().filter(value -> value.contains("127.0.0.1")).findFirst();
		assertThat(filtered).isEmpty();
		filtered = forwardedHeaders.stream().filter(value -> value.contains("10.0.0.11")).findFirst();
		assertThat(filtered).isNotEmpty();
	}

	@Test
	public void remoteAddressIsNullUnTrustedProxyNotAppended() throws Exception {
		MockHttpServletRequest servletRequest = MockMvcRequestBuilders.get("http://localhost/get")
			.header(HttpHeaders.HOST, "myhost")
			.header(FORWARDED_HEADER, "proto=http;host=myhost;for=88.0.0.1")
			.buildRequest(null);
		servletRequest.setRemoteAddr(null);
		ServerRequest request = ServerRequest.create(servletRequest, Collections.emptyList());

		ForwardedRequestHeadersFilter filter = new ForwardedRequestHeadersFilter("10\\.0\\.0\\..*");

		HttpHeaders headers = filter.apply(request.headers().asHttpHeaders(), request);

		assertThat(headers.headerNames()).contains(FORWARDED_HEADER);
		List<String> forwardedHeaders = headers.get(FORWARDED_HEADER);
		Optional<String> filtered = forwardedHeaders.stream().filter(value -> value.contains("88.0.0.1")).findFirst();
		assertThat(filtered).isEmpty();

		List<Forwarded> forwardeds = ForwardedRequestHeadersFilter.parse(headers.get(FORWARDED_HEADER));

		assertThat(forwardeds).hasSize(1);
		Forwarded forwarded = forwardeds.get(0);

		// check for appending the gateway's address
		assertThat(forwarded.getValues()).containsEntry("host", "myhost")
			.containsEntry("proto", "http")
			.containsEntry("for", "\"127.0.0.1:80\"");
	}

	@Test
	public void forwardedByIsAddedWhenEnabled() throws Exception {
		MockHttpServletRequest servletRequest = MockMvcRequestBuilders.get("http://localhost/get")
			.remoteAddress("10.0.0.1:80")
			.header(HttpHeaders.HOST, "myhost")
			.buildRequest(null);
		servletRequest.setRemoteHost("10.0.0.1");
		servletRequest.setServerPort(80);
		ServerRequest request = ServerRequest.create(servletRequest, Collections.emptyList());

		ForwardedRequestHeadersFilter filter = new ForwardedRequestHeadersFilter(".*", true);

		HttpHeaders headers = filter.apply(request.headers().asHttpHeaders(), request);

		List<Forwarded> forwardeds = ForwardedRequestHeadersFilter.parse(headers.get(FORWARDED_HEADER));
		assertThat(forwardeds).hasSize(1);
		Forwarded forwarded = forwardeds.get(0);

		InetAddress localHost = InetAddress.getLocalHost();
		String expectedByValue = localHost.getHostAddress();
		if (localHost instanceof java.net.Inet6Address) {
			expectedByValue = "\"[" + expectedByValue + "]:80\"";
		}
		else {
			expectedByValue = "\"" + expectedByValue + ":80\"";
		}
		assertThat(forwarded.get("by")).isEqualTo(expectedByValue);
	}

	@Test
	public void forwardedByWithPortIsAdded() {
		MockHttpServletRequest servletRequest = MockMvcRequestBuilders.get("http://localhost:8080/get")
			.remoteAddress("10.0.0.1:80")
			.header(HttpHeaders.HOST, "myhost")
			.buildRequest(null);
		servletRequest.setRemoteHost("10.0.0.1");
		servletRequest.setServerPort(8080);
		ServerRequest request = ServerRequest.create(servletRequest, Collections.emptyList());

		ForwardedRequestHeadersFilter filter = new ForwardedRequestHeadersFilter(".*", true);

		HttpHeaders headers = filter.apply(request.headers().asHttpHeaders(), request);

		List<Forwarded> forwardeds = ForwardedRequestHeadersFilter.parse(headers.get(FORWARDED_HEADER));
		assertThat(forwardeds).hasSize(1);
		Forwarded forwarded = forwardeds.get(0);

		assertThat(forwarded.get("by")).isNotNull().contains(":8080");
	}

	@Test
	public void forwardedByNotAddedWhenDisabled() {
		MockHttpServletRequest servletRequest = MockMvcRequestBuilders.get("http://localhost/get")
			.remoteAddress("10.0.0.1:80")
			.header(HttpHeaders.HOST, "myhost")
			.buildRequest(null);
		servletRequest.setRemoteHost("10.0.0.1");
		ServerRequest request = ServerRequest.create(servletRequest, Collections.emptyList());

		ForwardedRequestHeadersFilter filter = new ForwardedRequestHeadersFilter(".*");

		HttpHeaders headers = filter.apply(request.headers().asHttpHeaders(), request);

		List<Forwarded> forwardeds = ForwardedRequestHeadersFilter.parse(headers.get(FORWARDED_HEADER));
		assertThat(forwardeds).hasSize(1);
		Forwarded forwarded = forwardeds.get(0);

		assertThat(forwarded.get("by")).isNull();
	}

}
