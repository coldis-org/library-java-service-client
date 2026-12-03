package org.coldis.library.test.service.limit.rate;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Objects;
import java.util.Random;

import org.coldis.library.exception.IntegrationException;
import org.coldis.library.helper.DateTimeHelper;
import org.coldis.library.test.TestHelper;
import org.coldis.library.test.service.AbstractServiceTest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.testcontainers.containers.GenericContainer;

/**
 * Abstract rate limit test. Subclasses provide the annotated methods with the
 * appropriate limiter configuration.
 */
public abstract class AbstractRateLimitTest extends AbstractServiceTest {

	/**
	 * Redis container.
	 */
	public static GenericContainer<?> REDIS_CONTAINER = TestHelper.createRedisContainer();



	/**
	 * Logger.
	 */
	private static final Logger LOGGER = LoggerFactory.getLogger(AbstractRateLimitTest.class);

	/**
	 * Pins the test clock to a fixed instant so the rate limiter's bucket math
	 * is fully deterministic — only explicit moveClockBy calls advance time
	 * (real CPU time during loops does not).
	 */
	@Override
	@BeforeEach
	public void beforeEach() {
		super.beforeEach();
		DateTimeHelper.setClock(Clock.fixed(Instant.now(), ZoneOffset.UTC));
	}

	/**
	 * Resets the test clock so subsequent tests start with a fresh wall-clock
	 * baseline.
	 */
	@AfterEach
	public void cleanClockAfterTest() {
		TestHelper.cleanClock();
	}

	/**
	 * Rate limited method 1 (limit=100, period=1s).
	 */
	protected abstract void rateLimit1() throws Exception;

	/**
	 * Rate limited method 2 (limit=100/1s + limit=200/3s).
	 */
	protected abstract void rateLimit2() throws Exception;

	/**
	 * Rate limited method with key 1 (limit=100, period=1s).
	 *
	 * @param key Rate limit key.
	 */
	protected abstract void rateLimitWithKey1(String key) throws Exception;

	/**
	 * Rate limited method with key 2 (limit=100/1s + limit=200/3s).
	 *
	 * @param key Rate limit key.
	 * @param arg Extra argument.
	 */
	protected abstract void rateLimitWithKey2(String key, String arg) throws Exception;

	/**
	 * Rate limited method with key 3 (limit=100, period=1s, blockUntilWindowEnd).
	 *
	 * @param key Rate limit key.
	 */
	protected abstract void rateLimitWithKey3(String key) throws Exception;

	/**
	 * Tests the rate limit.
	 *
	 * @throws Exception If the test fails.
	 */
	@Test
	public void testRateLimit() throws Exception {
		// Runs 100 calls for the limited methods.
		for (Integer count = 1; count <= 100; count++) {
			this.rateLimit1();
			this.rateLimit2();
			AbstractRateLimitTest.LOGGER.debug(count.toString());
		}

		// The next call should pass the limits.
		Assertions.assertThrows(Exception.class, () -> this.rateLimit1());
		Assertions.assertThrows(Exception.class, () -> this.rateLimit2());

		// Waits the period and try again.
		TestHelper.moveClockBy(Duration.ofMillis(1100));
		for (Integer count = 1; count <= 100; count++) {
			this.rateLimit1();
			this.rateLimit2();
		}

		// The next call should pass the limits.
		Assertions.assertThrows(Exception.class, () -> this.rateLimit1());

		// Waits the period and try again.
		TestHelper.moveClockBy(Duration.ofMillis(1100));
		for (Integer count = 1; count <= 100; count++) {
			this.rateLimit1();
			Assertions.assertThrows(Exception.class, () -> this.rateLimit2());
		}

		// Waits for the full backoff to elapse before retrying. The 200/3s limit
		// was breached in the previous step, and the backoff is anchored to that
		// breach (the burst), so the caller stays blocked for the whole 3s backoff
		// — not just until the sliding window's start boundary.
		TestHelper.moveClockBy(Duration.ofMillis(3100));
		for (Integer count = 1; count <= 100; count++) {
			this.rateLimit1();
			this.rateLimit2();
		}

	}

