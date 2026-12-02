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

package org.springframework.cloud.gateway.handler.predicate;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.function.Predicate;

import org.apache.commons.logging.Log;
import org.apache.commons.logging.LogFactory;
import org.jspecify.annotations.Nullable;

import org.springframework.boot.webflux.autoconfigure.WebFluxProperties;
import org.springframework.core.style.ToStringCreator;
import org.springframework.http.server.PathContainer;
import org.springframework.util.StringUtils;
import org.springframework.web.server.ServerWebExchange;
import org.springframework.web.util.pattern.PathPattern;
import org.springframework.web.util.pattern.PathPattern.PathMatchInfo;
import org.springframework.web.util.pattern.PathPatternParser;

import static org.springframework.cloud.gateway.support.ServerWebExchangeUtils.GATEWAY_PREDICATE_MATCHED_PATH_ATTR;
import static org.springframework.cloud.gateway.support.ServerWebExchangeUtils.GATEWAY_PREDICATE_MATCHED_PATH_ROUTE_ID_ATTR;
import static org.springframework.cloud.gateway.support.ServerWebExchangeUtils.GATEWAY_PREDICATE_PATH_CONTAINER_ATTR;
import static org.springframework.cloud.gateway.support.ServerWebExchangeUtils.GATEWAY_PREDICATE_ROUTE_ATTR;
import static org.springframework.cloud.gateway.support.ServerWebExchangeUtils.putUriTemplateVariables;
import static org.springframework.http.server.PathContainer.parsePath;

/**
 * @author Spencer Gibb
 * @author Dhawal Kapil
 * @author FuYiNan Guo
 */
public class PathRoutePredicateFactory extends AbstractRoutePredicateFactory<PathRoutePredicateFactory.Config> {

	private static final Log log = LogFactory.getLog(PathRoutePredicateFactory.class);

	private static final String MATCH_TRAILING_SLASH = "matchTrailingSlash";

	private PathPatternParser pathPatternParser = new PathPatternParser();

	private final WebFluxProperties webFluxProperties;

	public PathRoutePredicateFactory(WebFluxProperties webFluxProperties) {
		super(Config.class);
		this.webFluxProperties = webFluxProperties;
	}

	private static void traceMatch(String prefix, Object desired, Object actual, boolean match) {
		if (log.isTraceEnabled()) {
			String message = String.format("%s \"%s\" %s against value \"%s\"", prefix, desired,
					match ? "matches" : "does not match", actual);
			log.trace(message);
		}
	}

	public void setPathPatternParser(PathPatternParser pathPatternParser) {
		this.pathPatternParser = pathPatternParser;
	}

	@Override
	public List<String> shortcutFieldOrder() {
		return Arrays.asList("patterns", MATCH_TRAILING_SLASH);
	}

	@Override
	public ShortcutType shortcutType() {
		return ShortcutType.GATHER_LIST_TAIL_FLAG;
	}

	@Override
	public Predicate<ServerWebExchange> apply(Config config) {
		final ArrayList<PathPattern> pathPatterns = new ArrayList<>();
		final Set<String> requiredFirstPathSegments;
		synchronized (this.pathPatternParser) {
			final List<String> pathPatternStrs = new ArrayList<>();
			// FIXME: 5.0.0 setMatchOptionalTrailingSeparator missing
			// pathPatternParser.setMatchOptionalTrailingSeparator(config.isMatchTrailingSlash());
			config.getPatterns().forEach(pattern -> {
				String basePath = webFluxProperties.getBasePath();
				boolean basePathIsNotBlank = StringUtils.hasText(basePath);
				String pathPatternStr = pattern;
				if (basePathIsNotBlank) {
					if (pattern.length() > 1 && !pattern.startsWith("/")) {
						basePath += ("/");
					}
					pathPatternStr = basePath + pattern;
				}
				PathPattern pathPattern = this.pathPatternParser.parse(pathPatternStr);
				pathPatterns.add(pathPattern);
				pathPatternStrs.add(pathPatternStr);
			});
			requiredFirstPathSegments = computeRequiredFirstPathSegments(this.pathPatternParser, pathPatternStrs);
		}
		return new PathGatewayPredicate(pathPatterns, config, requiredFirstPathSegments);
	}

