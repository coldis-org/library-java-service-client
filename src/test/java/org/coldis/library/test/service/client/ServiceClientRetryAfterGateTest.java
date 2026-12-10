package org.coldis.library.test.service.client;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import org.apache.hc.client5.http.classic.methods.HttpGet;
import org.apache.hc.client5.http.impl.classic.CloseableHttpClient;
import org.apache.hc.client5.http.impl.classic.HttpClients;
import org.apache.hc.client5.http.utils.DateUtils;
import org.apache.hc.core5.http.HttpHeaders;
import org.apache.hc.core5.http.io.entity.EntityUtils;
import org.coldis.library.exception.BusinessException;
import org.coldis.library.exception.IntegrationException;
import org.coldis.library.helper.DateTimeHelper;
import org.coldis.library.service.client.GenericRestServiceClient;
import org.coldis.library.service.client.MicrometerServiceClientMetrics;
import org.coldis.library.service.client.ServiceClientAutoConfiguration;
import org.coldis.library.service.client.ServiceClientConcurrencyLimiter;
import org.coldis.library.service.client.ServiceClientEndpointBalancer;
import org.coldis.library.service.client.ServiceClientEndpointResolver;
import org.coldis.library.service.client.ServiceClientFailoverExecutor;
import org.coldis.library.service.client.ServiceClientMetrics;
import org.coldis.library.service.client.ServiceClientRequestFactory;
import org.coldis.library.service.client.ServiceClientRetryAfterGate;
import org.coldis.library.service.client.ServiceClientTarget;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import org.springframework.core.ParameterizedTypeReference;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.http.client.HttpComponentsClientHttpRequestFactory;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.web.client.RestTemplate;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;

/**
 * {@code Retry-After} handling (plain objects, a local server): no response is
 * re-sent, the gate holds a target that asked to wait (short-circuiting its calls
 * with no request in enforce mode, only counting them in observe mode), probes
 * one request at a time once the hold ends, and a throttle answer feeds the
 * concurrency limit as an overload outcome with no latency sample. Request
 * counts are the main assertion; timings are loose bounds.
 */
@DisplayName("Service client Retry-After gate")
public class ServiceClientRetryAfterGateTest {

	/**
	 * Response type.
	 */
	private static final ParameterizedTypeReference<String> STRING_RESPONSE = new ParameterizedTypeReference<>() {};

	/**
	 * A long {@code Retry-After} (about 23 hours, in seconds).
	 */
	private static final long LONG_RETRY_AFTER_SECONDS = 83075;

	/**
	 * Requests received by the server.
	 */
	private static final AtomicInteger SERVER_REQUESTS = new AtomicInteger();

	/**
	 * Request handler of the server.
	 */
	private static ExecutorService SERVER_EXECUTOR;

	/**
	 * Server: {@code /status/<status>} answers that status, with the
	 * {@code retry-after} query parameter (if any, URL-encoded) as its
	 * {@code Retry-After}; {@code /blocking} answers 200 once
	 * {@link #blockingRelease} is counted down; {@code /drop} closes the
	 * connection with no response; anything else answers 200.
	 */
	private static HttpServer SERVER;

	/**
	 * Release of the {@code /blocking} requests.
	 */
	private static volatile CountDownLatch blockingRelease = new CountDownLatch(0);

	/**
	 * Clock of the gate and the limiter (nanoseconds).
	 */
	private final AtomicLong clock = new AtomicLong(TimeUnit.HOURS.toNanos(1000));

	/**
	 * Meter registry of the test.
	 */
	private MeterRegistry meterRegistry;

	/**
	 * HTTP clients created by the test.
	 */
	private final List<CloseableHttpClient> httpClients = new ArrayList<>();

	/**
	 * Answer of a request.
	 *
	 * @param status           Status.
	 * @param retryAfter       {@code Retry-After} header ({@code null} for none).
	 * @param isShortCircuited If the gate made it (no request sent).
	 */
	private record Answer(
			int status,
			String retryAfter,
			boolean isShortCircuited) {}

	/**
	 * Answers a request.
	 *
	 * @param  exchange    HTTP exchange.
	 * @throws IOException If the response cannot be sent.
	 */
	private static void respond(
			final HttpExchange exchange) throws IOException {
		ServiceClientRetryAfterGateTest.SERVER_REQUESTS.incrementAndGet();
		final String path = exchange.getRequestURI().getPath();
		final String query = exchange.getRequestURI().getRawQuery();
		// Closes the connection without a response.
		if ("/drop".equals(path)) {
			exchange.close();
		}
		else {
			if ("/blocking".equals(path)) {
				try {
					ServiceClientRetryAfterGateTest.blockingRelease.await(30, TimeUnit.SECONDS);
				}
				catch (final InterruptedException exception) {
					Thread.currentThread().interrupt();
				}
			}
			// A marker as the gate's, passed on as a proxy or another service could.
			if ((query != null) && query.contains("marker")) {
				exchange.getResponseHeaders().add(ServiceClientRetryAfterGate.SHORT_CIRCUITED_HEADER,
						ServiceClientRetryAfterGate.SHORT_CIRCUITED_HEADER_VALUE);
			}
			if ((query != null) && query.startsWith("retry-after=")) {
				exchange.getResponseHeaders().add(HttpHeaders.RETRY_AFTER,
						URLDecoder.decode(query.substring("retry-after=".length()), StandardCharsets.UTF_8));
			}
			final int status = (path.startsWith("/status/") ? Integer.parseInt(path.substring("/status/".length())) : 200);
			final byte[] responseBytes = "[{\"code\":\"test.error\",\"content\":\"Test error.\"}]".getBytes(StandardCharsets.UTF_8);
			exchange.getResponseHeaders().add("Content-Type", MediaType.APPLICATION_JSON_VALUE);
			exchange.sendResponseHeaders(status, responseBytes.length);
			try (OutputStream responseBody = exchange.getResponseBody()) {
				responseBody.write(responseBytes);
			}
		}
	}

	/**
	 * Starts the server.
	 *
	 * @throws IOException If the server cannot start.
	 */
	@BeforeAll
	public static void startServer() throws IOException {
		ServiceClientRetryAfterGateTest.SERVER = HttpServer.create(new InetSocketAddress("localhost", 0), 0);
		ServiceClientRetryAfterGateTest.SERVER.createContext("/", ServiceClientRetryAfterGateTest::respond);
		ServiceClientRetryAfterGateTest.SERVER_EXECUTOR = Executors.newCachedThreadPool();
		ServiceClientRetryAfterGateTest.SERVER.setExecutor(ServiceClientRetryAfterGateTest.SERVER_EXECUTOR);
		ServiceClientRetryAfterGateTest.SERVER.start();
	}

	/**
	 * Stops the server.
	 */
	@AfterAll
	public static void stopServer() {
		ServiceClientRetryAfterGateTest.SERVER.stop(0);
		ServiceClientRetryAfterGateTest.SERVER_EXECUTOR.shutdownNow();
	}

	/**
	 * Resets the request count and the meters.
	 */
	@BeforeEach
	public void resetServer() {
		ServiceClientRetryAfterGateTest.SERVER_REQUESTS.set(0);
		ServiceClientRetryAfterGateTest.blockingRelease = new CountDownLatch(0);
		this.meterRegistry = new SimpleMeterRegistry();
		ServiceClientTarget.clear();
	}

