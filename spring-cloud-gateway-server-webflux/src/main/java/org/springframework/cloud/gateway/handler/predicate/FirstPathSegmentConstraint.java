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

import java.util.Set;

/**
 * Implemented by route predicates that can only match requests whose first path segment
 * is one of a known set of values. A route handler mapping can use this information to
 * skip routes that cannot match a request without evaluating their predicates.
 * <p>
 * Can be implemented by a {@code Predicate<ServerWebExchange>} (for example a
 * {@link GatewayPredicate}) or directly by an {@code AsyncPredicate<ServerWebExchange>}.
 * <p>
 * <strong>Contract:</strong> if the predicate can be {@code true} for an exchange, the
 * decoded value of the first path segment of that exchange is contained in the set
 * returned by {@link #getRequiredFirstPathSegments()}. The decoded value is
 * {@link org.springframework.http.server.PathContainer.PathSegment#valueToMatch()} of the
 * first segment of the path container stored under
 * {@link org.springframework.cloud.gateway.support.ServerWebExchangeUtils#GATEWAY_PREDICATE_PATH_CONTAINER_ATTR}.
 * A request path without a segment (for example {@code /}) has the empty string as first
 * segment.
 * <p>
 * An empty set means the predicate does not constrain the first path segment.
 * <p>
 * Violating the contract changes routing: requests may be routed differently than when
 * every route predicate is evaluated in order.
 *
 * @author Sandeep Kumar
 * @since 5.1.1
 */
public interface FirstPathSegmentConstraint {

	/**
	 * Returns the decoded first path segments that a request must have for this predicate
	 * to match.
	 * @return the required first path segments, or an empty set if the predicate does not
	 * constrain the first path segment; never {@code null}
	 */
	Set<String> getRequiredFirstPathSegments();

}
