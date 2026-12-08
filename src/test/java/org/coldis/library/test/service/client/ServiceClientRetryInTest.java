package org.coldis.library.test.service.client;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import org.coldis.library.exception.BusinessException;
import org.coldis.library.exception.IntegrationException;
import org.coldis.library.service.client.GenericRestServiceClient;
import org.coldis.library.test.service.AbstractServiceTest;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.Isolated;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.core.ParameterizedTypeReference;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

/**
 * Retry in of the exceptions a service client raises for remote errors: a remote
 * 4xx gets the server's numeric {@code Retry-After}, else the default retry in
 * for its status ({@link BusinessException#getDefaultRetryIn(Integer)}), as an
 * in-process business exception would.
 */
@Isolated
@DisplayName("Service client retry in")
public class ServiceClientRetryInTest extends AbstractServiceTest {

	/**
	 * Response type.
	 */
	private static final ParameterizedTypeReference<String> STRING_RESPONSE = new ParameterizedTypeReference<>() {};

	/**
	 * Request handler of the server.
	 */
	private static ExecutorService SERVER_EXECUTOR;

	/**
	 * Server answering {@code /<status>} with that status, and with the
	 * {@code retry-after} query parameter (if any) as its {@code Retry-After}
	 * header.
	 */
	private static HttpServer SERVER;

	/**
	 * Service client (library default template).
	 */
	@Autowired
	@Qualifier(value = "restServiceClient")
	private GenericRestServiceClient serviceClient;

	/**
	 * Object mapper.
	 */
	@Autowired
	private ObjectMapper objectMapper;

	/**
	 * Answers a request.
	 *
	 * @param  exchange    HTTP exchange.
	 * @throws IOException If the response cannot be sent.
	 */
	private static void respond(
			final HttpExchange exchange) throws IOException {
		final Integer status = Integer.valueOf(exchange.getRequestURI().getPath().substring(1));
		final String query = exchange.getRequestURI().getQuery();
		if ((query != null) && query.startsWith("retry-after=")) {
			exchange.getResponseHeaders().add("Retry-After", query.substring("retry-after=".length()));
		}
		final byte[] responseBytes = "[{\"code\":\"test.error\",\"content\":\"Test error.\"}]".getBytes(StandardCharsets.UTF_8);
		exchange.getResponseHeaders().add("Content-Type", MediaType.APPLICATION_JSON_VALUE);
		exchange.sendResponseHeaders(status, responseBytes.length);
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
		ServiceClientRetryInTest.SERVER = HttpServer.create(new InetSocketAddress("localhost", 0), 0);
		ServiceClientRetryInTest.SERVER.createContext("/", ServiceClientRetryInTest::respond);
		ServiceClientRetryInTest.SERVER_EXECUTOR = Executors.newCachedThreadPool();
		ServiceClientRetryInTest.SERVER.setExecutor(ServiceClientRetryInTest.SERVER_EXECUTOR);
		ServiceClientRetryInTest.SERVER.start();
	}

	/**
	 * Stops the server.
	 */
	@AfterAll
	public static void stopServer() {
		ServiceClientRetryInTest.SERVER.stop(0);
		ServiceClientRetryInTest.SERVER_EXECUTOR.shutdownNow();
	}

	/**
	 * Calls the server and gets the business exception it raises.
	 *
	 * @param  path Path (status and query).
	 * @return      The business exception.
	 */
	private BusinessException getBusinessException(
			final String path) {
		return Assertions.assertThrows(BusinessException.class, () -> this.serviceClient.executeOperation(
				List.of("http://localhost:" + ServiceClientRetryInTest.SERVER.getAddress().getPort()), "/" + path, HttpMethod.GET, null, null, null,
				ServiceClientRetryInTest.STRING_RESPONSE, null));
	}

	/**
	 * Tests the retry in of remote 4xx with the default status codes that get no
	 * default retry in.
	 */
	@Test
	@DisplayName("A remote 400 or 404 gets no retry in, a 409 gets 30 seconds, and a numeric Retry-After wins, even on a 400 or 404")
	public void testRemoteClientErrorRetryIn() {
		final BusinessException badRequest = this.getBusinessException("400");
		Assertions.assertEquals(400, badRequest.getStatusCode());
		Assertions.assertNull(badRequest.getRetryIn());
		final BusinessException notFound = this.getBusinessException("404");
		Assertions.assertEquals(404, notFound.getStatusCode());
		Assertions.assertNull(notFound.getRetryIn());
		Assertions.assertEquals(Duration.ofSeconds(7), this.getBusinessException("404?retry-after=7").getRetryIn());
		Assertions.assertEquals(Duration.ofSeconds(2), this.getBusinessException("400?retry-after=2").getRetryIn());
		final BusinessException conflict = this.getBusinessException("409");
		Assertions.assertEquals(409, conflict.getStatusCode());
		Assertions.assertEquals(Duration.ofSeconds(30), conflict.getRetryIn());
		// The coldis exception handler sends -1 for an exception not worth retrying.
		Assertions.assertNull(this.getBusinessException("409?retry-after=-1").getRetryIn());
		// A non-numeric Retry-After (as an HTTP date) falls back to the status default.
		Assertions.assertEquals(Duration.ofSeconds(30), this.getBusinessException("409?retry-after=soon").getRetryIn());
		Assertions.assertNull(this.getBusinessException("404?retry-after=soon").getRetryIn());
		// A number too long for a long counts as not numeric.
		Assertions.assertEquals(Duration.ofSeconds(30), this.getBusinessException("409?retry-after=99999999999999999999").getRetryIn());
	}