	/**
	 * Closes the HTTP clients.
	 *
	 * @throws IOException If a client cannot be closed.
	 */
	@AfterEach
	public void closeHttpClients() throws IOException {
		ServiceClientRetryAfterGateTest.blockingRelease.countDown();
		for (final CloseableHttpClient httpClient : this.httpClients) {
			httpClient.close();
		}
		this.httpClients.clear();
	}

	/**
	 * Gets the server endpoint.
	 *
	 * @param  host Host name to reach it by.
	 * @return      The server endpoint.
	 */
	private static String getEndpoint(
			final String host) {
		return "http://" + host + ":" + ServiceClientRetryAfterGateTest.SERVER.getAddress().getPort();
	}

	/**
	 * Gets a server URL answering a status with a {@code Retry-After}.
	 *
	 * @param  status     Status.
	 * @param  retryAfter {@code Retry-After} ({@code null} for none).
	 * @return            The URL.
	 */
	private static String getStatusUrl(
			final int status,
			final String retryAfter) {
		return ServiceClientRetryAfterGateTest.getEndpoint("localhost") + "/status/" + status
				+ (retryAfter == null ? "" : "?retry-after=" + URLEncoder.encode(retryAfter, StandardCharsets.UTF_8));
	}

	/**
	 * Creates a gate on the test clock, with the shipped statuses and holds.
	 *
	 * @param  mode             Default mode.
	 * @param  propertyResolver Per-target modes ({@code null} for none).
	 * @return                  The gate.
	 */
	private ServiceClientRetryAfterGate createGate(
			final ServiceClientRetryAfterGate.Mode mode,
			final MockEnvironment propertyResolver) {
		return new ServiceClientRetryAfterGate(ServiceClientRetryAfterGate.Settings.DEFAULTS.withMode(mode), propertyResolver,
				new MicrometerServiceClientMetrics(this.meterRegistry), this.clock::get);
	}

	/**
	 * Creates an HTTP client set up as the library's (retry strategy and gate).
	 *
	 * @param  gate Gate.
	 * @return      The HTTP client.
	 */
	private CloseableHttpClient createHttpClient(
			final ServiceClientRetryAfterGate gate) {
		final CloseableHttpClient httpClient = ServiceClientAutoConfiguration.customize(HttpClients.custom(), gate).build();
		this.httpClients.add(httpClient);
		return httpClient;
	}

	/**
	 * Sends a GET.
	 *
	 * @param  httpClient  HTTP client.
	 * @param  url         URL.
	 * @return             The answer.
	 * @throws IOException If the request fails.
	 */
	private static Answer get(
			final CloseableHttpClient httpClient,
			final String url) throws IOException {
		return httpClient.execute(new HttpGet(url), response -> {
			EntityUtils.consume(response.getEntity());
			return new Answer(response.getCode(),
					(response.getFirstHeader(HttpHeaders.RETRY_AFTER) == null ? null : response.getFirstHeader(HttpHeaders.RETRY_AFTER).getValue()),
					response.containsHeader(ServiceClientRetryAfterGate.SHORT_CIRCUITED_HEADER));
		});
	}

	/**
	 * Sends a GET under a target.
	 *
	 * @param  httpClient HTTP client.
	 * @param  target     Target.
	 * @param  url        URL.
	 * @return            The answer.
	 */
	private static Answer getFor(
			final CloseableHttpClient httpClient,
			final String target,
			final String url) {
		return ServiceClientTarget.runFor(target, () -> {
			try {
				return ServiceClientRetryAfterGateTest.get(httpClient, url);
			}
			catch (final IOException exception) {
				throw new IllegalStateException(exception);
			}
		});
	}

	/**
	 * Gets a counter of the test registry.
	 *
	 * @param  name Name.
	 * @param  tags Tags (name and value pairs).
	 * @return      The count (zero when absent).
	 */
	private double count(
			final String name,
			final String... tags) {
		return this.meterRegistry.find(name).tags(tags).counters().stream().mapToDouble(counter -> counter.count()).sum();
	}

	/**
	 * Gets the {@code Retry-After} seconds of an answer.
	 *
	 * @param  answer Answer.
	 * @return        The seconds.
	 */
	private static long getRetryAfterSeconds(
			final Answer answer) {
		return Long.parseLong(answer.retryAfter());
	}

	/**
	 * A 429 and a 503 are answered once, never re-sent by the HTTP client (with a
	 * long {@code Retry-After} or none, for a GET).
	 *
	 * @throws IOException If a request fails.
	 */
	@Test
	@DisplayName("A 429 or a 503 is never re-sent by the HTTP client")
	public void testThrottleAnswersAreNotResent() throws IOException {
		final CloseableHttpClient httpClient = this.createHttpClient(this.createGate(ServiceClientRetryAfterGate.Mode.OFF, null));
		final long startNanos = System.nanoTime();
		for (final int status : List.of(429, 503)) {
			for (final String retryAfter : Arrays.asList("1", null, Long.toString(ServiceClientRetryAfterGateTest.LONG_RETRY_AFTER_SECONDS))) {
				ServiceClientRetryAfterGateTest.SERVER_REQUESTS.set(0);
				Assertions.assertEquals(status, ServiceClientRetryAfterGateTest.get(httpClient, ServiceClientRetryAfterGateTest.getStatusUrl(status, retryAfter)).status());
				Assertions.assertEquals(1, ServiceClientRetryAfterGateTest.SERVER_REQUESTS.get(), status + " " + retryAfter);
			}
		}
		// The default would have slept at least 1 s per re-send (the 1 s ones).
		Assertions.assertTrue(Duration.ofNanos(System.nanoTime() - startNanos).compareTo(Duration.ofSeconds(10)) < 0);
	}

	/**
	 * Enforce: a 429 with a {@code Retry-After} arms the gate, and the next call is
	 * answered by the gate with no request sent: a 429 with the time left and the
	 * marker header. The answer and the short-circuit are counted, and the gauge
	 * shows the hold.
	 *
	 * @throws IOException If a request fails.
	 */
	@Test
	@DisplayName("Enforce: an armed gate short-circuits with no request, Retry-After the time left")
	public void testEnforceShortCircuitsWithoutRequest() throws IOException {
		final CloseableHttpClient httpClient = this.createHttpClient(this.createGate(ServiceClientRetryAfterGate.Mode.ENFORCE, null));
		Assertions.assertEquals(429, ServiceClientRetryAfterGateTest.get(httpClient, ServiceClientRetryAfterGateTest.getStatusUrl(429, "120")).status());
		this.clock.addAndGet(TimeUnit.SECONDS.toNanos(30));
		final Answer shortCircuited = ServiceClientRetryAfterGateTest.get(httpClient, ServiceClientRetryAfterGateTest.getEndpoint("localhost") + "/ok");
		Assertions.assertEquals(429, shortCircuited.status());
		Assertions.assertTrue(shortCircuited.isShortCircuited());
		Assertions.assertEquals(90, ServiceClientRetryAfterGateTest.getRetryAfterSeconds(shortCircuited));
		Assertions.assertEquals(1, ServiceClientRetryAfterGateTest.SERVER_REQUESTS.get());
		final String target = ServiceClientTarget.getHostTarget("http", "localhost", ServiceClientRetryAfterGateTest.SERVER.getAddress().getPort());
		Assertions.assertEquals(1, this.count(MicrometerServiceClientMetrics.RETRY_AFTER_RECEIVED, "target", target, "status", "429", "bucket", "1m-5m"));
		Assertions.assertEquals(1, this.count(MicrometerServiceClientMetrics.RETRY_AFTER_SHORT_CIRCUITED, "target", target, "mode", "enforce"));
		Assertions.assertEquals(90, this.meterRegistry.get(MicrometerServiceClientMetrics.RETRY_AFTER_THROTTLED_SECONDS).tag("target", target).gauge().value(),
				0.001);
	}

