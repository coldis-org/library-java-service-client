package org.coldis.library.service.client;

import java.net.URI;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Supplier;

import org.apache.commons.lang3.StringUtils;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Target of the service client calls the current thread makes: the name of the
 * generated client making them ({@code @ServiceClient(name)}, or the origin
 * class name with {@code Client} appended), or {@link #NONE} outside a generated
 * client's call (full-URL calls, third-party clients). Metrics are tagged with
 * it, so they can be grouped by downstream service with a bounded number of
 * values. Any other request the thread makes during the call (by an interceptor
 * or a message converter, for instance) gets the same target. A full-URL call
 * made outside any target gets its host as target (see
 * {@link #getUrlTarget(String)}), for the first {@value #MAX_HOST_TARGETS}
 * hosts only, so the number of values stays bounded.
 */
public final class ServiceClientTarget {

	/**
	 * Target outside a generated client's call.
	 */
	public static final String NONE = "none";

	/**
	 * Most hosts that become targets of full-URL calls (the hosts after them get
	 * {@link #NONE}). Approximate: concurrent first calls may pass it by a few.
	 */
	public static final int MAX_HOST_TARGETS = 64;

	/**
	 * Logger.
	 */
	private static final Logger LOGGER = LoggerFactory.getLogger(ServiceClientTarget.class);

	/**
	 * Hosts that became targets of full-URL calls.
	 */
	private static final Set<String> HOST_TARGETS = ConcurrentHashMap.newKeySet();

	/**
	 * If the hosts beyond the maximum were warned about.
	 */
	private static final AtomicBoolean IS_MAX_HOST_TARGETS_WARNED = new AtomicBoolean();

	/**
	 * If a full URL not parsed for its target was warned about.
	 */
	private static final AtomicBoolean IS_URL_NOT_PARSED_WARNED = new AtomicBoolean();

	/**
	 * Target of the current thread ({@code null} for none).
	 */
	private static final ThreadLocal<String> CURRENT_TARGET = new ThreadLocal<>();

	/**
	 * No instances.
	 */
	private ServiceClientTarget() {
		super();
	}

	/**
	 * Gets the target of the current thread.
	 *
	 * @return The target of the current thread ({@link #NONE} outside a generated
	 *         client's call).
	 */
	public static String getCurrent() {
		final String currentTarget = ServiceClientTarget.CURRENT_TARGET.get();
		return (currentTarget == null ? ServiceClientTarget.NONE : currentTarget);
	}

	/**
	 * Gets the target name of a host: the host name in lower case, with its port
	 * when it is not the scheme's default (so {@code https://api.example.com} and
	 * {@code https://api.example.com:443} are the same target).
	 *
	 * @param  scheme Scheme ({@code http} or {@code https}; another keeps any
	 *                    port).
	 * @param  host   Host name.
	 * @param  port   Port (negative for the scheme's default).
	 * @return        The target name of the host.
	 */
	public static String getHostTarget(
			final String scheme,
			final String host,
			final int port) {
		final String actualScheme = StringUtils.lowerCase(scheme, Locale.ROOT);
		final boolean isDefaultPort = (port < 0) || (("http".equals(actualScheme) && (port == 80)) || ("https".equals(actualScheme) && (port == 443)));
		return StringUtils.lowerCase(host, Locale.ROOT) + (isDefaultPort ? "" : ":" + port);
	}

	/**
	 * Gets the target of a host called outside any target (see
	 * {@link #getHostTarget(String, String, int)}), for the first
	 * {@value #MAX_HOST_TARGETS} hosts: the hosts after them get {@link #NONE}
	 * (warned once), so a caller of many hosts cannot grow the metrics, limits
	 * and gates without bound.
	 *
	 * @param  scheme Scheme.
	 * @param  host   Host name.
	 * @param  port   Port (negative for the scheme's default).
	 * @return        The target of the host, or {@link #NONE} beyond the cap.
	 */
	public static String getRegisteredHostTarget(
			final String scheme,
			final String host,
			final int port) {
		String target = ServiceClientTarget.NONE;
		final String hostTarget = ServiceClientTarget.getHostTarget(scheme, host, port);
		final boolean isKnown = ServiceClientTarget.HOST_TARGETS.contains(hostTarget);
		if (isKnown || (ServiceClientTarget.HOST_TARGETS.size() < ServiceClientTarget.MAX_HOST_TARGETS)) {
			ServiceClientTarget.HOST_TARGETS.add(hostTarget);
			target = hostTarget;
		}
		else if (ServiceClientTarget.IS_MAX_HOST_TARGETS_WARNED.compareAndSet(false, true)) {
			ServiceClientTarget.LOGGER.warn("More than {} hosts called by full URL: {} and the hosts after it get no target of their own.",
					ServiceClientTarget.MAX_HOST_TARGETS, hostTarget);
		}
		return target;
	}

	/**
	 * Gets the target of a full-URL call made outside any target: its host (see
	 * {@link #getRegisteredHostTarget(String, String, int)}), or {@link #NONE}
	 * for a URL whose host is not plain (a URI template, for instance) or that
	 * does not parse.
	 *
	 * @param  url URL.
	 * @return     The target of the call.
	 */
	public static String getUrlTarget(
			final String url) {
		String target = ServiceClientTarget.NONE;
		try {
			final URI uri = URI.create(StringUtils.substringBefore(StringUtils.substringBefore(Objects.toString(url, ""), "?"), "{"));
			if ((uri.getScheme() != null) && (uri.getHost() != null)) {
				target = ServiceClientTarget.getRegisteredHostTarget(uri.getScheme(), uri.getHost(), uri.getPort());
			}
		}
		catch (final IllegalArgumentException exception) {
			// Deliberate: a URL the parser rejects (the REST template may still encode
			// and send it) shares the NONE target, as the hosts beyond the cap do.
			// The URL and the parser's message (which repeats it) are never logged above
			// debug: they may carry user information or personal data in the path.
			if (ServiceClientTarget.IS_URL_NOT_PARSED_WARNED.compareAndSet(false, true)) {
				ServiceClientTarget.LOGGER.warn("A full URL was not parsed for its target: it and the URLs like it get no target of their own.");
			}
			ServiceClientTarget.LOGGER.debug("Full URL not parsed for its target.", exception);
		}
		return target;
	}

	/**
	 * Forgets the hosts registered as targets (for tests, which call many hosts
	 * over a run).
	 */
	public static void clear() {
		ServiceClientTarget.HOST_TARGETS.clear();
		ServiceClientTarget.IS_MAX_HOST_TARGETS_WARNED.set(false);
		ServiceClientTarget.IS_URL_NOT_PARSED_WARNED.set(false);
	}

	/**
	 * Runs an action with a target for the calls the current thread makes while it
	 * runs.
	 *
	 * @param  <ResultType> Action result type.
	 * @param  target       Target ({@code null} or blank for {@link #NONE}).
	 * @param  action       Action.
	 * @return              The action result.
	 */
	public static <ResultType> ResultType runFor(
			final String target,
			final Supplier<ResultType> action) {
		final String previousTarget = ServiceClientTarget.CURRENT_TARGET.get();
		ServiceClientTarget.CURRENT_TARGET.set(StringUtils.isBlank(target) ? null : target);
		try {
			return action.get();
		}
		finally {
			if (previousTarget == null) {
				ServiceClientTarget.CURRENT_TARGET.remove();
			}
			else {
				ServiceClientTarget.CURRENT_TARGET.set(previousTarget);
			}
		}
	}

}
