package org.coldis.library.service.limit.rate;

import static java.lang.annotation.RetentionPolicy.RUNTIME;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.Target;

/**
 * Rate limit.
 */
@Documented
@Retention(RUNTIME)
@Target({ ElementType.TYPE, ElementType.METHOD, ElementType.PARAMETER })
public @interface RateLimit {

	/**
	 * Name for the limit.
	 */
	String name() default "";

	/**
	 * Period (in seconds) for the limit.
	 */
	String period() default "60";

	/**
	 * Backoff period is the period by default.
	 */
	String backoffPeriod() default "-1";

	/**
	 * Whether to reset (clear) the counter when the limit is reached and the
	 * backoff starts. When true (default), the window is cleared on block so the
	 * caller is released cleanly once the backoff elapses. When false, the
	 * counter keeps draining naturally through the sliding window, so with a
	 * backoff shorter than the period the caller may be re-blocked until the
	 * window empties.
	 */
	boolean resetOnBlock() default true;

	/**
	 * Whether a block ends with the window that reached the limit instead of a
	 * full backoff after the moment the limit was reached. When true, a backoff
	 * at least as long as the period (the default backoff) counts from the start
	 * of that window (its oldest execution), so a breach late in the window does
	 * not push the window forward; a shorter backoff still counts from the
	 * breach. With resetOnBlock, up to about twice the limit may pass within one
	 * period, so keep it off for limits that guard against abuse (logins, codes
	 * sent). Off by default.
	 */
	boolean blockUntilWindowEnd() default false;

	/**
	 * Limit for the period.
	 */
	String limit();

	/**
	 * Rate limiter bean name.
	 */
	String limiter() default "localRateLimiter";

	/**
	 * Number of local executions before flushing to the central store.
	 */
	String bufferSize() default "5000";

	/**
	 * Maximum duration (in seconds) between flushes to the central store.
	 */
	String bufferDuration() default "60";

	/**
	 * Bucket duration (in seconds) for the sliding window counter. Requests
	 * within each bucket are counted together. Smaller buckets give more
	 * accurate counting but use more memory. Auto-clamped to the period if
	 * larger.
	 */
	String bucket() default RateLimitConfig.DEFAULT_BUCKET_SECONDS;

	/**
	 * If the exception type should be changed.
	 */
	Class<? extends Exception> errorType() default RateLimitException.class;

	/**
	 * Error messages to be used randomly.
	 */
	String[] randomErrorMessages() default {};

}
