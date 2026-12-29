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

package org.springframework.cloud.gateway.filter.headers;

import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.UnknownHostException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.apache.commons.logging.Log;
import org.apache.commons.logging.LogFactory;
import org.jspecify.annotations.Nullable;

import org.springframework.cloud.gateway.config.GatewayProperties;
import org.springframework.core.Ordered;
import org.springframework.core.log.LogMessage;
import org.springframework.http.HttpHeaders;
import org.springframework.http.server.reactive.ServerHttpRequest;
import org.springframework.util.CollectionUtils;
import org.springframework.util.LinkedCaseInsensitiveMap;
import org.springframework.util.ObjectUtils;
import org.springframework.util.StringUtils;
import org.springframework.web.server.ServerWebExchange;

import static org.springframework.cloud.gateway.filter.headers.RemoveForwardedHeadersFilter.removeForwardedHeaders;

/**
 * @author Olga Maciaszek-Sharma
 * @author Tillmann Heigel
 */
public class ForwardedHeadersFilter implements HttpHeadersFilter, Ordered {

	private static final Log log = LogFactory.getLog(ForwardedHeadersFilter.class);

	private @Nullable Integer serverPort;

	private final Log logger = LogFactory.getLog(getClass());

	private boolean forwardedByEnabled = false;

	/**
	 * Forwarded header.
	 */
	public static final String FORWARDED_HEADER = "Forwarded";

	private final TrustedProxies trustedProxies;

	@Deprecated
	public ForwardedHeadersFilter() {
		trustedProxies = s -> true;
		log.warn(GatewayProperties.PREFIX
				+ ".trusted-proxies is not set. Using deprecated Constructor. Untrusted hosts might be added to Forwarded header.");
	}

	public ForwardedHeadersFilter(String trustedProxiesRegex) {
		trustedProxies = TrustedProxies.from(trustedProxiesRegex);
	}

	/**
	 * Splits on the delimiter, ignoring delimiters inside quoted-strings (RFC 7239
	 * section 4), where {@code \} escapes the next character. Tokens are trimmed and
	 * empty tokens are dropped. An unterminated quote swallows the rest of the input.
	 */
	/* for testing */ static String[] splitOutsideQuotes(String value, char delimiter) {
		List<String> tokens = new ArrayList<>();
		StringBuilder current = new StringBuilder();
		boolean quoted = false;
		for (int i = 0; i < value.length(); i++) {
			char c = value.charAt(i);
			if (quoted && c == '\\' && i + 1 < value.length()) {
				current.append(c).append(value.charAt(++i));
				continue;
			}
			if (c == '"') {
				quoted = !quoted;
			}
			if (c == delimiter && !quoted) {
				addToken(tokens, current);
				current.setLength(0);
			}
			else {
				current.append(c);
			}
		}
		addToken(tokens, current);
		return tokens.toArray(new String[0]);
	}

	private static void addToken(List<String> tokens, StringBuilder current) {
		String token = current.toString().trim();
		if (!token.isEmpty()) {
			tokens.add(token);
		}
	}

	/* for testing */
	static List<Forwarded> parse(List<String> values) {
		ArrayList<Forwarded> forwardeds = new ArrayList<>();
		if (CollectionUtils.isEmpty(values)) {
			return forwardeds;
		}
		for (String value : values) {
			String[] forwardedValues = splitOutsideQuotes(value, ',');
			for (String forwardedValue : forwardedValues) {
				Forwarded forwarded = parse(forwardedValue);
				if (forwarded != null) {
					forwardeds.add(forwarded);
				}
			}
		}
		return forwardeds;
	}

	/* for testing */
	static @Nullable Forwarded parse(String value) {
		String[] pairs = splitOutsideQuotes(value, ';');

		LinkedCaseInsensitiveMap<String> result = splitIntoCaseInsensitiveMap(pairs);
		if (result == null) {
			return null;
		}

		Forwarded forwarded = new Forwarded(result);

		return forwarded;
	}

	/* for testing */ static @Nullable LinkedCaseInsensitiveMap<String> splitIntoCaseInsensitiveMap(String[] pairs) {
		if (ObjectUtils.isEmpty(pairs)) {
			return null;
		}

		LinkedCaseInsensitiveMap<String> result = new LinkedCaseInsensitiveMap<>();
		for (String element : pairs) {
			String[] splittedElement = StringUtils.split(element, "=");
			if (splittedElement == null) {
				continue;
			}
			result.put(splittedElement[0].trim(), splittedElement[1].trim());
		}
		return result;
	}

	public void setForwardedByEnabled(boolean forwardedByEnabled) {
		this.forwardedByEnabled = forwardedByEnabled;
	}

	public void setServerPort(Integer serverPort) {
		this.serverPort = serverPort;
	}

	@Override
	public int getOrder() {
		return 0;
	}

