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

import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.URI;
import java.net.UnknownHostException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.apache.commons.logging.Log;
import org.apache.commons.logging.LogFactory;
import org.jspecify.annotations.Nullable;

import org.springframework.cloud.gateway.server.mvc.config.GatewayMvcProperties;
import org.springframework.core.Ordered;
import org.springframework.core.log.LogMessage;
import org.springframework.http.HttpHeaders;
import org.springframework.util.CollectionUtils;
import org.springframework.util.LinkedCaseInsensitiveMap;
import org.springframework.util.ObjectUtils;
import org.springframework.util.StringUtils;
import org.springframework.web.servlet.function.ServerRequest;

import static org.springframework.cloud.gateway.server.mvc.filter.RemoveForwardedRequestHeadersFilter.removeForwardedHeaders;

/**
 * Filter that creates RFC 7239 compliant Forwarded headers to send to downstream
 * services.
 *
 * <p>
 * This filter adds Forwarded headers containing information about the original request,
 * including the client address (for), request protocol (proto), host header (host), and
 * optionally the proxy interface that received the request (by).
 *
 * <p>
 * The filter validates that proxies are trusted using a regular expression pattern
 * configured via {@code spring.cloud.gateway.server.webmvc.trusted-proxies}.
 *
 * @author raccoonback
 * @see <a href="https://tools.ietf.org/html/rfc7239">RFC 7239: Forwarded HTTP
 * Extension</a>
 */
public class ForwardedRequestHeadersFilter implements HttpHeadersFilter.RequestHttpHeadersFilter, Ordered {

	private static final Log log = LogFactory.getLog(ForwardedRequestHeadersFilter.class);

	/**
	 * Forwarded header.
	 */
	public static final String FORWARDED_HEADER = "Forwarded";

	private boolean forwardedByEnabled = false;

	private final TrustedProxies trustedProxies;

	@Deprecated
	public ForwardedRequestHeadersFilter() {
		trustedProxies = s -> true;
		log.warn(GatewayMvcProperties.PREFIX
				+ ".trusted-proxies is not set. Using deprecated Constructor. Untrusted hosts might be added to Forwarded header.");
	}

	/**
	 * Creates a new ForwardedRequestHeadersFilter with the specified trusted proxies
	 * pattern.
	 * @param trustedProxiesRegex regular expression pattern to match trusted proxy
	 * addresses
	 */
	public ForwardedRequestHeadersFilter(String trustedProxiesRegex) {
		this(trustedProxiesRegex, false);
	}

	/**
	 * Creates a new ForwardedRequestHeadersFilter with the specified trusted proxies
	 * pattern and forwarded-by enabled flag.
	 * @param trustedProxiesRegex regular expression pattern to match trusted proxy
	 * addresses
	 * @param forwardedByEnabled whether to include the "by" parameter in the Forwarded
	 * header
	 */
	public ForwardedRequestHeadersFilter(String trustedProxiesRegex, boolean forwardedByEnabled) {
		this.trustedProxies = TrustedProxies.from(trustedProxiesRegex);
		this.forwardedByEnabled = forwardedByEnabled;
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
				forwardeds.add(forwarded);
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

	@Override
	public int getOrder() {
		return 0;
	}

	@Override
	public HttpHeaders apply(HttpHeaders input, ServerRequest request) {

		HttpHeaders original = input;

		if (request.servletRequest().getRemoteAddr() != null
				&& !trustedProxies.isTrusted(request.servletRequest().getRemoteAddr())) {
			log.trace(LogMessage.format("Remote address not trusted. pattern %s remote address %s", trustedProxies,
					request.servletRequest().getRemoteHost()));
			original = removeForwardedHeaders(input, request);
		}

		HttpHeaders updated = new HttpHeaders();

		// copy all headers except Forwarded
		for (Map.Entry<String, List<String>> entry : original.headerSet()) {
			if (!entry.getKey().equalsIgnoreCase(FORWARDED_HEADER)) {
				updated.addAll(entry.getKey(), entry.getValue());
			}
		}

		List<String> forwardedHeader = original.get(FORWARDED_HEADER);
		if (forwardedHeader != null) {
			List<Forwarded> forwardeds = parse(forwardedHeader);

			for (Forwarded f : forwardeds) {
				// preserve existing forwarded entries that do not contain a "for" value
				if (f.get("for") == null || trustedProxies.isTrusted(f.get("for"))) {
					updated.add(FORWARDED_HEADER, f.toHeaderValue());
				}
			}
		}

		// TODO: add new forwarded
		URI uri = request.uri();
		String host = toHostValue(uri, original.getFirst(HttpHeaders.HOST));

		Forwarded forwarded = new Forwarded();
		if (host != null) {
			forwarded.put("host", host);
		}
		forwarded.put("proto", uri.getScheme());

		request.remoteAddress().ifPresent(remoteAddress -> {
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
			if (port >= 0 && !forValue.endsWith(":" + port)) {
				forValue = forValue + ":" + port;
			}
			forwarded.put("for", forValue);
		});

		if (forwardedByEnabled) {
			addForwardedByHeader(forwarded, request);
		}

		updated.add(FORWARDED_HEADER, forwarded.toHeaderValue());

		return updated;
	}

	/**
	 * Derives the {@code host} value from the request URI so that it is consistent with
	 * {@code proto} and {@code for}, which also reflect any forwarded information already
	 * applied to the request (e.g. by {@code ForwardedHeaderFilter}). Falls back to the
	 * {@code Host} header if the URI has no host.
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

	private void addForwardedByHeader(Forwarded forwarded, ServerRequest request) {
		try {
			int serverPort = request.servletRequest().getServerPort();
			addForwardedBy(forwarded, InetAddress.getLocalHost(), serverPort);
		}
		catch (UnknownHostException e) {
			log.warn("Can not resolve host address, skipping Forwarded 'by' header", e);
		}
	}

	private void addForwardedBy(Forwarded forwarded, @Nullable InetAddress localAddress, int serverPort) {
		if (localAddress != null) {
			String byValue = localAddress.getHostAddress();
			if (localAddress instanceof Inet6Address) {
				byValue = "[" + byValue + "]";
			}
			if (serverPort > 0) {
				byValue = byValue + ":" + serverPort;
			}
			forwarded.put("by", byValue);
		}
	}

	@SuppressWarnings("NullAway")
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

		public String get(String key) {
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
				if (builder.length() > 0) {
					builder.append(SEMICOLON);
				}
				builder.append(entry.getKey()).append(EQUALS).append(entry.getValue());
			}
			return builder.toString();
		}

	}

}