	/**
	 * Observe: the gate is armed the same way, but the next call goes through (and
	 * is counted as one enforce would have short-circuited).
	 *
	 * @throws IOException If a request fails.
	 */
	@Test
	@DisplayName("Observe: an armed gate counts what it would short-circuit and never blocks")
	public void testObserveNeverBlocks() throws IOException {
		final CloseableHttpClient httpClient = this.createHttpClient(this.createGate(ServiceClientRetryAfterGate.Mode.OBSERVE, null));
		Assertions.assertEquals(429, ServiceClientRetryAfterGateTest.get(httpClient, ServiceClientRetryAfterGateTest.getStatusUrl(429, "120")).status());
		final Answer passed = ServiceClientRetryAfterGateTest.get(httpClient, ServiceClientRetryAfterGateTest.getEndpoint("localhost") + "/ok");
		Assertions.assertEquals(200, passed.status());
		Assertions.assertFalse(passed.isShortCircuited());
		Assertions.assertEquals(2, ServiceClientRetryAfterGateTest.SERVER_REQUESTS.get());
		final String target = ServiceClientTarget.getHostTarget("http", "localhost", ServiceClientRetryAfterGateTest.SERVER.getAddress().getPort());
		Assertions.assertEquals(1, this.count(MicrometerServiceClientMetrics.RETRY_AFTER_SHORT_CIRCUITED, "target", target, "mode", "observe"));
	}

	/**
	 * Once the hold ends, of requests sent at once a single one (the probe)
	 * reaches the target; the others are short-circuited with the minimum hold.
	 * The probe's 200 opens the gate.
	 *
	 * @throws Exception If the test fails.
	 */
	@Test
	@DisplayName("After the hold, a single probe at a time reaches the target, and its answer opens the gate")
	public void testSingleProbeUnderConcurrency() throws Exception {
		final CloseableHttpClient httpClient = this.createHttpClient(this.createGate(ServiceClientRetryAfterGate.Mode.ENFORCE, null));
		Assertions.assertEquals(429, ServiceClientRetryAfterGateTest.get(httpClient, ServiceClientRetryAfterGateTest.getStatusUrl(429, "10")).status());
		this.clock.addAndGet(TimeUnit.SECONDS.toNanos(11));
		ServiceClientRetryAfterGateTest.SERVER_REQUESTS.set(0);
		ServiceClientRetryAfterGateTest.blockingRelease = new CountDownLatch(1);
		final int callers = 8;
		final CyclicBarrier startBarrier = new CyclicBarrier(callers);
		final ExecutorService callerExecutor = Executors.newFixedThreadPool(callers);
		try {
			final List<Future<Answer>> answers = new ArrayList<>();
			for (int callerIndex = 0; callerIndex < callers; callerIndex++) {
				answers.add(callerExecutor.submit(() -> {
					startBarrier.await(10, TimeUnit.SECONDS);
					return ServiceClientRetryAfterGateTest.get(httpClient, ServiceClientRetryAfterGateTest.getEndpoint("localhost") + "/blocking");
				}));
			}
			// Every other caller is answered at once, while the probe is held.
			final List<Answer> shortCircuited = new ArrayList<>();
			final long waitStartNanos = System.nanoTime();
			// Also waits for the probe to reach the server.
			while (((shortCircuited.size() < (callers - 1)) || (ServiceClientRetryAfterGateTest.SERVER_REQUESTS.get() == 0))
					&& ((System.nanoTime() - waitStartNanos) < TimeUnit.SECONDS.toNanos(20))) {
				shortCircuited.clear();
				answers.stream().filter(Future::isDone).forEach(answer -> shortCircuited.add(answer.resultNow()));
				Thread.sleep(10);
			}
			Assertions.assertEquals(callers - 1, shortCircuited.size());
			Assertions.assertTrue(shortCircuited.stream().allMatch(answer -> answer.isShortCircuited() && "2".equals(answer.retryAfter())));
			Assertions.assertEquals(1, ServiceClientRetryAfterGateTest.SERVER_REQUESTS.get());
			ServiceClientRetryAfterGateTest.blockingRelease.countDown();
			Assertions.assertEquals(callers, answers.stream().map(answer -> {
				try {
					return answer.get(10, TimeUnit.SECONDS);
				}
				catch (final Exception exception) {
					throw new IllegalStateException(exception);
				}
			}).filter(answer -> (answer.status() == 200) || answer.isShortCircuited()).count());
		}
		finally {
			callerExecutor.shutdownNow();
		}
		// The probe's answer opened the gate.
		Assertions.assertEquals(200, ServiceClientRetryAfterGateTest.get(httpClient, ServiceClientRetryAfterGateTest.getEndpoint("localhost") + "/ok").status());
		Assertions.assertEquals(2, ServiceClientRetryAfterGateTest.SERVER_REQUESTS.get());
		final String target = ServiceClientTarget.getHostTarget("http", "localhost", ServiceClientRetryAfterGateTest.SERVER.getAddress().getPort());
		Assertions.assertEquals(1, this.count(MicrometerServiceClientMetrics.RETRY_AFTER_PROBES, "target", target));
	}

	/**
	 * A probe answered with another throttle answer arms the gate again, for the
	 * new {@code Retry-After}.
	 *
	 * @throws IOException If a request fails.
	 */
	@Test
	@DisplayName("A probe answered with another 429 arms the gate again")
	public void testProbeReArms() throws IOException {
		final CloseableHttpClient httpClient = this.createHttpClient(this.createGate(ServiceClientRetryAfterGate.Mode.ENFORCE, null));
		Assertions.assertEquals(429, ServiceClientRetryAfterGateTest.get(httpClient, ServiceClientRetryAfterGateTest.getStatusUrl(429, "10")).status());
		this.clock.addAndGet(TimeUnit.SECONDS.toNanos(11));
		final Answer probe = ServiceClientRetryAfterGateTest.get(httpClient, ServiceClientRetryAfterGateTest.getStatusUrl(429, "30"));
		Assertions.assertFalse(probe.isShortCircuited());
		final Answer shortCircuited = ServiceClientRetryAfterGateTest.get(httpClient, ServiceClientRetryAfterGateTest.getEndpoint("localhost") + "/ok");
		Assertions.assertTrue(shortCircuited.isShortCircuited());
		Assertions.assertEquals(30, ServiceClientRetryAfterGateTest.getRetryAfterSeconds(shortCircuited));
		Assertions.assertEquals(2, ServiceClientRetryAfterGateTest.SERVER_REQUESTS.get());
	}