	/**
	 * Tests the retry in of remote 4xx with a custom set of status codes that get
	 * no default retry in.
	 */
	@Test
	@DisplayName("A custom set of status codes decides the remote 4xx default retry in too")
	public void testRemoteClientErrorRetryInWithCustomStatusCodes() {
		BusinessException.setNoRetryStatusCodes(List.of(409));
		Assertions.assertNull(this.getBusinessException("409").getRetryIn());
		Assertions.assertEquals(Duration.ofSeconds(30), this.getBusinessException("404").getRetryIn());
		Assertions.assertEquals(Duration.ofSeconds(30), this.getBusinessException("400").getRetryIn());
	}

	/**
	 * Tests that a client overriding the business exception retry in hook gets its
	 * own retry in.
	 */
	@Test
	@DisplayName("A client overriding getBusinessExceptionRetryIn decides the remote 4xx retry in")
	public void testRemoteClientErrorRetryInOverride() {
		final GenericRestServiceClient overridingClient = new GenericRestServiceClient() {

			{
				this.setObjectMapper(ServiceClientRetryInTest.this.objectMapper);
			}

			@Override
			protected Duration getBusinessExceptionRetryIn(
					final Integer statusCode,
					final List<String> retryAfterHeaders) {
				return Duration.ofSeconds(5);
			}

		};
		overridingClient.setRestTemplate(this.serviceClient.getRestTemplate());
		overridingClient.setFailoverExecutor(this.serviceClient.getFailoverExecutor());
		final BusinessException notFound = Assertions.assertThrows(BusinessException.class, () -> overridingClient.executeOperation(
				List.of("http://localhost:" + ServiceClientRetryInTest.SERVER.getAddress().getPort()), "/404", HttpMethod.GET, null, null, null,
				ServiceClientRetryInTest.STRING_RESPONSE, null));
		Assertions.assertEquals(404, notFound.getStatusCode());
		Assertions.assertEquals(Duration.ofSeconds(5), notFound.getRetryIn());
	}

	/**
	 * Tests that remote 5xx still raise integration exceptions with the default
	 * retry in.
	 */
	@Test
	@DisplayName("A remote 5xx still raises an integration exception with 30 seconds, the numeric Retry-After, or none for a non-numeric one")
	public void testRemoteServerErrorRetryIn() {
		final List<String> endpoints = List.of("http://localhost:" + ServiceClientRetryInTest.SERVER.getAddress().getPort());
		final IntegrationException serverError = Assertions.assertThrows(IntegrationException.class, () -> this.serviceClient.executeOperation(endpoints,
				"/500", HttpMethod.GET, null, null, null, ServiceClientRetryInTest.STRING_RESPONSE, null));
		Assertions.assertEquals(Duration.ofSeconds(30), serverError.getRetryIn());
		final IntegrationException serverErrorWithRetryAfter = Assertions.assertThrows(IntegrationException.class, () -> this.serviceClient
				.executeOperation(endpoints, "/500?retry-after=3", HttpMethod.GET, null, null, null, ServiceClientRetryInTest.STRING_RESPONSE, null));
		Assertions.assertEquals(Duration.ofSeconds(3), serverErrorWithRetryAfter.getRetryIn());
		// A non-numeric, negative or overflowing Retry-After means none (no failure parsing it).
		for (final String retryAfter : List.of("soon", "-1", "99999999999999999999")) {
			final IntegrationException serverErrorWithInvalidRetryAfter = Assertions.assertThrows(IntegrationException.class, () -> this.serviceClient
					.executeOperation(endpoints, "/500?retry-after=" + retryAfter, HttpMethod.GET, null, null, null, ServiceClientRetryInTest.STRING_RESPONSE, null));
			Assertions.assertEquals(500, serverErrorWithInvalidRetryAfter.getStatusCode());
			Assertions.assertNull(serverErrorWithInvalidRetryAfter.getRetryIn(), retryAfter);
		}
	}

}
