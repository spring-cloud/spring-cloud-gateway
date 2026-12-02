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

import java.util.function.Predicate;

import org.junit.jupiter.api.Test;

import org.springframework.cloud.gateway.handler.predicate.GatewayPredicate.AndGatewayPredicate;
import org.springframework.cloud.gateway.handler.predicate.GatewayPredicate.GatewayPredicateWrapper;
import org.springframework.cloud.gateway.handler.predicate.GatewayPredicate.NegateGatewayPredicate;
import org.springframework.cloud.gateway.handler.predicate.GatewayPredicate.OrGatewayPredicate;
import org.springframework.web.server.ServerWebExchange;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Tests for the composition accessors of {@link GatewayPredicate}.
 *
 * @author Sandeep Kumar
 */
class GatewayPredicateTests {

	private final GatewayPredicate left = exchange -> true;

	private final GatewayPredicate right = exchange -> false;

	@Test
	void wrapperReturnsDelegate() {
		Predicate<ServerWebExchange> delegate = exchange -> true;

		GatewayPredicateWrapper wrapper = new GatewayPredicateWrapper(delegate);

		assertThat(wrapper.getDelegate()).isSameAs(delegate);
	}

	@Test
	void andReturnsOperands() {
		AndGatewayPredicate and = new AndGatewayPredicate(left, right);

		assertThat(and.getLeft()).isSameAs(left);
		assertThat(and.getRight()).isSameAs(right);
	}

	@Test
	void orReturnsOperands() {
		OrGatewayPredicate or = new OrGatewayPredicate(left, right);

		assertThat(or.getLeft()).isSameAs(left);
		assertThat(or.getRight()).isSameAs(right);
	}

	@Test
	void negateReturnsPredicate() {
		NegateGatewayPredicate negate = new NegateGatewayPredicate(left);

		assertThat(negate.getPredicate()).isSameAs(left);
	}

	@Test
	void defaultCompositionWrapsNonGatewayOperand() {
		Predicate<ServerWebExchange> plain = exchange -> true;

		Predicate<ServerWebExchange> and = left.and(plain);

		assertThat(and).isInstanceOf(AndGatewayPredicate.class);
		AndGatewayPredicate composed = (AndGatewayPredicate) and;
		assertThat(composed.getLeft()).isSameAs(left);
		assertThat(composed.getRight()).isInstanceOf(GatewayPredicateWrapper.class);
		assertThat(((GatewayPredicateWrapper) composed.getRight()).getDelegate()).isSameAs(plain);
	}

}