	/**
	 * The hold is capped at the maximum hold (a {@code Retry-After} of about 23
	 * hours holds for 5 minutes), and the gate's own 429 says so.
	 *
	 * @throws IOException If a request fails.
	 */
	@Test
	@DisplayName("A Retry-After longer than the maximum hold holds for the maximum only")
	public void testMaxHoldCap() throws IOException {
		final CloseableHttpClient httpClient = this.createHttpClient(this.createGate(ServiceClientRetryAfterGate.Mode.ENFORCE, null));
		ServiceClientRetryAfterGateTest.get(httpClient,
				ServiceClientRetryAfterGateTest.getStatusUrl(429, Long.toString(ServiceClientRetryAfterGateTest.LONG_RETRY_AFTER_SECONDS)));
		final Answer shortCircuited = ServiceClientRetryAfterGateTest.get(httpClient, ServiceClientRetryAfterGateTest.getEndpoint("localhost") + "/ok");
		Assertions.assertTrue(shortCircuited.isShortCircuited());
		Assertions.assertEquals(300, ServiceClientRetryAfterGateTest.getRetryAfterSeconds(shortCircuited));
		this.clock.addAndGet(TimeUnit.MINUTES.toNanos(5));
		Assertions.assertEquals(200, ServiceClientRetryAfterGateTest.get(httpClient, ServiceClientRetryAfterGateTest.getEndpoint("localhost") + "/ok").status());
		Assertions.assertEquals(2, ServiceClientRetryAfterGateTest.SERVER_REQUESTS.get());
	}

	/**
	 * What arms nothing: a {@code Retry-After} under the minimum hold, a throttle
	 * status with none (or one not understood), and a status that is not a
	 * throttle status; a 503 with a long enough one arms it.
	 *
	 * @throws IOException If a request fails.
	 */
	@Test
	@DisplayName("A Retry-After under the minimum hold, none, or on another status arms nothing; a 503 does")
	public void testMinHoldAndStatuses() throws IOException {
		final CloseableHttpClient httpClient = this.createHttpClient(this.createGate(ServiceClientRetryAfterGate.Mode.ENFORCE, null));
		final String okUrl = ServiceClientRetryAfterGateTest.getEndpoint("localhost") + "/ok";
		for (final String url : List.of(ServiceClientRetryAfterGateTest.getStatusUrl(429, "1"), ServiceClientRetryAfterGateTest.getStatusUrl(429, null),
				ServiceClientRetryAfterGateTest.getStatusUrl(429, "soon"), ServiceClientRetryAfterGateTest.getStatusUrl(500, "60"))) {
			ServiceClientRetryAfterGateTest.SERVER_REQUESTS.set(0);
			ServiceClientRetryAfterGateTest.get(httpClient, url);
			Assertions.assertFalse(ServiceClientRetryAfterGateTest.get(httpClient, okUrl).isShortCircuited(), url);
			Assertions.assertEquals(2, ServiceClientRetryAfterGateTest.SERVER_REQUESTS.get(), url);
		}
		final String target = ServiceClientTarget.getHostTarget("http", "localhost", ServiceClientRetryAfterGateTest.SERVER.getAddress().getPort());
		Assertions.assertEquals(1, this.count(MicrometerServiceClientMetrics.RETRY_AFTER_RECEIVED, "target", target, "bucket", "none"));
		Assertions.assertEquals(1, this.count(MicrometerServiceClientMetrics.RETRY_AFTER_RECEIVED, "target", target, "bucket", "invalid"));
		Assertions.assertEquals(1, this.count(MicrometerServiceClientMetrics.RETRY_AFTER_RECEIVED, "target", target, "bucket", "0-10s"));
		ServiceClientRetryAfterGateTest.get(httpClient, ServiceClientRetryAfterGateTest.getStatusUrl(503, "3"));
		Assertions.assertEquals(3, ServiceClientRetryAfterGateTest.getRetryAfterSeconds(ServiceClientRetryAfterGateTest.get(httpClient, okUrl)));
	}

	/**
	 * A {@code Retry-After} as an HTTP date holds until that date, taken from
	 * the clock of {@link DateTimeHelper} (fixed here, so the hold is exact).
	 *
	 * @throws IOException If a request fails.
	 */
	@Test
	@DisplayName("A Retry-After as an HTTP date holds until that date")
	public void testHttpDateRetryAfter() throws IOException {
		final Clock previousClock = DateTimeHelper.getClock();
		final Instant now = Instant.parse("2026-12-09T21:45:00Z");
		DateTimeHelper.setClock(Clock.fixed(now, ZoneOffset.UTC));
		try {
			final CloseableHttpClient httpClient = this.createHttpClient(this.createGate(ServiceClientRetryAfterGate.Mode.ENFORCE, null));
			ServiceClientRetryAfterGateTest.get(httpClient, ServiceClientRetryAfterGateTest.getStatusUrl(429, DateUtils.formatStandardDate(now.plusSeconds(120))));
			final Answer shortCircuited = ServiceClientRetryAfterGateTest.get(httpClient, ServiceClientRetryAfterGateTest.getEndpoint("localhost") + "/ok");
			Assertions.assertTrue(shortCircuited.isShortCircuited());
			Assertions.assertEquals(120, ServiceClientRetryAfterGateTest.getRetryAfterSeconds(shortCircuited));
		}
		finally {
			DateTimeHelper.setClock(previousClock);
		}
	}

	/**
	 * A probe that fails with no answer (the connection dropped) lets the next
	 * request probe: the target is called again.
	 *
	 * @throws IOException If a request fails.
	 */
	@Test
	@DisplayName("A probe that gets no answer lets the next request probe")
	public void testProbeWithoutAnswerLetsNextProbe() throws IOException {
		final CloseableHttpClient httpClient = this.createHttpClient(this.createGate(ServiceClientRetryAfterGate.Mode.ENFORCE, null));
		ServiceClientRetryAfterGateTest.get(httpClient, ServiceClientRetryAfterGateTest.getStatusUrl(429, "10"));
		this.clock.addAndGet(TimeUnit.SECONDS.toNanos(11));
		ServiceClientRetryAfterGateTest.SERVER_REQUESTS.set(0);
		Assertions.assertThrows(IOException.class, () -> ServiceClientRetryAfterGateTest.get(httpClient, ServiceClientRetryAfterGateTest.getEndpoint("localhost") + "/drop"));
		final int dropRequests = ServiceClientRetryAfterGateTest.SERVER_REQUESTS.get();
		Assertions.assertTrue(dropRequests >= 1);
		Assertions.assertEquals(200, ServiceClientRetryAfterGateTest.get(httpClient, ServiceClientRetryAfterGateTest.getEndpoint("localhost") + "/ok").status());
		Assertions.assertEquals(dropRequests + 1, ServiceClientRetryAfterGateTest.SERVER_REQUESTS.get());
	}