	/**
	 * Computes the literal first path segments that a request must have to match any of
	 * the given patterns. Returns an empty set (no constraint) if the parser is not
	 * case-sensitive, does not use {@link PathContainer.Options#HTTP_PATH}, or if any
	 * pattern has no literal first segment.
	 */
	private static Set<String> computeRequiredFirstPathSegments(PathPatternParser parser,
			List<String> pathPatternStrs) {
		if (!parser.isCaseSensitive() || parser.getPathOptions() != PathContainer.Options.HTTP_PATH) {
			return Set.of();
		}
		Set<String> segments = new HashSet<>();
		for (String pathPatternStr : pathPatternStrs) {
			String segment = literalFirstSegment(pathPatternStr);
			if (segment == null) {
				return Set.of();
			}
			segments.add(segment);
		}
		return Set.copyOf(segments);
	}

	/**
	 * Returns the first segment of the pattern if it is a non-empty literal, otherwise
	 * {@code null}.
	 */
	private static @Nullable String literalFirstSegment(String pathPatternStr) {
		if (!pathPatternStr.startsWith("/")) {
			return null;
		}
		int end = pathPatternStr.indexOf('/', 1);
		String segment = (end == -1) ? pathPatternStr.substring(1) : pathPatternStr.substring(1, end);
		if (segment.isEmpty()) {
			return null;
		}
		for (int i = 0; i < segment.length(); i++) {
			switch (segment.charAt(i)) {
				case '*', '?', '{', '}', '\\', '%', ';':
					return null;
				default:
					break;
			}
		}
		return segment;
	}

	private static final class PathGatewayPredicate implements GatewayPredicate, FirstPathSegmentConstraint {

		private final List<PathPattern> pathPatterns;

		private final Config config;

		private final Set<String> requiredFirstPathSegments;

		private PathGatewayPredicate(List<PathPattern> pathPatterns, Config config,
				Set<String> requiredFirstPathSegments) {
			this.pathPatterns = pathPatterns;
			this.config = config;
			this.requiredFirstPathSegments = requiredFirstPathSegments;
		}

		@Override
		public boolean test(ServerWebExchange exchange) {
			PathContainer path = (PathContainer) exchange.getAttributes()
				.computeIfAbsent(GATEWAY_PREDICATE_PATH_CONTAINER_ATTR,
						s -> parsePath(exchange.getRequest().getURI().getRawPath()));

			PathPattern match = null;
			for (int i = 0; i < pathPatterns.size(); i++) {
				PathPattern pathPattern = pathPatterns.get(i);
				if (pathPattern.matches(path)) {
					match = pathPattern;
					break;
				}
			}

			if (match != null) {
				traceMatch("Pattern", match.getPatternString(), path, true);
				PathMatchInfo pathMatchInfo = match.matchAndExtract(path);
				if (pathMatchInfo != null) {
					putUriTemplateVariables(exchange, pathMatchInfo.getUriVariables());
				}
				exchange.getAttributes().put(GATEWAY_PREDICATE_MATCHED_PATH_ATTR, match.getPatternString());
				String routeId = (String) exchange.getAttributes().get(GATEWAY_PREDICATE_ROUTE_ATTR);
				if (routeId != null) {
					// populated in RoutePredicateHandlerMapping
					exchange.getAttributes().put(GATEWAY_PREDICATE_MATCHED_PATH_ROUTE_ID_ATTR, routeId);
				}
				return true;
			}
			else {
				traceMatch("Pattern", config.getPatterns(), path, false);
				return false;
			}
		}

		@Override
		public Set<String> getRequiredFirstPathSegments() {
			return requiredFirstPathSegments;
		}

		@Override
		public Object getConfig() {
			return config;
		}

		@Override
		public String toString() {
			return String.format("Paths: %s, match trailing slash: %b", config.getPatterns(),
					config.isMatchTrailingSlash());
		}

	}

	public static class Config {

		private List<String> patterns = new ArrayList<>();

		private boolean matchTrailingSlash = true;

		public List<String> getPatterns() {
			return patterns;
		}

		public Config setPatterns(List<String> patterns) {
			this.patterns = patterns;
			return this;
		}

		public boolean isMatchTrailingSlash() {
			return matchTrailingSlash;
		}

		public Config setMatchTrailingSlash(boolean matchTrailingSlash) {
			this.matchTrailingSlash = matchTrailingSlash;
			return this;
		}

		@Override
		public String toString() {
			return new ToStringCreator(this).append("patterns", patterns)
				.append(MATCH_TRAILING_SLASH, matchTrailingSlash)
				.toString();
		}

	}

}
