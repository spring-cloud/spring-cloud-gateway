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

/*
 * Copyright (c) 2020-2023 VMware, Inc. or its affiliates, All Rights Reserved.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *   https://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package org.springframework.cloud.gateway.config;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.BiFunction;

import io.netty.handler.codec.http.HttpRequest;
import reactor.netty.http.server.ConnectionInfo;
import reactor.netty.transport.AddressUtils;

import static reactor.netty.http.server.ConnectionInfo.getDefaultHostPort;

/**
 * Default implementation for handling {@code X-Forwarded}/{@code Forwarded} headers.
 *
 * @author Andrey Shlykov
 * @since 0.9.12
 */
final class DefaultNettyHttpForwardedHeaderHandler implements BiFunction<ConnectionInfo, HttpRequest, ConnectionInfo> {

	static final DefaultNettyHttpForwardedHeaderHandler INSTANCE = new DefaultNettyHttpForwardedHeaderHandler();

	static final String FORWARDED_HEADER = "Forwarded";
	static final String X_FORWARDED_IP_HEADER = "X-Forwarded-For";
	static final String X_FORWARDED_HOST_HEADER = "X-Forwarded-Host";
	static final String X_FORWARDED_PORT_HEADER = "X-Forwarded-Port";
	static final String X_FORWARDED_PROTO_HEADER = "X-Forwarded-Proto";

	/**
	 * Specifies whether the Http Server applies a strict {@code Forwarded} header
	 * validation. By default, it is enabled and strict validation is used.
	 * @since 1.0.8
	 * @deprecated The system property is used for backwards compatibility and will be
	 * removed in version 1.2.0.
	 */
	@Deprecated
	static final String FORWARDED_HEADER_VALIDATION = "reactor.netty.http.server.forwarded.strictValidation";
	static final boolean DEFAULT_FORWARDED_HEADER_VALIDATION = Boolean
		.parseBoolean(System.getProperty(FORWARDED_HEADER_VALIDATION, "true"));

	@Override
	public ConnectionInfo apply(ConnectionInfo connectionInfo, HttpRequest request) {
		String forwardedHeader = request.headers().get(FORWARDED_HEADER);
		if (forwardedHeader != null) {
			return parseForwardedInfo(connectionInfo, forwardedHeader);
		}
		return parseXForwardedInfo(connectionInfo, request);
	}

	private ConnectionInfo parseForwardedInfo(ConnectionInfo connectionInfo, String forwardedHeader) {
		Map<String, String> forwarded = parseFirstElement(forwardedHeader);
		String proto = forwarded.get("proto");
		if (proto != null) {
			connectionInfo = connectionInfo.withScheme(proto);
		}
		String host = forwarded.get("host");
		if (host != null) {
			connectionInfo = connectionInfo.withHostAddress(AddressUtils.parseAddress(host,
					getDefaultHostPort(connectionInfo.getScheme()), DEFAULT_FORWARDED_HEADER_VALIDATION));
		}
		String forValue = forwarded.get("for");
		if (forValue != null) {
			connectionInfo = connectionInfo.withRemoteAddress(AddressUtils.parseAddress(forValue,
					connectionInfo.getRemoteAddress().getPort(), DEFAULT_FORWARDED_HEADER_VALIDATION));
		}
		return connectionInfo;
	}

	/**
	 * Parses the first element of a {@code Forwarded} header (RFC 7239 section 4) into
	 * its parameters. Delimiters inside quoted-strings are not treated as delimiters,
	 * parameter names are matched exactly (case-insensitively), and values are unquoted.
	 * If a parameter occurs more than once, the first occurrence wins.
	 */
	/* for testing */ static Map<String, String> parseFirstElement(String forwardedHeader) {
		Map<String, String> result = new HashMap<>();
		String[] elements = splitOutsideQuotes(forwardedHeader, ',');
		if (elements.length == 0) {
			return result;
		}
		for (String pair : splitOutsideQuotes(elements[0], ';')) {
			int idx = pair.indexOf('=');
			if (idx <= 0) {
				continue;
			}
			String name = pair.substring(0, idx).trim().toLowerCase(Locale.ROOT);
			String value = unquote(pair.substring(idx + 1).trim()).trim();
			if (!value.isEmpty()) {
				result.putIfAbsent(name, value);
			}
		}
		return result;
	}

	/**
	 * Splits on the delimiter, ignoring delimiters inside quoted-strings, where {@code \}
	 * escapes the next character. Tokens are trimmed and empty tokens are dropped. An
	 * unterminated quote swallows the rest of the input.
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

	/**
	 * Removes the surrounding quotes of a quoted-string and resolves quoted-pairs. Values
	 * that are not a complete quoted-string are returned unchanged.
	 */
	/* for testing */ static String unquote(String value) {
		if (value.length() < 2 || value.charAt(0) != '"' || value.charAt(value.length() - 1) != '"') {
			return value;
		}
		StringBuilder unquoted = new StringBuilder(value.length());
		for (int i = 1; i < value.length() - 1; i++) {
			char c = value.charAt(i);
			if (c == '\\' && i + 1 < value.length() - 1) {
				c = value.charAt(++i);
			}
			unquoted.append(c);
		}
		return unquoted.toString();
	}

	private ConnectionInfo parseXForwardedInfo(ConnectionInfo connectionInfo, HttpRequest request) {
		String ipHeader = request.headers().get(X_FORWARDED_IP_HEADER);
		if (ipHeader != null) {
			connectionInfo = connectionInfo.withRemoteAddress(
					AddressUtils.parseAddress(ipHeader.split(",", 2)[0], connectionInfo.getRemoteAddress().getPort()));
		}
		String protoHeader = request.headers().get(X_FORWARDED_PROTO_HEADER);
		if (protoHeader != null) {
			connectionInfo = connectionInfo.withScheme(protoHeader.split(",", 2)[0].trim());
		}
		String hostHeader = request.headers().get(X_FORWARDED_HOST_HEADER);
		if (hostHeader != null) {
			connectionInfo = connectionInfo
				.withHostAddress(AddressUtils.parseAddress(hostHeader.split(",", 2)[0].trim(),
						getDefaultHostPort(connectionInfo.getScheme()), DEFAULT_FORWARDED_HEADER_VALIDATION));
		}

		String portHeader = request.headers().get(X_FORWARDED_PORT_HEADER);
		if (portHeader != null && !portHeader.isEmpty()) {
			String portStr = portHeader.split(",", 2)[0].trim();
			if (portStr.chars().allMatch(Character::isDigit)) {
				int port = Integer.parseInt(portStr);
				connectionInfo = connectionInfo.withHostAddress(
						AddressUtils.createUnresolved(connectionInfo.getHostAddress().getHostString(), port),
						connectionInfo.getHostName(), port);
			}
			else if (DEFAULT_FORWARDED_HEADER_VALIDATION) {
				throw new IllegalArgumentException("Failed to parse a port from " + portHeader);
			}
		}
		return connectionInfo;
	}

}