	/**
	 * A probe out for longer than the maximum hold no longer holds the gate: the
	 * next request probes (and its answer opens the gate).
	 *
	 * @throws Exception If the test fails.
	 */
	@Test
	@DisplayName("A probe out for longer than the maximum hold lets another request probe")
	public void testStaleProbeLetsNextProbe() throws Exception {
		final CloseableHttpClient httpClient = this.createHttpClient(this.createGate(ServiceClientRetryAfterGate.Mode.ENFORCE, null));
		ServiceClientRetryAfterGateTest.get(httpClient, ServiceClientRetryAfterGateTest.getStatusUrl(429, "10"));
		this.clock.addAndGet(TimeUnit.SECONDS.toNanos(11));
		ServiceClientRetryAfterGateTest.SERVER_REQUESTS.set(0);
		ServiceClientRetryAfterGateTest.blockingRelease = new CountDownLatch(1);
		final ExecutorService probeExecutor = Executors.newSingleThreadExecutor();
		try {
			final Future<Answer> stalledProbe = probeExecutor
					.submit(() -> ServiceClientRetryAfterGateTest.get(httpClient, ServiceClientRetryAfterGateTest.getEndpoint("localhost") + "/blocking"));
			final long waitStartNanos = System.nanoTime();
			while ((ServiceClientRetryAfterGateTest.SERVER_REQUESTS.get() == 0) && ((System.nanoTime() - waitStartNanos) < TimeUnit.SECONDS.toNanos(20))) {
				Thread.sleep(10);
			}
			Assertions.assertEquals(1, ServiceClientRetryAfterGateTest.SERVER_REQUESTS.get());
			// Still within the maximum hold: held.
			Assertions.assertTrue(ServiceClientRetryAfterGateTest.get(httpClient, ServiceClientRetryAfterGateTest.getEndpoint("localhost") + "/ok").isShortCircuited());
			this.clock.addAndGet(TimeUnit.MINUTES.toNanos(5));
			Assertions.assertEquals(200, ServiceClientRetryAfterGateTest.get(httpClient, ServiceClientRetryAfterGateTest.getEndpoint("localhost") + "/ok").status());
			Assertions.assertEquals(2, ServiceClientRetryAfterGateTest.SERVER_REQUESTS.get());
			ServiceClientRetryAfterGateTest.blockingRelease.countDown();
			Assertions.assertEquals(200, stalledProbe.get(10, TimeUnit.SECONDS).status());
		}
		finally {
			probeExecutor.shutdownNow();
		}
	}

	/**
	 * A target's own mode wins over the default, and the gates are per target:
	 * the enforced target is short-circuited, the observed one (same host) is not.
	 */
	@Test
	@DisplayName("A per-target mode wins over the default, and each target has a gate of its own")
	public void testPerTargetMode() {
		final ServiceClientRetryAfterGate gate = this.createGate(ServiceClientRetryAfterGate.Mode.OBSERVE,
				new MockEnvironment().withProperty(ServiceClientRetryAfterGate.PROPERTY_PREFIX + "mode.EnforcedClient", "enforce")
						.withProperty(ServiceClientRetryAfterGate.PROPERTY_PREFIX + "mode.InvalidClient", "sometimes"));
		Assertions.assertEquals(ServiceClientRetryAfterGate.Mode.ENFORCE, gate.getMode("EnforcedClient"));
		Assertions.assertEquals(ServiceClientRetryAfterGate.Mode.OBSERVE, gate.getMode("ObservedClient"));
		Assertions.assertEquals(ServiceClientRetryAfterGate.Mode.OBSERVE, gate.getMode("InvalidClient"));
		// An invalid override fails the startup check (the gate keeps a safe mode for
		// the keys the check cannot list).
		Assertions.assertThrows(IllegalArgumentException.class, () -> ServiceClientRetryAfterGate.validateTargetModes(
				new MockEnvironment().withProperty(ServiceClientRetryAfterGate.PROPERTY_PREFIX + "mode.InvalidClient", "sometimes")));
		Assertions.assertDoesNotThrow(() -> ServiceClientRetryAfterGate.validateTargetModes(
				new MockEnvironment().withProperty(ServiceClientRetryAfterGate.PROPERTY_PREFIX + "mode.EnforcedClient", "enforce")));
		// Under a global enforce, an invalid override still refuses nothing.
		Assertions.assertEquals(ServiceClientRetryAfterGate.Mode.OBSERVE, this.createGate(ServiceClientRetryAfterGate.Mode.ENFORCE,
				new MockEnvironment().withProperty(ServiceClientRetryAfterGate.PROPERTY_PREFIX + "mode.InvalidClient", "of")).getMode("InvalidClient"));
		final CloseableHttpClient httpClient = this.createHttpClient(gate);
		final String okUrl = ServiceClientRetryAfterGateTest.getEndpoint("localhost") + "/ok";
		for (final String target : List.of("EnforcedClient", "ObservedClient")) {
			ServiceClientRetryAfterGateTest.getFor(httpClient, target, ServiceClientRetryAfterGateTest.getStatusUrl(429, "60"));
		}
		Assertions.assertTrue(ServiceClientRetryAfterGateTest.getFor(httpClient, "EnforcedClient", okUrl).isShortCircuited());
		Assertions.assertEquals(200, ServiceClientRetryAfterGateTest.getFor(httpClient, "ObservedClient", okUrl).status());
		// The host outside any target has a gate of its own, still open.
		Assertions.assertEquals(200, ServiceClientRetryAfterGateTest.getFor(httpClient, null, okUrl).status());
		Assertions.assertEquals(4, ServiceClientRetryAfterGateTest.SERVER_REQUESTS.get());
	}

	/**
	 * Creates a limiter on the test clock (enforce, minimum 1, windows of 1 s
	 * closing with 1 sample) whose target ran its warm-up with a 100 ms latency.
	 *
	 * @param  target Target.
	 * @return        The limiter.
	 */
	private ServiceClientConcurrencyLimiter createWarmLimiter(
			final String target) {
		final ServiceClientConcurrencyLimiter limiter = new ServiceClientConcurrencyLimiter(
				new ServiceClientConcurrencyLimiter.Settings(ServiceClientConcurrencyLimiter.Mode.ENFORCE, 1, 256, 20, Duration.ofSeconds(1), 1, 3.0,
						Duration.ofMinutes(10), List.of(429, 503), 2.0, Duration.ZERO),
				null, ServiceClientMetrics.NONE, this.clock::get);
		for (int windowIndex = 0; windowIndex < ServiceClientConcurrencyLimiter.WARM_UP_WINDOWS; windowIndex++) {
			final ServiceClientConcurrencyLimiter.Permit permit = limiter.acquire(target);
			limiter.recordAttempt(permit, TimeUnit.MILLISECONDS.toNanos(100), true, false);
			this.clock.addAndGet(TimeUnit.SECONDS.toNanos(1));
			limiter.release(permit);
		}
		final ServiceClientConcurrencyLimiter.Snapshot snapshot = limiter.getSnapshot(target).orElseThrow();
		Assertions.assertEquals(ServiceClientConcurrencyLimiter.WARM_UP_WINDOWS, snapshot.windows());
		Assertions.assertEquals(Duration.ofMillis(100), snapshot.baselineLatency());
		Assertions.assertEquals(20, snapshot.limit());
		return limiter;
	}

