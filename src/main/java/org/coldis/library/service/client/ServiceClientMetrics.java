package org.coldis.library.service.client;

import java.util.function.DoubleSupplier;

/**
 * Metrics of the service client failover and balancing, per
 * {@link ServiceClientTarget}. Every method does nothing by default
 * ({@link #NONE}); {@link MicrometerServiceClientMetrics} records them when a
 * meter registry is available.
 */
public interface ServiceClientMetrics {

	/**
	 * Metrics that record nothing.
	 */
	ServiceClientMetrics NONE = new ServiceClientMetrics() {};

	/**
	 * Records an attempt.
	 *
	 * @param target  Target.
	 * @param outcome Outcome ({@code success}, or the kind of failure:
	 *                    {@code not-connected}, {@code status},
	 *                    {@code read-timeout}, {@code dropped} or
	 *                    {@code other}).
	 */
	default void recordAttempt(
			final String target,
			final String outcome) {
		// Records nothing.
	}

	/**
	 * Records the retry of a failed attempt on another endpoint.
	 *
	 * @param target Target.
	 * @param reason Kind of the failure retried ({@code not-connected},
	 *                   {@code status}, {@code read-timeout} or
	 *                   {@code dropped}).
	 */
	default void recordRetry(
			final String target,
			final String reason) {
		// Records nothing.
	}

	/**
	 * Records an operation that failed and was not retried on another endpoint
	 * because its time budget was spent.
	 *
	 * @param target Target.
	 * @param reason Kind of the last failure ({@code not-connected},
	 *                   {@code status}, {@code read-timeout} or
	 *                   {@code dropped}).
	 */
	default void recordAttemptsStoppedByTimeLimit(
			final String target,
			final String reason) {
		// Records nothing.
	}

	/**
	 * Records a call stopped because the deadline of the request it was made for
	 * was spent (see {@link ServiceClientRequestDeadline}).
	 *
	 * @param target Target.
	 * @param stage  When it was stopped: {@code call} (before its first attempt,
	 *                   so with no request) or {@code retry} (after a failed
	 *                   attempt, instead of trying another endpoint).
	 */
	default void recordDeadlineExpired(
			final String target,
			final String stage) {
		// Records nothing.
	}

	/**
	 * Records a call that went to its target's last good endpoint list (its list
	 * was empty).
	 *
	 * @param target Target.
	 */
	default void recordCallOnLastEndpoints(
			final String target) {
		// Records nothing.
	}

	/**
	 * Records an endpoint put in its cooldown.
	 *
	 * @param target Target.
	 */
	default void recordCooldown(
			final String target) {
		// Records nothing.
	}

	/**
	 * Records an endpoint put in its cooldown, with the reason (by default, as
	 * {@link #recordCooldown(String)}).
	 *
	 * @param target Target.
	 * @param reason Why the cooldown started ({@code connect-timeout},
	 *                   {@code not-connected} or {@code status}; see
	 *                   {@link ServiceClientEndpointBalancer.CooldownReason}).
	 */
	default void recordCooldown(
			final String target,
			final String reason) {
		this.recordCooldown(target);
	}

	/**
	 * Records a request sent as the probe of an endpoint whose cooldown ended (the
	 * single request it gets until it answers).
	 *
	 * @param target Target.
	 */
	default void recordCooldownProbe(
			final String target) {
		// Records nothing.
	}

	/**
	 * Records an operation limited to a single attempt because every endpoint of
	 * its list was cooling down after a connect timeout.
	 *
	 * @param target Target.
	 */
	default void recordSingleAttemptAfterConnectTimeouts(
			final String target) {
		// Records nothing.
	}

	/**
	 * Records an attempt refused at once because too many requests already waited
	 * for a pooled connection to its endpoint.
	 *
	 * @param target Target.
	 */
	default void recordPendingLeaseRefused(
			final String target) {
		// Records nothing.
	}

	/**
	 * Records a request started (in flight until {@link #recordRequestEnded}).
	 *
	 * @param target Target.
	 */
	default void recordRequestStarted(
			final String target) {
		// Records nothing.
	}

	/**
	 * Records a request ended.
	 *
	 * @param target Target.
	 */
	default void recordRequestEnded(
			final String target) {
		// Records nothing.
	}

	/**
	 * Registers the meters of the concurrency limit of a target (read at scrape
	 * time from the limit; the limiter never reads them). Called once per target,
	 * when its limit is created.
	 *
	 * @param limit View of the limit of the target.
	 */
	default void registerConcurrencyLimit(
			final ServiceClientConcurrencyLimitView limit) {
		// Records nothing.
	}

	/**
	 * Records a throttle answer (a status of the {@link ServiceClientRetryAfterGate})
	 * received from a target.
	 *
	 * @param target Target (or host, see {@link ServiceClientRetryAfterGate}).
	 * @param status Response status.
	 * @param bucket Bucket of its {@code Retry-After} ({@code none},
	 *                   {@code invalid}, {@code 0-10s}, {@code 10s-1m},
	 *                   {@code 1m-5m}, {@code 5m-1h} or {@code 1h+}).
	 */
	default void recordRetryAfterReceived(
			final String target,
			final int status,
			final String bucket) {
		// Records nothing.
	}

	/**
	 * Records a call the {@link ServiceClientRetryAfterGate} short-circuited (no
	 * request sent), or would have in observe mode (the request was sent).
	 *
	 * @param target Target (or host).
	 * @param mode   Mode of the gate for the target ({@code enforce}: not sent;
	 *                   {@code observe}: sent).
	 */
	default void recordRetryAfterShortCircuited(
			final String target,
			final String mode) {
		// Records nothing.
	}

	/**
	 * Records the probe of a target whose {@code Retry-After} hold ended (the one
	 * request let through until it answers).
	 *
	 * @param target Target (or host).
	 */
	default void recordRetryAfterProbe(
			final String target) {
		// Records nothing.
	}

	/**
	 * Registers the gauge of the time a target is still held by the
	 * {@link ServiceClientRetryAfterGate} (read at scrape time). Called once per
	 * target, when its gate is created.
	 *
	 * @param target           Target (or host).
	 * @param throttledSeconds Time the target is still held (seconds; zero when
	 *                             not held).
	 */
	default void registerRetryAfterGate(
			final String target,
			final DoubleSupplier throttledSeconds) {
		// Records nothing.
	}

}
