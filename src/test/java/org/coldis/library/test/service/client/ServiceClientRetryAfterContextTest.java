package org.coldis.library.test.service.client;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

import org.coldis.library.exception.BusinessException;
import org.coldis.library.service.client.GenericRestServiceClient;
import org.coldis.library.service.client.ServiceClientRetryAfterGate;
import org.coldis.library.test.service.AbstractServiceTest;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.core.ParameterizedTypeReference;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

/**
 * {@code Retry-After} gate of the shared Spring context: the shipped properties
 * reach the gate bean, a per-target mode set in the test properties is read, and
 * the context's HTTP client (under the default template and the generated-client
 * path) goes through the gate.
 */
@DisplayName("Service client Retry-After gate in the Spring context")
public class ServiceClientRetryAfterContextTest extends AbstractServiceTest {

	/**
	 * Target that enforces (set in the test properties).
	 */
	private static final String ENFORCED_TARGET = "RetryAfterEnforcedTestClient";

	/**
	 * Response type.
	 */
	private static final ParameterizedTypeReference<String> STRING_RESPONSE = new ParameterizedTypeReference<>() {};

	/**
	 * Requests received by the server.
	 */
	private static final AtomicInteger SERVER_REQUESTS = new AtomicInteger();

	/**
	 * Request handler of the server.
	 */
	private static ExecutorService SERVER_EXECUTOR;

	/**
	 * Server: {@code /rate-limited} answers 429 with a {@code Retry-After} of 2
	 * minutes; anything else answers 200.
	 */
	private static HttpServer SERVER;

	/**
	 * Service client (library default template).
	 */
	@Autowired
	@Qualifier(value = "restServiceClient")
	private GenericRestServiceClient serviceClient;

	/**
	 * Retry-After gate of the context.
	 */
	@Autowired
	private ServiceClientRetryAfterGate retryAfterGate;

	/**
	 * Answers a request.
	 *
	 * @param  exchange    HTTP exchange.
	 * @throws IOException If the response cannot be sent.
	 */
	private static void respond(
			final HttpExchange exchange) throws IOException {
		ServiceClientRetryAfterContextTest.SERVER_REQUESTS.incrementAndGet();
		final boolean isRateLimited = "/rate-limited".equals(exchange.getRequestURI().getPath());
		if (isRateLimited) {
			exchange.getResponseHeaders().add("Retry-After", "120");
		}
		final byte[] responseBytes = "[]".getBytes(StandardCharsets.UTF_8);
		exchange.getResponseHeaders().add("Content-Type", MediaType.APPLICATION_JSON_VALUE);
		exchange.sendResponseHeaders(isRateLimited ? 429 : 200, responseBytes.length);
		try (OutputStream responseBody = exchange.getResponseBody()) {
			responseBody.write(responseBytes);
		}
	}

	/**
	 * Starts the server.
	 *
	 * @throws IOException If the server cannot start.
	 */
	@BeforeAll
	public static void startServer() throws IOException {
		ServiceClientRetryAfterContextTest.SERVER = HttpServer.create(new InetSocketAddress("localhost", 0), 0);
		ServiceClientRetryAfterContextTest.SERVER.createContext("/", ServiceClientRetryAfterContextTest::respond);
		ServiceClientRetryAfterContextTest.SERVER_EXECUTOR = Executors.newCachedThreadPool();
		ServiceClientRetryAfterContextTest.SERVER.setExecutor(ServiceClientRetryAfterContextTest.SERVER_EXECUTOR);
		ServiceClientRetryAfterContextTest.SERVER.start();
	}

	/**
	 * Stops the server.
	 */
	@AfterAll
	public static void stopServer() {
		ServiceClientRetryAfterContextTest.SERVER.stop(0);
		ServiceClientRetryAfterContextTest.SERVER_EXECUTOR.shutdownNow();
	}

	/**
	 * Resets the request count.
	 */
	@Override
	@BeforeEach
	public void beforeEach() {
		super.beforeEach();
		ServiceClientRetryAfterContextTest.SERVER_REQUESTS.set(0);
	}