	/**
	 * Creates a service client over an HTTP client set up as the library's, with an
	 * executor over a limiter.
	 *
	 * @param  gate    Gate.
	 * @param  limiter Limiter.
	 * @return         The service client.
	 */
	private GenericRestServiceClient createServiceClient(
			final ServiceClientRetryAfterGate gate,
			final ServiceClientConcurrencyLimiter limiter) {
		final GenericRestServiceClient serviceClient = new GenericRestServiceClient() {

			{
				this.setObjectMapper(new ObjectMapper());
			}

		};
		serviceClient.setRestTemplate(new RestTemplate(new HttpComponentsClientHttpRequestFactory(this.createHttpClient(gate))));
		serviceClient.setFailoverExecutor(new ServiceClientFailoverExecutor(true, 3, new String[] { "GET" }, new String[] { "429", "502", "503", "504" },
				new String[] { "429" }, false, Duration.ZERO, new ServiceClientEndpointBalancer(ServiceClientEndpointBalancer.Strategy.LEAST_IN_FLIGHT,
						Duration.ofSeconds(10)),
				new ServiceClientEndpointResolver(Duration.ZERO, ServiceClientMetrics.NONE), ServiceClientRequestFactory.READ_TIMEOUT_SCOPE,
				ServiceClientMetrics.NONE, limiter));
		return serviceClient;
	}

	/**
	 * Asserts that a call failed fast with a 429 with a long {@code Retry-After}: a business
	 * exception carrying its retry in, after a single request.
	 *
	 * @param call Call.
	 */
	private static void assertFailsFastWithRetryIn(
			final Executable call) {
		final long startNanos = System.nanoTime();
		final BusinessException exception = Assertions.assertTimeoutPreemptively(Duration.ofSeconds(30),
				() -> Assertions.assertThrows(BusinessException.class, call));
		Assertions.assertTrue(Duration.ofNanos(System.nanoTime() - startNanos).compareTo(Duration.ofSeconds(10)) < 0);
		Assertions.assertEquals(429, exception.getStatusCode());
		Assertions.assertEquals(Duration.ofSeconds(ServiceClientRetryAfterGateTest.LONG_RETRY_AFTER_SECONDS), exception.getRetryIn());
		Assertions.assertEquals(1, ServiceClientRetryAfterGateTest.SERVER_REQUESTS.get());
	}

	/**
	 * Asserts that the window the 429 fell in closed overloaded, lowering the
	 * limit, with the baseline latency unchanged.
	 *
	 * @param limiter Limiter.
	 * @param target  Target.
	 */
	private static void assertOverloadRecorded(
			final ServiceClientConcurrencyLimiter limiter,
			final String target) {
		final ServiceClientConcurrencyLimiter.Snapshot snapshot = limiter.getSnapshot(target).orElseThrow();
		Assertions.assertEquals(ServiceClientConcurrencyLimiter.WARM_UP_WINDOWS + 1, snapshot.windows());
		Assertions.assertTrue(snapshot.isOverloaded());
		Assertions.assertTrue(snapshot.limit() < 20, Integer.toString(snapshot.limit()));
		Assertions.assertEquals(Duration.ofMillis(100), snapshot.baselineLatency());
		Assertions.assertEquals(0, snapshot.inFlight());
	}

	/**
	 * A 429 with a {@code Retry-After} of about 23 hours, through a
	 * generated client's call (endpoint list and target). It fails at once with a
	 * business exception carrying the retry in, after a single request, and the
	 * concurrency limit records it as an overload (the window closes overloaded,
	 * the limit is lowered).
	 */
	@Test
	@DisplayName("A 429 with a 23-hour Retry-After fails fast through a target, once, as a limiter overload")
	public void testLongRetryAfterThroughTarget() {
		final String target = "RetryAfterLongClient";
		final ServiceClientConcurrencyLimiter limiter = this.createWarmLimiter(target);
		final GenericRestServiceClient serviceClient = this.createServiceClient(this.createGate(ServiceClientRetryAfterGate.Mode.OBSERVE, null), limiter);
		this.clock.addAndGet(TimeUnit.SECONDS.toNanos(1));
		ServiceClientRetryAfterGateTest.assertFailsFastWithRetryIn(() -> serviceClient.executeOperation(
				List.of(ServiceClientRetryAfterGateTest.getEndpoint("localhost")),
				"/status/429?retry-after=" + ServiceClientRetryAfterGateTest.LONG_RETRY_AFTER_SECONDS, HttpMethod.GET, null, null, null,
				ServiceClientRetryAfterGateTest.STRING_RESPONSE, null, null, target));
		ServiceClientRetryAfterGateTest.assertOverloadRecorded(limiter, target);
	}

	/**
	 * A 429 with a long {@code Retry-After} through the full-URL overload: the same, under the host as
	 * target (the call now takes a permit of its own limit).
	 */
	@Test
	@DisplayName("A 429 with a 23-hour Retry-After fails fast through the full-URL overload, once, as a limiter overload of its host")
	public void testLongRetryAfterThroughFullUrl() {
		final String target = ServiceClientTarget.getHostTarget("http", "localhost", ServiceClientRetryAfterGateTest.SERVER.getAddress().getPort());
		final ServiceClientConcurrencyLimiter limiter = this.createWarmLimiter(target);
		final GenericRestServiceClient serviceClient = this.createServiceClient(this.createGate(ServiceClientRetryAfterGate.Mode.OBSERVE, null), limiter);
		this.clock.addAndGet(TimeUnit.SECONDS.toNanos(1));
		ServiceClientRetryAfterGateTest.assertFailsFastWithRetryIn(() -> serviceClient.executeOperation(
				ServiceClientRetryAfterGateTest.getStatusUrl(429, Long.toString(ServiceClientRetryAfterGateTest.LONG_RETRY_AFTER_SECONDS)), HttpMethod.GET,
				null, null, null, ServiceClientRetryAfterGateTest.STRING_RESPONSE));
		ServiceClientRetryAfterGateTest.assertOverloadRecorded(limiter, target);
	}

	/**
	 * A full URL whose host is a URI template is sent through the template
	 * directly, as before: it takes no permit and gets no host target.
	 *
	 * @throws BusinessException If the call fails.
	 */
	@Test
	@DisplayName("A full URL with a templated host is sent directly, with no permit")
	public void testTemplatedHostSentDirectly() throws BusinessException {
		final String target = ServiceClientTarget.getHostTarget("http", "localhost", ServiceClientRetryAfterGateTest.SERVER.getAddress().getPort());
		final AtomicInteger acquisitions = new AtomicInteger();
		final ServiceClientConcurrencyLimiter limiter = new ServiceClientConcurrencyLimiter(ServiceClientConcurrencyLimiter.Settings.DEFAULTS, null,
				ServiceClientMetrics.NONE, this.clock::get) {

			/**
			 * @see ServiceClientConcurrencyLimiter#acquire(String)
			 */
			@Override
			public Permit acquire(
					final String acquiredTarget) throws IntegrationException {
				acquisitions.incrementAndGet();
				return super.acquire(acquiredTarget);
			}

		};
		final GenericRestServiceClient serviceClient = this.createServiceClient(this.createGate(ServiceClientRetryAfterGate.Mode.OFF, null), limiter);
		final Map<String, Object> uriParameters = new HashMap<>(Map.of("host", "localhost"));
		Assertions.assertEquals(200, serviceClient.executeOperation("http://{host}:" + ServiceClientRetryAfterGateTest.SERVER.getAddress().getPort() + "/ok", HttpMethod.GET, null, null, uriParameters,
				ServiceClientRetryAfterGateTest.STRING_RESPONSE).getStatusCode().value());
		Assertions.assertEquals(1, ServiceClientRetryAfterGateTest.SERVER_REQUESTS.get());
		Assertions.assertTrue(limiter.getSnapshot(target).isEmpty());
		// Through the executor, a permit would be asked for (under no target).
		Assertions.assertEquals(0, acquisitions.get());
	}

