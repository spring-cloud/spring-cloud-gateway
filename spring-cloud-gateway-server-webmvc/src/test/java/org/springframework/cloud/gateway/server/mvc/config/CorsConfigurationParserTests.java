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

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import org.junit.jupiter.api.Test;

import org.springframework.web.cors.CorsConfiguration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;

/**
 * Unit tests for {@link CorsConfigurationParser}.
 *
 * @author Fatih Celik
 */
class CorsConfigurationParserTests {

	@Test
	void mapReturnsEmptyWhenMetadataIsNullOrEmpty() {
		assertThat(CorsConfigurationParser.map(null)).isEmpty();
		assertThat(CorsConfigurationParser.map(Map.of())).isEmpty();
		assertThat(CorsConfigurationParser.map(Map.of("other", "value"))).isEmpty();
		assertThat(CorsConfigurationParser.map(Map.of("cors", Map.of()))).isEmpty();
		assertThat(CorsConfigurationParser.map(Map.of("cors", "invalid"))).isEmpty();
	}

	@Test
	void mapParsesTypedYamlMetadata() {
		Map<String, Object> corsMetadata = new LinkedHashMap<>();
		corsMetadata.put("allowedOrigins", "https://domain.com");
		corsMetadata.put("allowedOriginPatterns", List.of("https://*.spring.io"));
		Map<String, Object> allowedMethodsMap = new LinkedHashMap<>();
		allowedMethodsMap.put("0", "GET");
		allowedMethodsMap.put("1", "POST");
		corsMetadata.put("allowedMethods", allowedMethodsMap);
		corsMetadata.put("allowedHeaders", List.of("X-Custom-Header", "Authorization"));
		corsMetadata.put("exposedHeaders", "X-Exposed");
		corsMetadata.put("allowCredentials", true);
		corsMetadata.put("maxAge", 30);

		Optional<CorsConfiguration> result = CorsConfigurationParser.map(Map.of("cors", corsMetadata));

		assertThat(result).isPresent();
		CorsConfiguration config = result.get();
		assertThat(config.getAllowedOrigins()).containsExactly("https://domain.com");
		assertThat(config.getAllowedOriginPatterns()).containsExactly("https://*.spring.io");
		assertThat(config.getAllowedMethods()).containsExactly("GET", "POST");
		assertThat(config.getAllowedHeaders()).containsExactly("X-Custom-Header", "Authorization");
		assertThat(config.getExposedHeaders()).containsExactly("X-Exposed");
		assertThat(config.getAllowCredentials()).isTrue();
		assertThat(config.getMaxAge()).isEqualTo(30L);
	}

	@Test
	void mapParsesStringValuesFromProperties() {
		Map<String, Object> corsMetadata = new LinkedHashMap<>();
		corsMetadata.put("allowedOrigins", "https://a.example.com, https://b.example.com");
		corsMetadata.put("allowedMethods", "GET, POST, PUT");
		corsMetadata.put("allowCredentials", "true");
		corsMetadata.put("maxAge", "120");

		Optional<CorsConfiguration> result = CorsConfigurationParser.map(Map.of("cors", corsMetadata));

		assertThat(result).isPresent();
		CorsConfiguration config = result.get();
		assertThat(config.getAllowedOrigins()).containsExactly("https://a.example.com", "https://b.example.com");
		assertThat(config.getAllowedMethods()).containsExactly("GET", "POST", "PUT");
		assertThat(config.getAllowCredentials()).isTrue();
		assertThat(config.getMaxAge()).isEqualTo(120L);
	}

	@Test
	void mapRejectsInvalidBooleanAndMaxAgeValues() {
		assertThatIllegalArgumentException()
			.isThrownBy(() -> CorsConfigurationParser.map(Map.of("cors", Map.of("allowCredentials", "not-a-bool"))));
		assertThatIllegalArgumentException()
			.isThrownBy(() -> CorsConfigurationParser.map(Map.of("cors", Map.of("maxAge", "not-a-number"))));
	}

	@Test
	void extractPathPatternsHandlesSingleMultiAndMissingPredicates() {
		RouteProperties noPredicateRoute = new RouteProperties();
		assertThat(CorsConfigurationParser.extractPathPatterns(noPredicateRoute)).containsExactly("/**");

		RouteProperties singlePathRoute = new RouteProperties();
		singlePathRoute.setPredicates(List.of(new PredicateProperties("Path=/api/**")));
		assertThat(CorsConfigurationParser.extractPathPatterns(singlePathRoute)).containsExactly("/api/**");

		RouteProperties multiPathRoute = new RouteProperties();
		multiPathRoute.setPredicates(List.of(new PredicateProperties("Path=/v1/**,/v2/**")));
		assertThat(CorsConfigurationParser.extractPathPatterns(multiPathRoute)).containsExactly("/v1/**", "/v2/**");

		RouteProperties nonPathPredicateRoute = new RouteProperties();
		nonPathPredicateRoute.setPredicates(List.of(new PredicateProperties("Host=*.example.com")));
		assertThat(CorsConfigurationParser.extractPathPatterns(nonPathPredicateRoute)).containsExactly("/**");
	}

}
