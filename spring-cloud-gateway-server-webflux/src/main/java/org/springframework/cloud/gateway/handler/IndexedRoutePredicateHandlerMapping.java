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

package org.springframework.cloud.gateway.handler;

import java.util.concurrent.atomic.AtomicBoolean;

import org.jspecify.annotations.Nullable;
import reactor.core.publisher.Flux;

import org.springframework.cloud.gateway.config.GlobalCorsProperties;
import org.springframework.cloud.gateway.event.RefreshRoutesResultEvent;
import org.springframework.cloud.gateway.route.Route;
import org.springframework.cloud.gateway.route.RouteLocator;
import org.springframework.context.ApplicationListener;
import org.springframework.core.env.Environment;
import org.springframework.http.server.PathContainer;
import org.springframework.web.server.ServerWebExchange;

import static org.springframework.cloud.gateway.support.ServerWebExchangeUtils.GATEWAY_PREDICATE_PATH_CONTAINER_ATTR;

/**
 * {@link RoutePredicateHandlerMapping} that evaluates only the routes that can match the
 * first path segment of the request.
 * <p>
 * Routes are grouped by the literal first path segment their predicate requires (see
 * {@link org.springframework.cloud.gateway.handler.predicate.FirstPathSegmentConstraint}).
 * For a request, the candidate routes are the routes registered for the request's decoded
 * first path segment plus all routes without such a constraint, in the original order.
 * Candidates go through the same predicate evaluation as in
 * {@link RoutePredicateHandlerMapping}, so the selected route is the same as with the
 * linear lookup.
 * <p>
 * The index is rebuilt on every successful {@link RefreshRoutesResultEvent}. While no
 * index is available (before the first build, during a rebuild, or after a failed build),
 * all routes are evaluated, as by {@link RoutePredicateHandlerMapping}. Routes are
 * expected to change only through refresh events.
 *
 * @author Sandeep Kumar
 * @since 5.x
 */
public class IndexedRoutePredicateHandlerMapping extends RoutePredicateHandlerMapping
		implements ApplicationListener<RefreshRoutesResultEvent> {

	private final RouteLocator routeLocator;

	private final Object lock = new Object();

	private final AtomicBoolean buildRequested = new AtomicBoolean();

	private volatile @Nullable RouteIndex index;

	// guarded by lock
	private long generation;

	/**
	 * Create a new instance with the same arguments as
	 * {@link RoutePredicateHandlerMapping#RoutePredicateHandlerMapping(FilteringWebHandler, RouteLocator, GlobalCorsProperties, Environment)}.
	 * @param webHandler the web handler for matched routes
	 * @param routeLocator the route locator providing the routes to index and evaluate
	 * @param globalCorsProperties the global CORS configuration
	 * @param environment the environment, used for the management port and the
	 * handler-mapping order
	 */
	public IndexedRoutePredicateHandlerMapping(FilteringWebHandler webHandler, RouteLocator routeLocator,
			GlobalCorsProperties globalCorsProperties, Environment environment) {
		super(webHandler, routeLocator, globalCorsProperties, environment);
		this.routeLocator = routeLocator;
	}

	/**
	 * Returns the candidate routes for the first path segment of the request, or all
	 * routes while no index is available. The first request received before any index
	 * build was requested triggers a build.
	 * @param exchange current exchange
	 * @return the candidate routes, in original order
	 */
	@Override
	protected Flux<Route> getCandidateRoutes(ServerWebExchange exchange) {
		RouteIndex current = this.index;
		if (current == null) {
			if (this.buildRequested.compareAndSet(false, true)) {
				rebuild();
			}
			return super.getCandidateRoutes(exchange);
		}
		return Flux.fromIterable(current.getCandidates(firstPathSegment(exchange)));
	}

	/**
	 * Rebuilds the index after a successful refresh. After a failed refresh, the existing
	 * index is kept, because the route locator keeps its previous routes; if there is no
	 * index, one is built.
	 * @param event the refresh result
	 */
	@Override
	public void onApplicationEvent(RefreshRoutesResultEvent event) {
		this.buildRequested.set(true);
		if (event.isSuccess() || this.index == null) {
			rebuild();
		}
	}

	private void rebuild() {
		long build;
		synchronized (this.lock) {
			this.index = null;
			build = ++this.generation;
		}
		this.routeLocator.getRoutes()
			.collectList()
			.map(RouteIndex::of)
			.subscribe(built -> publish(build, built), this::onBuildError);
	}

	private void publish(long build, RouteIndex built) {
		boolean applied;
		synchronized (this.lock) {
			applied = (build == this.generation);
			if (applied) {
				this.index = built;
			}
		}
		if (applied && logger.isInfoEnabled()) {
			logger.info("Route index built: routes=" + built.getRouteCount() + ", constrained="
					+ built.getConstrainedRouteCount() + ", unconstrained="
					+ (built.getRouteCount() - built.getConstrainedRouteCount()) + ", keys=" + built.getKeyCount()
					+ ", maxCandidates=" + built.getMaxCandidateCount());
		}
	}

	private void onBuildError(Throwable error) {
		logger.warn("Route index not built, using linear route lookup", error);
	}

	/**
	 * Returns the decoded value ({@link PathContainer.PathSegment#valueToMatch()}) of the
	 * first path segment of the request, or {@code ""} if the path has no segment (for
	 * example {@code /}). The path container is read from
	 * {@code GATEWAY_PREDICATE_PATH_CONTAINER_ATTR}, or created with the same expression
	 * as {@code PathRoutePredicateFactory} and stored there, so the {@code Path}
	 * predicate reuses it and the path is parsed at most once per exchange.
	 * @param exchange current exchange
	 * @return the decoded first path segment, or {@code ""}
	 */
	static String firstPathSegment(ServerWebExchange exchange) {
		PathContainer path = (PathContainer) exchange.getAttributes()
			.computeIfAbsent(GATEWAY_PREDICATE_PATH_CONTAINER_ATTR,
					s -> PathContainer.parsePath(exchange.getRequest().getURI().getRawPath()));
		for (PathContainer.Element element : path.elements()) {
			if (element instanceof PathContainer.PathSegment segment) {
				return segment.valueToMatch();
			}
		}
		return "";
	}

}