	/**
	 * Calls the server under a target.
	 *
	 * @param  target Target.
	 * @param  path   Path.
	 * @return        The business exception raised.
	 */
	private BusinessException callFailing(
			final String target,
			final String path) {
		return Assertions.assertThrows(BusinessException.class,
				() -> this.serviceClient.executeOperation(List.of("http://localhost:" + ServiceClientRetryAfterContextTest.SERVER.getAddress().getPort()), path,
						HttpMethod.GET, null, null, null, ServiceClientRetryAfterContextTest.STRING_RESPONSE, null, null, target));
	}

	/**
	 * The shipped properties reach the gate bean (observe, 429 and 503, holds from
	 * 2 s up to 5 min), and a target's own mode is read.
	 */
	@Test
	@DisplayName("The shipped properties and a per-target mode reach the gate bean")
	public void testSpringBoundProperties() {
		final ServiceClientRetryAfterGate.Settings settings = this.retryAfterGate.getSettings();
		Assertions.assertEquals(ServiceClientRetryAfterGate.Mode.OBSERVE, settings.mode());
		Assertions.assertEquals(List.of(429, 503), List.copyOf(settings.statuses()));
		Assertions.assertEquals(Duration.ofSeconds(2), settings.minHold());
		Assertions.assertEquals(Duration.ofMinutes(5), settings.maxHold());
		Assertions.assertEquals(ServiceClientRetryAfterGate.Mode.ENFORCE, this.retryAfterGate.getMode(ServiceClientRetryAfterContextTest.ENFORCED_TARGET));
		Assertions.assertEquals(ServiceClientRetryAfterGate.Mode.OBSERVE, this.retryAfterGate.getMode("RetryAfterObservedTestClient"));
	}

	/**
	 * Through the context's client, an enforced target answered 429 with a
	 * {@code Retry-After} is short-circuited on its next call (a business
	 * exception with the time left as retry in, no request); an observed target
	 * is not.
	 *
	 * @throws BusinessException If the observed target's call fails.
	 */
	@Test
	@DisplayName("The context's HTTP client goes through the gate: an enforced target is short-circuited, an observed one is not")
	public void testContextHttpClientIsGated() throws BusinessException {
		final BusinessException rateLimited = this.callFailing(ServiceClientRetryAfterContextTest.ENFORCED_TARGET, "/rate-limited");
		Assertions.assertEquals(429, rateLimited.getStatusCode());
		Assertions.assertEquals(Duration.ofSeconds(120), rateLimited.getRetryIn());
		final BusinessException shortCircuited = this.callFailing(ServiceClientRetryAfterContextTest.ENFORCED_TARGET, "/ok");
		Assertions.assertEquals(429, shortCircuited.getStatusCode());
		Assertions.assertEquals(ServiceClientRetryAfterGate.SHORT_CIRCUITED_CODE, shortCircuited.getMessages().iterator().next().getCode());
		Assertions.assertTrue(shortCircuited.getRetryIn().compareTo(Duration.ofSeconds(120)) <= 0);
		Assertions.assertTrue(shortCircuited.getRetryIn().compareTo(Duration.ofSeconds(100)) >= 0);
		Assertions.assertEquals(1, ServiceClientRetryAfterContextTest.SERVER_REQUESTS.get());
		// An observed target is still called after a throttle answer.
		this.callFailing("RetryAfterObservedTestClient", "/rate-limited");
		Assertions.assertEquals("[]",
				this.serviceClient.executeOperation(List.of("http://localhost:" + ServiceClientRetryAfterContextTest.SERVER.getAddress().getPort()), "/ok",
						HttpMethod.GET, null, null, null, ServiceClientRetryAfterContextTest.STRING_RESPONSE, null, null, "RetryAfterObservedTestClient")
						.getBody());
		Assertions.assertEquals(3, ServiceClientRetryAfterContextTest.SERVER_REQUESTS.get());
	}

}
