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

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.jspecify.annotations.Nullable;

import org.springframework.cloud.gateway.handler.predicate.FirstPathSegmentConstraint;
import org.springframework.cloud.gateway.handler.predicate.GatewayPredicate;
import org.springframework.cloud.gateway.route.Route;

/**
 * Immutable index of routes by the decoded first path segment their predicate requires.
 * Internal data structure of the indexed route handler mapping, not public API.
 *
 * @author Sandeep Kumar
 */
final class RouteIndex {

	private final Map<String, List<Route>> candidatesByKey;

	private final List<Route> unconstrained;

	private final int routeCount;

	private final int constrainedRouteCount;

	private RouteIndex(Map<String, List<Route>> candidatesByKey, List<Route> unconstrained, int routeCount,
			int constrainedRouteCount) {
		this.candidatesByKey = candidatesByKey;
		this.unconstrained = unconstrained;
		this.routeCount = routeCount;
		this.constrainedRouteCount = constrainedRouteCount;
	}

	/**
	 * Builds an index for the given routes. Each candidate list keeps the original route
	 * order. Routes without a required first path segment are part of every candidate
	 * list.
	 * @param routes the routes in evaluation order
	 * @return the route index
	 */
	static RouteIndex of(List<Route> routes) {
		List<Set<String>> keysPerRoute = new ArrayList<>(routes.size());
		Map<String, List<Route>> buckets = new HashMap<>();
		for (Route route : routes) {
			Set<String> keys = requiredFirstPathSegments(route.getPredicate());
			keysPerRoute.add(keys);
			for (String key : keys) {
				buckets.computeIfAbsent(key, k -> new ArrayList<>());
			}
		}
		List<Route> unconstrained = new ArrayList<>();
		int constrainedRouteCount = 0;
		for (int i = 0; i < routes.size(); i++) {
			Route route = routes.get(i);
			Set<String> keys = keysPerRoute.get(i);
			if (keys.isEmpty()) {
				unconstrained.add(route);
				for (List<Route> bucket : buckets.values()) {
					bucket.add(route);
				}
			}
			else {
				constrainedRouteCount++;
				for (String key : keys) {
					buckets.computeIfAbsent(key, k -> new ArrayList<>()).add(route);
				}
			}
		}
		buckets.replaceAll((key, bucket) -> List.copyOf(bucket));
		return new RouteIndex(Map.copyOf(buckets), List.copyOf(unconstrained), routes.size(), constrainedRouteCount);
	}

	/**
	 * Returns the routes that may match a request with the given decoded first path
	 * segment, in original order.
	 * @param firstPathSegment the decoded first path segment, or {@code ""} if the path
	 * has none
	 * @return an immutable list of candidate routes
	 */
	List<Route> getCandidates(String firstPathSegment) {
		return this.candidatesByKey.getOrDefault(firstPathSegment, this.unconstrained);
	}

	int getRouteCount() {
		return this.routeCount;
	}

	int getConstrainedRouteCount() {
		return this.constrainedRouteCount;
	}

	int getKeyCount() {
		return this.candidatesByKey.size();
	}

	int getMaxCandidateCount() {
		int max = this.unconstrained.size();
		for (List<Route> candidates : this.candidatesByKey.values()) {
			max = Math.max(max, candidates.size());
		}
		return max;
	}

	/**
	 * Returns the decoded first path segments a request must have for the given route
	 * predicate to match.
	 * <ul>
	 * <li>a {@link FirstPathSegmentConstraint} with a non-empty set: that set;</li>
	 * <li>AND: the set of the first constrained operand in evaluation order (left, then
	 * right);</li>
	 * <li>OR: the union of the operand sets, only if both operands are constrained;</li>
	 * <li>negation: unconstrained;</li>
	 * <li>{@link AsyncPredicate.DefaultAsyncPredicate} and
	 * {@link GatewayPredicate.GatewayPredicateWrapper}: the result for the delegate;</li>
	 * <li>anything else: unconstrained.</li>
	 * </ul>
	 * @param predicate the route predicate, may be {@code null}
	 * @return an immutable set of required first path segments, or an empty set if the
	 * predicate does not constrain the first path segment
	 */
	static Set<String> requiredFirstPathSegments(@Nullable Object predicate) {
		if (predicate == null) {
			return Set.of();
		}
		if (predicate instanceof FirstPathSegmentConstraint constraint) {
			Set<String> segments = constraint.getRequiredFirstPathSegments();
			if (segments != null && !segments.isEmpty()) {
				return Set.copyOf(segments);
			}
		}
		if (predicate instanceof AsyncPredicate.AndAsyncPredicate<?> and) {
			return and(and.getLeft(), and.getRight());
		}
		if (predicate instanceof GatewayPredicate.AndGatewayPredicate and) {
			return and(and.getLeft(), and.getRight());
		}
		if (predicate instanceof AsyncPredicate.OrAsyncPredicate<?> or) {
			return or(or.getLeft(), or.getRight());
		}
		if (predicate instanceof GatewayPredicate.OrGatewayPredicate or) {
			return or(or.getLeft(), or.getRight());
		}
		if (predicate instanceof AsyncPredicate.DefaultAsyncPredicate<?> wrapper) {
			return requiredFirstPathSegments(wrapper.getDelegate());
		}
		if (predicate instanceof GatewayPredicate.GatewayPredicateWrapper wrapper) {
			return requiredFirstPathSegments(wrapper.getDelegate());
		}
		// NegateAsyncPredicate, NegateGatewayPredicate and unknown predicates
		return Set.of();
	}

	private static Set<String> and(Object left, Object right) {
		Set<String> segments = requiredFirstPathSegments(left);
		return segments.isEmpty() ? requiredFirstPathSegments(right) : segments;
	}

	private static Set<String> or(Object left, Object right) {
		Set<String> leftSegments = requiredFirstPathSegments(left);
		if (leftSegments.isEmpty()) {
			return Set.of();
		}
		Set<String> rightSegments = requiredFirstPathSegments(right);
		if (rightSegments.isEmpty()) {
			return Set.of();
		}
		Set<String> union = new HashSet<>(leftSegments);
		union.addAll(rightSegments);
		return Set.copyOf(union);
	}

}