	@Override
	public HttpHeaders filter(HttpHeaders input, ServerWebExchange exchange) {
		ServerHttpRequest request = exchange.getRequest();

		HttpHeaders original = input;

		if (request.getRemoteAddress() != null
				&& !trustedProxies.isTrusted(request.getRemoteAddress().getHostString())) {
			log.trace(LogMessage.format("Remote address not trusted. pattern %s remote address %s", trustedProxies,
					request.getRemoteAddress()));
			original = removeForwardedHeaders(input, exchange);
		}

		HttpHeaders updated = new HttpHeaders();

		// copy all headers except Forwarded
		for (Map.Entry<String, List<String>> entry : original.headerSet()) {
			if (!entry.getKey().equalsIgnoreCase(FORWARDED_HEADER)) {
				updated.addAll(entry.getKey(), entry.getValue());
			}
		}

		List<String> forwardedHeaders = original.get(FORWARDED_HEADER);
		if (forwardedHeaders == null) {
			forwardedHeaders = List.of();
		}
		List<Forwarded> forwardeds = parse(forwardedHeaders);

		for (Forwarded f : forwardeds) {
			// Per RFC 7239 section 4, every Forwarded pair parameter, including
			// "for", is optional, so an entry must not be dropped just because it
			// has no "for" value. When a "for" value is present, still only keep
			// the entry if it matches trustedProxies. Entries that reach this
			// point already came from a request whose immediate remote address
			// was trusted (untrusted remote addresses have all Forwarded headers
			// stripped above), so this is only an extra check for the "for" value
			// specifically, not a general trust gate.
			String forValue = f.get("for");
			if (forValue == null || trustedProxies.isTrusted(forValue)) {
				updated.add(FORWARDED_HEADER, f.toHeaderValue());
			}
		}

		// TODO: add new forwarded
		URI uri = request.getURI();
		String host = toHostValue(uri, original.getFirst(HttpHeaders.HOST));
		Forwarded forwarded = new Forwarded().put("proto", uri.getScheme());
		if (host != null) {
			forwarded.put("host", host);
		}

		InetSocketAddress remoteAddress = request.getRemoteAddress();
		// TODO: only add if "remoteAddress" value matches trustedProxies
		if (remoteAddress != null) {
			// If remoteAddress is unresolved, calling getHostAddress() would cause a
			// NullPointerException.
			String forValue;
			if (remoteAddress.isUnresolved()) {
				forValue = remoteAddress.getHostName();
			}
			else {
				InetAddress address = remoteAddress.getAddress();
				forValue = remoteAddress.getAddress().getHostAddress();
				if (address instanceof Inet6Address) {
					forValue = "[" + forValue + "]";
				}
			}
			// at this point remote address is trusted because of check at the beginning
			// of the method
			int port = remoteAddress.getPort();
			if (port >= 0) {
				forValue = forValue + ":" + port;
			}
			forwarded.put("for", forValue);
		}

		if (forwardedByEnabled) {
			addForwardedByHeader(forwarded);
		}

		updated.add(FORWARDED_HEADER, forwarded.toHeaderValue());

		return updated;
	}

	/**
	 * Derives the {@code host} value from the request URI so that it is consistent with
	 * {@code proto} and {@code for}, which also reflect any forwarded information already
	 * applied to the request (e.g. by {@code ForwardedHeaderTransformer}). Falls back to
	 * the {@code Host} header if the URI has no host.
	 */
	private static @Nullable String toHostValue(URI uri, @Nullable String hostHeader) {
		String host = uri.getHost();
		if (host == null) {
			return hostHeader;
		}
		int port = uri.getPort();
		String scheme = uri.getScheme();
		if (port < 0 || (port == 80 && "http".equals(scheme)) || (port == 443 && "https".equals(scheme))) {
			return host;
		}
		return host + ":" + port;
	}

	private void addForwardedByHeader(Forwarded forwarded) {
		try {
			addForwardedBy(forwarded, InetAddress.getLocalHost());
		}
		catch (UnknownHostException e) {
			this.logger.warn("Can not resolve host address, skipping Forwarded 'by' header", e);
		}
	}

	/* visible for testing */ void addForwardedBy(Forwarded forwarded, InetAddress localAddress) {
		if (localAddress != null) {
			String byValue = localAddress.getHostAddress();
			if (localAddress instanceof Inet6Address) {
				byValue = "[" + byValue + "]";
			}
			if (serverPort != null && serverPort > 0) {
				byValue = byValue + ":" + serverPort;
			}
			forwarded.put("by", byValue);
		}
	}

	/* for testing */ static class Forwarded {

		private static final char EQUALS = '=';

		private static final char SEMICOLON = ';';

		private final Map<String, String> values;

		Forwarded() {
			this.values = new HashMap<>();
		}

		Forwarded(Map<String, String> values) {
			this.values = values;
		}

		public Forwarded put(String key, String value) {
			this.values.put(key, quoteIfNeeded(value));
			return this;
		}

		/**
		 * Quotes the value (RFC 7239 section 4) unless it is a valid RFC 7230 token,
		 * escaping {@code \} and {@code "} inside the quoted-string. This keeps
		 * characters such as {@code ;} and {@code ,} (legal in a Host header) from being
		 * interpreted as Forwarded delimiters.
		 */
		private String quoteIfNeeded(String s) {
			if (s == null || isToken(s)) {
				return s;
			}
			StringBuilder quoted = new StringBuilder(s.length() + 2).append('"');
			for (int i = 0; i < s.length(); i++) {
				char c = s.charAt(i);
				if (c == '"' || c == '\\') {
					quoted.append('\\');
				}
				quoted.append(c);
			}
			return quoted.append('"').toString();
		}

		private static boolean isToken(String s) {
			if (s.isEmpty()) {
				return false;
			}
			for (int i = 0; i < s.length(); i++) {
				char c = s.charAt(i);
				boolean tchar = (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9')
						|| "!#$%&'*+-.^_`|~".indexOf(c) >= 0;
				if (!tchar) {
					return false;
				}
			}
			return true;
		}

		public @Nullable String get(String key) {
			return this.values.get(key);
		}

		/* for testing */ Map<String, String> getValues() {
			return this.values;
		}

		@Override
		public String toString() {
			return "Forwarded{" + "values=" + this.values + '}';
		}

		public String toHeaderValue() {
			StringBuilder builder = new StringBuilder();
			for (Map.Entry<String, String> entry : this.values.entrySet()) {
				if (!builder.isEmpty()) {
					builder.append(SEMICOLON);
				}
				builder.append(entry.getKey()).append(EQUALS).append(entry.getValue());
			}
			return builder.toString();
		}

	}

}