	/**
	 * A burst of fast 429s does not drag the baseline latency down (they are
	 * overload outcomes with no latency sample).
	 */
	@Test
	@DisplayName("A burst of fast 429s leaves the limiter baseline latency unchanged")
	public void testFastThrottleAnswersKeepBaseline() {
		final String target = "RetryAfterBurstClient";
		final ServiceClientConcurrencyLimiter limiter = this.createWarmLimiter(target);
		final GenericRestServiceClient serviceClient = this.createServiceClient(this.createGate(ServiceClientRetryAfterGate.Mode.OFF, null), limiter);
		for (int callIndex = 0; callIndex < 20; callIndex++) {
			if (callIndex == 19) {
				this.clock.addAndGet(TimeUnit.SECONDS.toNanos(1));
			}
			Assertions.assertThrows(BusinessException.class, () -> serviceClient.executeOperation(List.of(ServiceClientRetryAfterGateTest.getEndpoint("localhost")),
					"/status/429", HttpMethod.GET, null, null, null, ServiceClientRetryAfterGateTest.STRING_RESPONSE, null, null, target));
		}
		Assertions.assertEquals(20, ServiceClientRetryAfterGateTest.SERVER_REQUESTS.get());
		ServiceClientRetryAfterGateTest.assertOverloadRecorded(limiter, target);
	}

	/**
	 * A short-circuited attempt is not retried on another endpoint (even with 429
	 * among the retry statuses) and puts no endpoint in cooldown: the second call
	 * to a held target sends nothing at all.
	 */
	@Test
	@DisplayName("A short-circuited attempt is not failed over and puts no endpoint in cooldown")
	public void testShortCircuitNotFailedOver() {
		final String target = "RetryAfterFailoverClient";
		final ServiceClientEndpointBalancer balancer = new ServiceClientEndpointBalancer(ServiceClientEndpointBalancer.Strategy.LEAST_IN_FLIGHT,
				Duration.ofSeconds(10));
		final GenericRestServiceClient serviceClient = this.createServiceClient(
				this.createGate(ServiceClientRetryAfterGate.Mode.ENFORCE, null), ServiceClientConcurrencyLimiter.NONE);
		serviceClient.setFailoverExecutor(new ServiceClientFailoverExecutor(true, 3, new String[] { "GET" }, new String[] { "429" }, new String[] { "429" },
				false, Duration.ZERO, balancer, new ServiceClientEndpointResolver(Duration.ZERO, ServiceClientMetrics.NONE),
				ServiceClientRequestFactory.READ_TIMEOUT_SCOPE, ServiceClientMetrics.NONE, ServiceClientConcurrencyLimiter.NONE));
		final List<String> endpoints = List.of(ServiceClientRetryAfterGateTest.getEndpoint("localhost"), ServiceClientRetryAfterGateTest.getEndpoint("127.0.0.1"));
		// The first attempt arms the gate (and cools its endpoint down: 429 is a
		// cooldown status here); the retry on the other endpoint is short-circuited.
		Assertions.assertThrows(BusinessException.class, () -> serviceClient.executeOperation(endpoints, "/status/429?retry-after=60", HttpMethod.GET, null,
				null, null, ServiceClientRetryAfterGateTest.STRING_RESPONSE, null, null, target));
		Assertions.assertEquals(1, ServiceClientRetryAfterGateTest.SERVER_REQUESTS.get());
		Assertions.assertEquals(1, endpoints.stream().filter(balancer::isCoolingDown).count());
		Assertions.assertEquals(1, this.count(MicrometerServiceClientMetrics.RETRY_AFTER_SHORT_CIRCUITED, "target", target, "mode", "enforce"));
		final BusinessException shortCircuited = Assertions.assertThrows(BusinessException.class, () -> serviceClient.executeOperation(endpoints, "/ok",
				HttpMethod.GET, null, null, null, ServiceClientRetryAfterGateTest.STRING_RESPONSE, null, null, target));
		Assertions.assertEquals(429, shortCircuited.getStatusCode());
		Assertions.assertEquals(Duration.ofSeconds(60), shortCircuited.getRetryIn());
		// A single attempt: a retry on the other endpoint would be short-circuited too.
		Assertions.assertEquals(2, this.count(MicrometerServiceClientMetrics.RETRY_AFTER_SHORT_CIRCUITED, "target", target, "mode", "enforce"));
		Assertions.assertEquals(1, ServiceClientRetryAfterGateTest.SERVER_REQUESTS.get());
		Assertions.assertEquals(1, endpoints.stream().filter(balancer::isCoolingDown).count());
	}

	/**
	 * The limiter tracks the age of the oldest operation in flight per target.
	 */
	@Test
	@DisplayName("The limiter tracks the age of the oldest operation in flight")
	public void testOldestInFlight() {
		final String target = "OldestInFlightClient";
		final ServiceClientConcurrencyLimiter limiter = new ServiceClientConcurrencyLimiter(ServiceClientConcurrencyLimiter.Settings.DEFAULTS, null,
				new MicrometerServiceClientMetrics(this.meterRegistry), this.clock::get);
		final ServiceClientConcurrencyLimiter.Permit oldestPermit = limiter.acquire(target);
		final ServiceClientConcurrencyLimiter.OperationTracking oldestTracking = limiter.trackOperation(oldestPermit);
		this.clock.addAndGet(TimeUnit.SECONDS.toNanos(5));
		final ServiceClientConcurrencyLimiter.Permit newestPermit = limiter.acquire(target);
		final ServiceClientConcurrencyLimiter.OperationTracking newestTracking = limiter.trackOperation(newestPermit);
		this.clock.addAndGet(TimeUnit.SECONDS.toNanos(1));
		Assertions.assertEquals(Duration.ofSeconds(6), limiter.getOldestInFlight(target));
		Assertions.assertEquals(6, this.meterRegistry.get(MicrometerServiceClientMetrics.LIMIT_IN_FLIGHT_OLDEST).tag("target", target).gauge().value(), 0.001);
		oldestTracking.end();
		limiter.release(oldestPermit);
		Assertions.assertEquals(Duration.ofSeconds(1), limiter.getOldestInFlight(target));
		newestTracking.end();
		limiter.release(newestPermit);
		Assertions.assertEquals(Duration.ZERO, limiter.getOldestInFlight(target));
		Assertions.assertSame(ServiceClientConcurrencyLimiter.OperationTracking.NONE, limiter.trackOperation(null));
	}


	/**
	 * A real answer carrying the gate's marker (passed on by a proxy or another
	 * service) does not read as short-circuited: the gate removes the marker, in
	 * mode off and when gating.
	 *
	 * @throws IOException If a request fails.
	 */
	@Test
	@DisplayName("A real answer carrying the gate's marker does not read as short-circuited")
	public void testPassedOnMarkerRemoved() throws IOException {
		for (final ServiceClientRetryAfterGate.Mode mode : List.of(ServiceClientRetryAfterGate.Mode.OFF, ServiceClientRetryAfterGate.Mode.ENFORCE)) {
			final CloseableHttpClient httpClient = this.createHttpClient(this.createGate(mode, null));
			final Answer answer = ServiceClientRetryAfterGateTest.get(httpClient, ServiceClientRetryAfterGateTest.getStatusUrl(429, null) + "?marker");
			Assertions.assertEquals(429, answer.status(), mode.getPropertyValue());
			Assertions.assertFalse(answer.isShortCircuited(), mode.getPropertyValue());
		}
		Assertions.assertEquals(2, ServiceClientRetryAfterGateTest.SERVER_REQUESTS.get());
	}

