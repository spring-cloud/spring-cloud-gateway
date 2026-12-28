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

import java.util.Collection;
import java.util.List;

import org.springframework.util.CollectionUtils;
import org.springframework.web.cors.UrlBasedCorsConfigurationSource;
import org.springframework.web.util.pattern.PathPatternParser;

import static org.springframework.cloud.gateway.server.mvc.config.CorsConfigurationParser.extractPathPatterns;

/**
 * Builder for constructing a {@link UrlBasedCorsConfigurationSource} from Gateway MVC
 * properties and programmatic {@link GatewayMvcCorsConfigurer} beans. Uses
 * {@link PathPatternParser} for path matching.
 *
 * @author Fatih Celik
 */
public final class GatewayCorsConfigurationSourceBuilder {

	private GatewayCorsConfigurationSourceBuilder() {
	}

	/**
	 * Builds a {@link UrlBasedCorsConfigurationSource} mapping route path patterns to
	 * their respective CORS configurations from Gateway MVC properties.
	 * @param properties the Gateway MVC properties containing route definitions
	 * @return a configured {@link UrlBasedCorsConfigurationSource}
	 */
	public static UrlBasedCorsConfigurationSource build(GatewayMvcProperties properties) {
		return build(properties, List.of());
	}

	/**
	 * Builds a {@link UrlBasedCorsConfigurationSource} mapping route path patterns to
	 * their respective CORS configurations from both Gateway MVC properties and
	 * programmatic {@link GatewayMvcCorsConfigurer} instances.
	 * @param properties the Gateway MVC properties containing route definitions
	 * @param configurers programmatic CORS configurers for routes defined via Java DSL
	 * @return a configured {@link UrlBasedCorsConfigurationSource}
	 */
	public static UrlBasedCorsConfigurationSource build(GatewayMvcProperties properties,
			Collection<GatewayMvcCorsConfigurer> configurers) {
		UrlBasedCorsConfigurationSource source = new UrlBasedCorsConfigurationSource(new PathPatternParser());

		registerRoutes(source, properties.getRoutes());
		registerRoutes(source, properties.getRoutesMap().values());

		if (!CollectionUtils.isEmpty(configurers)) {
			GatewayCorsRegistry registry = new GatewayCorsRegistry();
			for (GatewayMvcCorsConfigurer configurer : configurers) {
				configurer.addRouteCorsMappings(registry);
			}
			registry.getCorsConfigurations().forEach(source::registerCorsConfiguration);
		}

		return source;
	}

	private static void registerRoutes(UrlBasedCorsConfigurationSource source, Collection<RouteProperties> routes) {
		if (!CollectionUtils.isEmpty(routes)) {
			for (RouteProperties route : routes) {
				CorsConfigurationParser.map(route.getMetadata()).ifPresent(corsConfig -> {
					for (String pathPattern : extractPathPatterns(route)) {
						source.registerCorsConfiguration(pathPattern, corsConfig);
					}
				});
			}
		}
	}

}
