/*
 * Copyright 2025-present the original author or authors.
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

package org.springframework.cloud.gateway.server.mvc.config;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import org.jspecify.annotations.Nullable;

import org.springframework.util.CollectionUtils;
import org.springframework.util.StringUtils;
import org.springframework.web.cors.CorsConfiguration;

/**
 * Utility class to map Gateway route CORS metadata to Spring's {@link CorsConfiguration}.
 *
 * @author Fatih Celik
 */
public final class CorsConfigurationParser {

	private static final String CORS_METADATA_KEY = "cors";

	private static final String ALL_PATHS = "/**";

	private CorsConfigurationParser() {
	}

	/**
	 * Parses the route metadata map and extracts the CORS configuration if present.
	 * @param metadata the metadata map associated with a route
	 * @return an {@link Optional} containing the mapped {@link CorsConfiguration}, or
	 * empty if not found
	 */
	public static Optional<CorsConfiguration> map(@Nullable Map<String, Object> metadata) {
		if (CollectionUtils.isEmpty(metadata)) {
			return Optional.empty();
		}

		Object rawCors = metadata.get(CORS_METADATA_KEY);
		if (!(rawCors instanceof Map<?, ?> corsMetadata) || corsMetadata.isEmpty()) {
			return Optional.empty();
		}

		CorsConfiguration corsConfiguration = new CorsConfiguration();

		findValue(corsMetadata, "allowCredentials")
			.ifPresent(value -> corsConfiguration.setAllowCredentials(asBoolean(value)));
		findValue(corsMetadata, "allowedHeaders")
			.ifPresent(value -> corsConfiguration.setAllowedHeaders(asList(value)));
		findValue(corsMetadata, "allowedMethods")
			.ifPresent(value -> corsConfiguration.setAllowedMethods(asList(value)));
		findValue(corsMetadata, "allowedOriginPatterns")
			.ifPresent(value -> corsConfiguration.setAllowedOriginPatterns(asList(value)));
		findValue(corsMetadata, "allowedOrigins")
			.ifPresent(value -> corsConfiguration.setAllowedOrigins(asList(value)));
		findValue(corsMetadata, "exposedHeaders")
			.ifPresent(value -> corsConfiguration.setExposedHeaders(asList(value)));
		findValue(corsMetadata, "maxAge").ifPresent(value -> corsConfiguration.setMaxAge(asLong(value)));

		return Optional.of(corsConfiguration);
	}

	/**
	 * Extracts all path patterns from Path predicates on the route if they exist.
	 * Defaults to {@code "/**"} if no Path predicate with patterns is found.
	 * @param route the route properties to inspect
	 * @return a non-empty list of extracted path patterns or {@code ["/**"]}
	 */
	public static List<String> extractPathPatterns(RouteProperties route) {
		List<String> patterns = new ArrayList<>();
		if (!CollectionUtils.isEmpty(route.getPredicates())) {
			for (PredicateProperties predicate : route.getPredicates()) {
				if ("Path".equalsIgnoreCase(predicate.getName()) && !CollectionUtils.isEmpty(predicate.getArgs())) {
					for (String arg : predicate.getArgs().values()) {
						if (StringUtils.hasText(arg)) {
							patterns.add(arg.trim());
						}
					}
				}
			}
		}
		return patterns.isEmpty() ? List.of(ALL_PATHS) : patterns;
	}

	private static Optional<Object> findValue(Map<?, ?> metadata, String key) {
		return Optional.ofNullable(metadata.get(key));
	}

	private static Boolean asBoolean(Object value) {
		if (value instanceof Boolean bool) {
			return bool;
		}
		if (value instanceof String str) {
			String trimmed = str.trim();
			if ("true".equalsIgnoreCase(trimmed)) {
				return Boolean.TRUE;
			}
			if ("false".equalsIgnoreCase(trimmed)) {
				return Boolean.FALSE;
			}
			throw new IllegalArgumentException("Invalid boolean value for CORS configuration: " + str);
		}
		throw new IllegalArgumentException(
				"Unsupported boolean value type for CORS configuration: " + value.getClass().getName());
	}

	private static List<String> asList(Object value) {
		if (value instanceof String val) {
			return Arrays.stream(StringUtils.commaDelimitedListToStringArray(val))
				.map(String::trim)
				.filter(StringUtils::hasText)
				.toList();
		}
		if (value instanceof Collection<?> collection) {
			List<String> result = new ArrayList<>(collection.size());
			for (Object item : collection) {
				if (item != null) {
					result.add(item.toString());
				}
			}
			return result;
		}
		if (value instanceof Map<?, ?> map) {
			List<String> result = new ArrayList<>(map.size());
			for (Object item : map.values()) {
				if (item != null) {
					result.add(item.toString());
				}
			}
			return result;
		}
		throw new IllegalArgumentException(
				"Unsupported list value type for CORS configuration: " + value.getClass().getName());
	}

	private static Long asLong(Object value) {
		if (value instanceof Number number) {
			return number.longValue();
		}
		if (value instanceof String str) {
			return Long.valueOf(str.trim());
		}
		throw new IllegalArgumentException(
				"Unsupported numeric value type for CORS configuration: " + value.getClass().getName());
	}

}