	/**
	 * A real 429 carrying the gate's marker is failed over and cools its endpoint
	 * down like any real 429 (the executor does not take it for a call never
	 * sent).
	 */
	@Test
	@DisplayName("A real 429 carrying the gate's marker is failed over and cools its endpoint down")
	public void testPassedOnMarkerFailedOver() {
		final String target = "RetryAfterMarkerClient";
		final ServiceClientEndpointBalancer balancer = new ServiceClientEndpointBalancer(ServiceClientEndpointBalancer.Strategy.LEAST_IN_FLIGHT,
				Duration.ofSeconds(10));
		final GenericRestServiceClient serviceClient = this.createServiceClient(
				this.createGate(ServiceClientRetryAfterGate.Mode.ENFORCE, null), ServiceClientConcurrencyLimiter.NONE);
		serviceClient.setFailoverExecutor(new ServiceClientFailoverExecutor(true, 3, new String[] { "GET" }, new String[] { "429" }, new String[] { "429" },
				false, Duration.ZERO, balancer, new ServiceClientEndpointResolver(Duration.ZERO, ServiceClientMetrics.NONE),
				ServiceClientRequestFactory.READ_TIMEOUT_SCOPE, ServiceClientMetrics.NONE, ServiceClientConcurrencyLimiter.NONE));
		final List<String> endpoints = List.of(ServiceClientRetryAfterGateTest.getEndpoint("localhost"), ServiceClientRetryAfterGateTest.getEndpoint("127.0.0.1"));
		Assertions.assertThrows(BusinessException.class, () -> serviceClient.executeOperation(endpoints, "/status/429?marker", HttpMethod.GET, null, null,
				null, ServiceClientRetryAfterGateTest.STRING_RESPONSE, null, null, target));
		Assertions.assertTrue(ServiceClientRetryAfterGateTest.SERVER_REQUESTS.get() >= 2, Integer.toString(ServiceClientRetryAfterGateTest.SERVER_REQUESTS.get()));
		Assertions.assertEquals(2, endpoints.stream().filter(balancer::isCoolingDown).count());
		Assertions.assertEquals(0, this.count(MicrometerServiceClientMetrics.RETRY_AFTER_SHORT_CIRCUITED, "target", target, "mode", "enforce"));
	}

	/**
	 * A call through the executor ends its in-flight tracking, when it succeeds
	 * and when it fails (an entry left behind would show a stuck, growing oldest
	 * age).
	 */
	@Test
	@DisplayName("A call through the executor ends its in-flight tracking, on success and on failure")
	public void testExecutorEndsInFlightTracking() {
		final String target = "RetryAfterTrackingClient";
		final ServiceClientConcurrencyLimiter limiter = this.createWarmLimiter(target);
		final GenericRestServiceClient serviceClient = this.createServiceClient(this.createGate(ServiceClientRetryAfterGate.Mode.OFF, null), limiter);
		final List<String> endpoints = List.of(ServiceClientRetryAfterGateTest.getEndpoint("localhost"));
		Assertions.assertDoesNotThrow(() -> serviceClient.executeOperation(endpoints, "/ok", HttpMethod.GET, null, null, null,
				ServiceClientRetryAfterGateTest.STRING_RESPONSE, null, null, target));
		this.clock.addAndGet(TimeUnit.SECONDS.toNanos(1));
		Assertions.assertEquals(Duration.ZERO, limiter.getOldestInFlight(target));
		Assertions.assertThrows(IntegrationException.class, () -> serviceClient.executeOperation(endpoints, "/status/500", HttpMethod.GET, null, null, null,
				ServiceClientRetryAfterGateTest.STRING_RESPONSE, null, null, target));
		this.clock.addAndGet(TimeUnit.SECONDS.toNanos(1));
		Assertions.assertEquals(Duration.ZERO, limiter.getOldestInFlight(target));
	}


	/**
	 * A host called outside any target past the host cap is not gated (it is not
	 * held together with the other hosts past the cap).
	 *
	 * @throws IOException If a request fails.
	 */
	@Test
	@DisplayName("A host past the host cap is not gated")
	public void testHostPastCapNotGated() throws IOException {
		for (int hostIndex = 0; hostIndex < ServiceClientTarget.MAX_HOST_TARGETS; hostIndex++) {
			Assertions.assertNotEquals(ServiceClientTarget.NONE, ServiceClientTarget.getUrlTarget("https://host" + hostIndex + ".example.com/path"));
		}
		final CloseableHttpClient httpClient = this.createHttpClient(this.createGate(ServiceClientRetryAfterGate.Mode.ENFORCE, null));
		Assertions.assertEquals(429, ServiceClientRetryAfterGateTest.get(httpClient, ServiceClientRetryAfterGateTest.getStatusUrl(429, "60")).status());
		Assertions.assertFalse(ServiceClientRetryAfterGateTest.get(httpClient, ServiceClientRetryAfterGateTest.getEndpoint("localhost") + "/ok").isShortCircuited());
		Assertions.assertEquals(2, ServiceClientRetryAfterGateTest.SERVER_REQUESTS.get());
	}


	/**
	 * A target past the gate cap is not gated.
	 */
	@Test
	@DisplayName("A target past the gate cap is not gated")
	public void testTargetPastGateCapNotGated() {
		final CloseableHttpClient httpClient = this.createHttpClient(this.createGate(ServiceClientRetryAfterGate.Mode.ENFORCE, null));
		final String okUrl = ServiceClientRetryAfterGateTest.getEndpoint("localhost") + "/ok";
		for (int targetIndex = 0; targetIndex < ServiceClientRetryAfterGate.MAX_GATES; targetIndex++) {
			Assertions.assertEquals(200, ServiceClientRetryAfterGateTest.getFor(httpClient, "CappedClient" + targetIndex, okUrl).status());
		}
		final String pastCapTarget = "PastCapClient";
		Assertions.assertEquals(429,
				ServiceClientRetryAfterGateTest.getFor(httpClient, pastCapTarget, ServiceClientRetryAfterGateTest.getStatusUrl(429, "60")).status());
		Assertions.assertFalse(ServiceClientRetryAfterGateTest.getFor(httpClient, pastCapTarget, okUrl).isShortCircuited());
		Assertions.assertEquals(ServiceClientRetryAfterGate.MAX_GATES + 2, ServiceClientRetryAfterGateTest.SERVER_REQUESTS.get());
	}

	/**
	 * A full URL the parser rejects gets no target of its own, without failing.
	 */
	@Test
	@DisplayName("A full URL the parser rejects gets no target of its own")
	public void testUnparsedUrlHasNoTarget() {
		Assertions.assertEquals(ServiceClientTarget.NONE, ServiceClientTarget.getUrlTarget("http://bad host.example.com/path"));
	}

}
