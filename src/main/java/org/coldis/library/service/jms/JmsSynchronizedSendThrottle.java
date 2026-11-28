package org.coldis.library.service.jms;

import java.time.Duration;

/**
 * Send throttle synchronized across the instances that share a database, for
 * the messages that ask for it ({@link JmsMessage#getThrottleSynchronized()}).
 * Implemented where the synchronized store lives (the service library);
 * {@link ArtemisJmsTemplateHelper} uses it when a bean exists and throttles
 * locally otherwise.
 */
public interface JmsSynchronizedSendThrottle {

	/**
	 * A send acquired from the throttle, which {@link #release()} gives back when
	 * the send did not happen.
	 */
	interface Reservation {

		/**
		 * Gives the send back, so the key may be sent again within the interval.
		 * Releases only this reservation's own send, at most once: it does nothing
		 * when the key was acquired again since, or was already released. Callers
		 * may call it more than once (a failed transactional send releases on the
		 * failure and again on the rollback).
		 */
		void release();

	}

	/**
	 * Acquires a send of the key, unless the key was sent within the interval (by
	 * any instance, as far as this instance knows).
	 *
	 * @param  key      Throttle key (destination and the message's throttle key).
	 * @param  interval Throttle interval.
	 * @return          The reservation, or null when the key is throttled.
	 */
	Reservation tryAcquire(
			String key,
			Duration interval);

}
