package org.coldis.library.service.client;

import java.io.IOException;
import java.util.function.Supplier;

import org.apache.hc.client5.http.impl.DefaultHttpRequestRetryStrategy;
import org.apache.hc.core5.http.HttpRequest;
import org.apache.hc.core5.http.HttpResponse;
import org.apache.hc.core5.http.protocol.HttpContext;

/**
 * HTTP client retry strategy of the service client: the HTTP client's default
 * strategy for I/O failures (one re-send, after one second, for idempotent
 * methods), unless a failover attempt runs on the current thread (the failover
 * executor already retries on another endpoint, so attempts are not doubled),
 * and no re-send of a response at all.
 * <p>
 * The HTTP client's default re-sends a 429 or a 503 after the server's
 * {@code Retry-After}, with no upper bound, sleeping on the caller's thread: a
 * third party that answered a 429 with a {@code Retry-After} of a day parked
 * every calling thread (with whatever it held, database connections included)
 * for that long, below the failover executor and the concurrency limit, which
 * never saw the answer. A 503 re-send may also repeat work the server already
 * did (it is sent for any method, POST included). So a throttle answer goes
 * back to the caller at once, with its {@code Retry-After}; the
 * {@link ServiceClientRetryAfterGate} then keeps further calls from reaching a
 * target that asked to wait, without waiting either.
 * <p>
 * The library HTTP client uses it; a service with an HTTP client of its own
 * installs it with
 * {@link ServiceClientAutoConfiguration#customize(org.apache.hc.client5.http.impl.classic.HttpClientBuilder, ServiceClientRetryAfterGate)},
 * or each failover attempt may be retried by the HTTP client as well (and a
 * throttle answer slept on).
 */
public class ServiceClientRetryStrategy extends DefaultHttpRequestRetryStrategy {

	/**
	 * If retries are suspended on the current thread.
	 */
	private static final ThreadLocal<Boolean> ARE_RETRIES_SUSPENDED = ThreadLocal.withInitial(() -> Boolean.FALSE);

	/**
	 * Default constructor (the HTTP client's default strategy for I/O failures:
	 * one retry, after one second; no response re-sent).
	 */
	public ServiceClientRetryStrategy() {
		super();
	}

	/**
	 * Runs an action with the HTTP client retries suspended on the current thread.
	 *
	 * @param  <ResultType> Action result type.
	 * @param  action       Action.
	 * @return              The action result.
	 */
	public static <ResultType> ResultType runWithoutRetries(
			final Supplier<ResultType> action) {
		final Boolean wasSuspended = ServiceClientRetryStrategy.ARE_RETRIES_SUSPENDED.get();
		ServiceClientRetryStrategy.ARE_RETRIES_SUSPENDED.set(Boolean.TRUE);
		try {
			return action.get();
		}
		finally {
			// Leaves no entry on the thread unless an outer call suspended retries.
			if (wasSuspended) {
				ServiceClientRetryStrategy.ARE_RETRIES_SUSPENDED.set(Boolean.TRUE);
			}
			else {
				ServiceClientRetryStrategy.ARE_RETRIES_SUSPENDED.remove();
			}
		}
	}

	/**
	 * @see DefaultHttpRequestRetryStrategy#retryRequest(HttpRequest, IOException,
	 *      int, HttpContext)
	 */
	@Override
	public boolean retryRequest(
			final HttpRequest request,
			final IOException exception,
			final int execCount,
			final HttpContext context) {
		return !ServiceClientRetryStrategy.ARE_RETRIES_SUSPENDED.get() && super.retryRequest(request, exception, execCount, context);
	}

	/**
	 * Never re-sends a response (the HTTP client's default re-sends a 429 and a
	 * 503 after their {@code Retry-After}, however long, on the caller's thread):
	 * see the class description.
	 *
	 * @see DefaultHttpRequestRetryStrategy#retryRequest(HttpResponse, int,
	 *      HttpContext)
	 */
	@Override
	public boolean retryRequest(
			final HttpResponse response,
			final int execCount,
			final HttpContext context) {
		return false;
	}

}