	/**
	 * Tests the rate limit with key.
	 *
	 * @throws Exception If the test fails.
	 */
	@Test
	public void testRateLimitWithKey() throws Exception {
		final Random random = new Random();
		final List<String> keys = List.of("key1", "key2");

		// Runs 100 calls for the limited methods.
		for (final String key : keys) {
			for (Integer count = 1; count <= 100; count++) {
				this.rateLimitWithKey1(key);
				this.rateLimitWithKey2(key, Objects.toString(random.nextInt()));
				AbstractRateLimitTest.LOGGER.debug(count.toString());
			}
		}

		// The next call should pass the limits.
		for (final String key : keys) {
			Assertions.assertThrows(Exception.class, () -> this.rateLimitWithKey1(key));
			Assertions.assertThrows(Exception.class, () -> this.rateLimitWithKey2(key, Objects.toString(random.nextInt())));
		}

		// Waits the period and try again.
		TestHelper.moveClockBy(Duration.ofMillis(1100));
		for (final String key : keys) {
			for (Integer count = 1; count <= 100; count++) {
				this.rateLimitWithKey1(key);
				this.rateLimitWithKey2(key, Objects.toString(random.nextInt()));
			}
		}

		// The next call should pass the limits.
		for (final String key : keys) {
			Assertions.assertThrows(Exception.class, () -> this.rateLimitWithKey1(key));
		}

		// Waits the period and try again.
		TestHelper.moveClockBy(Duration.ofMillis(1100));
		for (final String key : keys) {
			for (Integer count = 1; count <= 100; count++) {
				this.rateLimitWithKey1(key);
				Assertions.assertThrows(Exception.class, () -> this.rateLimitWithKey2(key, Objects.toString(random.nextInt())));
			}
		}

		// Waits for the full backoff to elapse before retrying. The 200/3s limit
		// was breached in the previous step, and the backoff is anchored to that
		// breach (the burst), so the caller stays blocked for the whole 3s backoff
		// — not just until the sliding window's start boundary.
		TestHelper.moveClockBy(Duration.ofMillis(3100));
		for (final String key : keys) {
			for (Integer count = 1; count <= 100; count++) {
				this.rateLimitWithKey1(key);
				this.rateLimitWithKey2(key, Objects.toString(random.nextInt()));
			}
		}

	}

	/**
	 * Tests, through the rate limited method (and, for the JPA limiter, the
	 * buffered flush to the stored state), that with blockUntilWindowEnd the
	 * block ends with the window that reached the limit, not a period after the
	 * breach.
	 *
	 * @throws Exception If the test fails.
	 */
	@Test
	public void testRateLimitBlockEndsWithTheWindow() throws Exception {
		// Starts at a bucket boundary, so the window start is exactly the base, and
		// uses its own key, so no other test's state counts.
		final long base = ((DateTimeHelper.getClock().millis() / 1000) + 1) * 1000;
		DateTimeHelper.setClock(Clock.fixed(Instant.ofEpochMilli(base), ZoneOffset.UTC));
		final String key = "window-" + base;

		// Opens the window, then reaches the limit (100/1s) 800ms later.
		this.rateLimitWithKey3(key);
		TestHelper.moveClockBy(Duration.ofMillis(800));
		for (Integer count = 2; count <= 100; count++) {
			this.rateLimitWithKey3(key);
		}
		Assertions.assertThrows(IntegrationException.class, () -> this.rateLimitWithKey3(key));

		// Still blocked just before the window ends (base + 1s).
		TestHelper.moveClockBy(Duration.ofMillis(199));
		Assertions.assertThrows(IntegrationException.class, () -> this.rateLimitWithKey3(key));

		// Released right after the window ends, long before a period after the
		// breach (base + 1.8s).
		TestHelper.moveClockBy(Duration.ofMillis(2));
		this.rateLimitWithKey3(key);
	}

}
