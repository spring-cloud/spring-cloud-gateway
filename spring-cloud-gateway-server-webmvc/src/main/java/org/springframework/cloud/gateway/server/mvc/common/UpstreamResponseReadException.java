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

package org.springframework.cloud.gateway.server.mvc.common;

import java.io.IOException;
import java.io.Serial;

import org.springframework.web.client.ResourceAccessException;

/**
 * An upstream read failed while streaming a response to the client. The client exception
 * type distinguishes an upstream I/O error from a disconnected downstream client in
 * Spring MVC (see {@link org.springframework.web.util.DisconnectedClientHelper}). A
 * gateway server response exposes this as the cause of a
 * {@link jakarta.servlet.ServletException}. A
 * {@link org.springframework.web.servlet.HandlerExceptionResolver} must only mark a
 * response as handled if it can abort the transfer. Completing it normally can make a
 * truncated response appear complete.
 *
 * @author hjosugi
 */
public final class UpstreamResponseReadException extends ResourceAccessException {

	@Serial
	private static final long serialVersionUID = 1L;

	UpstreamResponseReadException(IOException cause) {
		super("Failed to read the upstream response body", cause);
	}

}
