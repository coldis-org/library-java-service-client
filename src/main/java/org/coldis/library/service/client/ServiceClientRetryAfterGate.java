package org.coldis.library.service.client;

import java.io.IOException;
import java.time.Duration;
import java.time.Instant;
import java.util.Arrays;
import java.util.Collection;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.LongSupplier;
import java.util.stream.Collectors;

import org.apache.commons.lang3.StringUtils;
import org.apache.commons.lang3.math.NumberUtils;
import org.apache.hc.client5.http.classic.ExecChain;
import org.apache.hc.client5.http.classic.ExecChainHandler;
import org.apache.hc.client5.http.utils.DateUtils;
import org.apache.hc.core5.http.ClassicHttpRequest;
import org.apache.hc.core5.http.ClassicHttpResponse;
import org.apache.hc.core5.http.ContentType;
import org.apache.hc.core5.http.Header;
import org.apache.hc.core5.http.HttpException;
import org.apache.hc.core5.http.HttpHeaders;
import org.apache.hc.core5.http.HttpHost;
import org.apache.hc.core5.http.HttpStatus;
import org.apache.hc.core5.http.io.entity.StringEntity;
import org.apache.hc.core5.http.message.BasicClassicHttpResponse;
import org.coldis.library.helper.DateTimeHelper;
import org.coldis.library.model.SimpleMessage;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.env.ConfigurableEnvironment;
import org.springframework.core.env.EnumerablePropertySource;
import org.springframework.core.env.Environment;
import org.springframework.core.env.PropertyResolver;
import org.springframework.web.client.RestClientResponseException;

/**
 * Keeps calls from reaching a target that asked to wait, without waiting: an
 * HTTP client chain handler (installed by
 * {@link ServiceClientAutoConfiguration#customize(org.apache.hc.client5.http.impl.classic.HttpClientBuilder, ServiceClientRetryAfterGate)}),
 * so the generated clients, the full-URL calls and any template over the
 * library HTTP client all go through it. Nothing ever sleeps on a
 * {@code Retry-After}: a throttled call fails at once, and its caller decides
 * when to try again.
 * <p>
 * Each gate is keyed by the call's {@link ServiceClientTarget}, or by the host
 * of the request (see {@link ServiceClientTarget#getHostTarget(String, String, int)})
 * outside any target; at most {@value #MAX_GATES} gates (the keys after them
 * are not gated, warned once). A gate is:
 * <ul>
 * <li>Open: requests go through.</li>
 * <li>Throttled until a time: armed by a throttle answer (a status of the
 * settings, 429 and 503 by default) whose {@code Retry-After} (seconds, or an
 * HTTP date) is at least the minimum hold, for that time capped by the maximum
 * hold. A throttle answer with a shorter {@code Retry-After}, or none, arms
 * nothing (the call fails at once anyway: no response is re-sent, see
 * {@link ServiceClientRetryStrategy}).</li>
 * <li>Probing, once the hold ends: one request at a time goes through (the
 * probe; a probe out for longer than the maximum hold no longer holds the gate).
 * Any answer of the probe that does not arm the gate again opens it; an I/O
 * failure lets the next request probe.</li>
 * </ul>
 * While a gate is throttled (or probing), a call in {@link Mode#ENFORCE} gets a
 * 429 made here, with no request sent: its {@code Retry-After} is what is left
 * of the hold (at least one second; the minimum hold while another request
 * probes), it carries the {@value #SHORT_CIRCUITED_HEADER} header, and its body
 * the message {@value #SHORT_CIRCUITED_CODE} (the header is removed from every
 * real answer, so only the gate's own answers carry it). Through {@link GenericRestServiceClient}
 * it becomes a business exception with that retry in, as a real 429 would. In
 * {@link Mode#OBSERVE} (the default) the gate keeps the same state and counts
 * the calls it would have short-circuited, but never stops one. In
 * {@link Mode#OFF} it does nothing.
 * <p>
 * A gate holds every call to its target, whatever the request was about: a
 * target that answers a limit on a single key (a user, a phone) with a 429 or
 * 503 and a {@code Retry-After}, as the coldis services do for business
 * exceptions with a retry in, would hold all its callers for one key's limit.
 * Enforce a target only after its metrics show that its throttle answers are
 * about the whole service (third-party rate limits, typically).
 * <p>
 * Metrics (see {@link ServiceClientMetrics}): the throttle answers received (by
 * status and {@code Retry-After} bucket), the calls short-circuited (or that
 * would have been), the probes, and the time each target is still held.
 */
public class ServiceClientRetryAfterGate implements ExecChainHandler {

	/**
	 * Logger.
	 */
	private static final Logger LOGGER = LoggerFactory.getLogger(ServiceClientRetryAfterGate.class);

	/**
	 * Prefix of the properties.
	 */
	public static final String PROPERTY_PREFIX = "org.coldis.library.service-client.retry-after.";

	/**
	 * Name of the gate in the HTTP client chain.
	 */
	public static final String HANDLER_NAME = "service-client-retry-after-gate";

	/**
	 * Header that marks a response made by the gate (no request was sent).
	 */
	public static final String SHORT_CIRCUITED_HEADER = "X-Service-Client-Retry-After-Gate";

	/**
	 * Value of the header that marks a response made by the gate.
	 */
	public static final String SHORT_CIRCUITED_HEADER_VALUE = "short-circuited";

	/**
	 * Message code of a call short-circuited by the gate.
	 */
	public static final String SHORT_CIRCUITED_CODE = "service.client.retry.after.gate";

	/**
	 * Most gates (keys after them are not gated). Approximate: concurrent first
	 * calls may pass it by a few.
	 */
	public static final int MAX_GATES = 256;

	/**
	 * Bucket of a throttle answer with no {@code Retry-After}.
	 */
	public static final String NO_RETRY_AFTER_BUCKET = "none";

	/**
	 * Bucket of a throttle answer whose {@code Retry-After} is not understood.
	 */
	public static final String INVALID_RETRY_AFTER_BUCKET = "invalid";

	/**
	 * Upper bounds of the {@code Retry-After} buckets, with their names (the last
	 * bucket, {@code 1h+}, has none).
	 */
	private static final List<Map.Entry<Duration, String>> RETRY_AFTER_BUCKETS = List.of(Map.entry(Duration.ofSeconds(10), "0-10s"),
			Map.entry(Duration.ofMinutes(1), "10s-1m"), Map.entry(Duration.ofMinutes(5), "1m-5m"), Map.entry(Duration.ofHours(1), "5m-1h"));

	/**
	 * Bucket of the longest {@code Retry-After}.
	 */
	private static final String LONGEST_RETRY_AFTER_BUCKET = "1h+";

	/**
	 * Mode of the gate of a target.
	 */
	public enum Mode {

		/**
		 * Nothing is tracked.
		 */
		OFF,

		/**
		 * Tracked, never stops a call (the calls it would have stopped are
		 * counted).
		 */
		OBSERVE,

		/**
		 * Tracked, and the calls to a throttled target fail at once, with no
		 * request.
		 */
		ENFORCE;

		/**
		 * Gets a mode from its property value ({@code off}, {@code observe} or
		 * {@code enforce}, in any case).
		 *
		 * @param  value Property value.
		 * @return       The mode.
		 */
		public static Mode fromPropertyValue(
				final String value) {
			return Mode.valueOf(StringUtils.trimToEmpty(value).toUpperCase(Locale.ROOT));
		}

		/**
		 * Gets the property (and metrics tag) value of the mode.
		 *
		 * @return The property value of the mode.
		 */
		public String getPropertyValue() {
			return this.name().toLowerCase(Locale.ROOT);
		}

	}

	/**
	 * Settings of the gate (the defaults of every target).
	 *
	 * @param mode     Mode.
	 * @param statuses Throttle statuses (the answers that may arm the gate).
	 * @param minHold  Shortest {@code Retry-After} that arms the gate.
	 * @param maxHold  Longest hold (a longer {@code Retry-After} is capped to it).
	 */
	public record Settings(
			Mode mode,
			Collection<Integer> statuses,
			Duration minHold,
			Duration maxHold) {

		/**
		 * Shipped defaults: observe, statuses 429 and 503, minimum hold 2 s,
		 * maximum hold 5 min.
		 */
		public static final Settings DEFAULTS = new Settings(Mode.OBSERVE, List.of(HttpStatus.SC_TOO_MANY_REQUESTS, HttpStatus.SC_SERVICE_UNAVAILABLE),
				Duration.ofSeconds(2), Duration.ofMinutes(5));

		/**
		 * Gets the same settings with another mode.
		 *
		 * @param  newMode Mode.
		 * @return         The settings with the mode.
		 */
		public Settings withMode(
				final Mode newMode) {
			return new Settings(newMode, this.statuses, this.minHold, this.maxHold);
		}

	}

	/**
	 * State of a gate.
	 */
	private enum State {

		/**
		 * Requests go through.
		 */
		OPEN,

		/**
		 * Requests are held until a time.
		 */
		THROTTLED,

		/**
		 * One request (the probe) goes through.
		 */
		PROBING

	}

	/**
	 * State of a gate at a time (immutable: changed by compare-and-set).
	 *
	 * @param state      State.
	 * @param deadlineOrStartNanos Throttled: when the hold ends
	 *                                 ({@link System#nanoTime()}); probing: when
	 *                                 the probe started; open: unused.
	 */
	private record GateState(
			State state,
			long deadlineOrStartNanos) {

		/**
		 * Open state.
		 */
		private static final GateState OPEN = new GateState(State.OPEN, 0);

	}

	/**
	 * Decision on a request.
	 */
	private enum Admission {

		/**
		 * The request goes through.
		 */
		PASS,

		/**
		 * The request goes through as the probe.
		 */
		PROBE,

		/**
		 * The request is short-circuited (in observe mode, it goes through and is
		 * counted).
		 */
		SHORT_CIRCUIT

	}

	/**
	 * Decision on a request, with the state it set as the probe.
	 *
	 * @param admission  Decision.
	 * @param probeState State set as the probe ({@code null} unless the request
	 *                       is the probe).
	 */
	private record Decision(
			Admission admission,
			GateState probeState) {}

	/**
	 * Gate of a target.
	 */
	private static final class Gate {

		/**
		 * Target (or host).
		 */
		private final String target;

		/**
		 * Mode.
		 */
		private final Mode mode;

		/**
		 * State.
		 */
		private final AtomicReference<GateState> state = new AtomicReference<>(GateState.OPEN);

		/**
		 * Constructor.
		 *
		 * @param target Target (or host).
		 * @param mode   Mode.
		 */
		private Gate(final String target, final Mode mode) {
			super();
			this.target = target;
			this.mode = mode;
		}

	}

	/**
	 * Settings (the defaults of every target).
	 */
	private final Settings settings;

	/**
	 * Throttle statuses.
	 */
	private final Set<Integer> statuses;

	/**
	 * Resolver of the per-target modes ({@code null} for none).
	 */
	private final PropertyResolver propertyResolver;

	/**
	 * Metrics.
	 */
	private final ServiceClientMetrics metrics;

	/**
	 * Clock ({@link System#nanoTime()} outside tests).
	 */
	private final LongSupplier nanoClock;

	/**
	 * If nothing is gated for any target: mode off and no resolver of per-target
	 * modes (never with the auto-configured gate, which always has one; its gates
	 * in mode off then let every request through).
	 */
	private final boolean isOffEverywhere;

	/**
	 * Gates per target.
	 */
	private final Map<String, Gate> gates = new ConcurrentHashMap<>();

	/**
	 * If the targets beyond the maximum were warned about.
	 */
	private final AtomicBoolean isMaxGatesWarned = new AtomicBoolean();

	/**
	 * Constructor.
	 *
	 * @param settings         Settings (the defaults of every target).
	 * @param propertyResolver Resolver of the per-target modes
	 *                             ({@code PROPERTY_PREFIX + "mode." + target},
	 *                             read once, when the target's gate is created);
	 *                             {@code null} for none.
	 * @param metrics          Metrics.
	 * @param nanoClock        Clock ({@link System#nanoTime()} outside tests).
	 */
	public ServiceClientRetryAfterGate(
			final Settings settings,
			final PropertyResolver propertyResolver,
			final ServiceClientMetrics metrics,
			final LongSupplier nanoClock) {
		super();
		this.settings = Objects.requireNonNull(settings, "settings");
		this.propertyResolver = propertyResolver;
		this.metrics = Objects.requireNonNull(metrics, "metrics");
		this.nanoClock = Objects.requireNonNull(nanoClock, "nanoClock");
		this.statuses = (settings.statuses() == null ? Set.<Integer>of() : settings.statuses().stream().filter(Objects::nonNull).collect(Collectors.toSet()));
		this.isOffEverywhere = (settings.mode() == Mode.OFF) && (propertyResolver == null);
	}

	/**
	 * Constructor with the system clock.
	 *
	 * @param settings         Settings (the defaults of every target).
	 * @param propertyResolver Resolver of the per-target modes ({@code null} for
	 *                             none).
	 * @param metrics          Metrics.
	 */
	public ServiceClientRetryAfterGate(final Settings settings, final PropertyResolver propertyResolver, final ServiceClientMetrics metrics) {
		this(settings, propertyResolver, metrics, System::nanoTime);
	}

	/**
	 * Gets the settings (the defaults of every target).
	 *
	 * @return The settings.
	 */
	public Settings getSettings() {
		return this.settings;
	}

	/**
	 * Gets if a failure is a call short-circuited by a gate (a response made by the
	 * gate, with no request sent). This is the contract with the callers: the gate
	 * marks its own answers with {@value #SHORT_CIRCUITED_HEADER} and removes the
	 * header from every real answer, so a marker passed on by a proxy or another
	 * service never reads as a call not sent. An HTTP client used with the failover
	 * executor is therefore set up through
	 * {@link ServiceClientAutoConfiguration#customize(org.apache.hc.client5.http.impl.classic.HttpClientBuilder, ServiceClientRetryAfterGate)},
	 * which installs the gate (in mode off too, where it only removes the marker).
	 *
	 * @param  failure Failure.
	 * @return         If the failure is a call short-circuited by a gate.
	 */
	public static boolean isShortCircuited(
			final Throwable failure) {
		return (failure instanceof final RestClientResponseException responseFailure) && (responseFailure.getResponseHeaders() != null)
				&& ServiceClientRetryAfterGate.SHORT_CIRCUITED_HEADER_VALUE
						.equals(responseFailure.getResponseHeaders().getFirst(ServiceClientRetryAfterGate.SHORT_CIRCUITED_HEADER));
	}

	/**
	 * Checks the per-target modes ({@code PROPERTY_PREFIX + "mode." + target})
	 * found by name in an environment, so an invalid one fails at startup rather
	 * than being downgraded at the target's first call (keys the environment
	 * cannot list, such as relaxed environment variable names, are still checked
	 * there).
	 *
	 * @param  environment              Environment ({@code null} or not
	 *                                      configurable for no check).
	 * @throws IllegalArgumentException If a per-target mode is invalid.
	 */
	public static void validateTargetModes(
			final Environment environment) {
		if (environment instanceof final ConfigurableEnvironment configurableEnvironment) {
			final String modePrefix = ServiceClientRetryAfterGate.PROPERTY_PREFIX + "mode.";
			configurableEnvironment.getPropertySources().stream().filter(EnumerablePropertySource.class::isInstance)
					.flatMap(propertySource -> Arrays.stream(((EnumerablePropertySource<?>) propertySource).getPropertyNames()))
					.filter(propertyName -> propertyName.startsWith(modePrefix)).distinct()
					.forEach(propertyName -> Mode.fromPropertyValue(environment.getProperty(propertyName)));
		}
	}

	/**
	 * Gets the mode of a target: its own ({@code mode.<target>}), or the default
	 * (an invalid one is logged and the default kept, at most observe).
	 *
	 * @param  target Target.
	 * @return        The mode of the target.
	 */
	public Mode getMode(
			final String target) {
		final String value = (this.propertyResolver == null ? null
				: this.propertyResolver.getProperty(ServiceClientRetryAfterGate.PROPERTY_PREFIX + "mode." + target));
		Mode mode = this.settings.mode();
		if (StringUtils.isNotBlank(value)) {
			try {
				mode = Mode.fromPropertyValue(value);
			}
			catch (final IllegalArgumentException exception) {
				// Deliberate: an invalid override never refuses calls (the default, at
				// most observe), and a gate is created at a target's first call, after
				// startup, so failing here would fail that call instead.
				mode = (mode == Mode.ENFORCE ? Mode.OBSERVE : mode);
				ServiceClientRetryAfterGate.LOGGER.error("Retry-After gate mode of {} is invalid ({}): {} is used until a restart.", target, value,
						mode.getPropertyValue());
			}
		}
		return mode;
	}

	/**
	 * Gets the time a gate is still held.
	 *
	 * @param  gate     Gate.
	 * @param  nowNanos Now ({@link System#nanoTime()}).
	 * @return          The time the gate is still held (nanoseconds; zero when
	 *                  not throttled).
	 */
	private static long getHeldNanos(
			final Gate gate,
			final long nowNanos) {
		final GateState current = gate.state.get();
		return (current.state() == State.THROTTLED ? Math.max(0, current.deadlineOrStartNanos() - nowNanos) : 0);
	}

	/**
	 * Gets the gate of a target, created on its first request (none beyond
	 * {@link #MAX_GATES}).
	 *
	 * @param  target Target (or host).
	 * @return        The gate of the target ({@code null} for none).
	 */
	private Gate getGate(
			final String target) {
		Gate gate = this.gates.get(target);
		if (gate == null) {
			if (this.gates.size() < ServiceClientRetryAfterGate.MAX_GATES) {
				final Gate newGate = new Gate(target, this.getMode(target));
				final Gate existingGate = this.gates.putIfAbsent(target, newGate);
				gate = (existingGate == null ? newGate : existingGate);
				if ((existingGate == null) && (newGate.mode != Mode.OFF)) {
					try {
						this.metrics.registerRetryAfterGate(target,
								() -> ServiceClientRetryAfterGate.getHeldNanos(newGate, this.nanoClock.getAsLong()) / (double) TimeUnit.SECONDS.toNanos(1));
					}
					catch (final RuntimeException exception) {
						ServiceClientRetryAfterGate.LOGGER.warn("Retry-After gate metrics of {} not registered ({}).", target, exception.getClass().getSimpleName());
					}
				}
			}
			else if (this.isMaxGatesWarned.compareAndSet(false, true)) {
				ServiceClientRetryAfterGate.LOGGER.warn("Retry-After gate: more than {} targets, the others are not gated.", ServiceClientRetryAfterGate.MAX_GATES);
			}
		}
		return gate;
	}

	/**
	 * Gets the gate key of a request: its target, or its host outside any target
	 * (named and capped as full-URL targets are, see
	 * {@link ServiceClientTarget#getOrRegisterHostTarget(String, String, int)}).
	 *
	 * @param  scope Execution scope.
	 * @return       The gate key ({@code null} if there is none: no host, or a host
	 *               beyond the cap, which is not gated rather than held with the
	 *               others).
	 */
	private static String getKey(
			final ExecChain.Scope scope) {
		final String target = ServiceClientTarget.getCurrent();
		final HttpHost host = ((scope == null) || (scope.route == null) ? null : scope.route.getTargetHost());
		final String key = (!ServiceClientTarget.NONE.equals(target) ? target
				: (host == null ? null : ServiceClientTarget.getOrRegisterHostTarget(host.getSchemeName(), host.getHostName(), host.getPort())));
		return (ServiceClientTarget.NONE.equals(key) ? null : key);
	}

	/**
	 * Decides on a request: it goes through while the gate is open; once a hold
	 * ends, the first request becomes the probe; anything else is
	 * short-circuited.
	 *
	 * @param  gate     Gate.
	 * @param  nowNanos Now ({@link System#nanoTime()}).
	 * @return          The decision.
	 */
	private Decision admit(
			final Gate gate,
			final long nowNanos) {
		Decision decision = null;
		while (decision == null) {
			final GateState current = gate.state.get();
			if (current.state() == State.OPEN) {
				decision = new Decision(Admission.PASS, null);
			}
			else if ((current.state() == State.THROTTLED) && ((current.deadlineOrStartNanos() - nowNanos) > 0)) {
				decision = new Decision(Admission.SHORT_CIRCUIT, null);
			}
			// A probe out for longer than the maximum hold no longer holds the gate.
			else if ((current.state() == State.PROBING) && ((nowNanos - current.deadlineOrStartNanos()) < this.settings.maxHold().toNanos())) {
				decision = new Decision(Admission.SHORT_CIRCUIT, null);
			}
			else {
				final GateState probeState = new GateState(State.PROBING, nowNanos);
				decision = (gate.state.compareAndSet(current, probeState) ? new Decision(Admission.PROBE, probeState) : null);
			}
		}
		return decision;
	}

	/**
	 * Parses a {@code Retry-After} header: seconds, or an HTTP date (taken from
	 * now, by {@link DateTimeHelper#getClock()}).
	 *
	 * @param  retryAfterHeader {@code Retry-After} header ({@code null} for none).
	 * @return                  The time to wait (zero for a date in the past), or
	 *                          {@code null} with no header or one not understood.
	 */
	static Duration parseRetryAfter(
			final Header retryAfterHeader) {
		final String value = (retryAfterHeader == null ? null : StringUtils.trimToNull(retryAfterHeader.getValue()));
		Duration retryAfter = null;
		if ((value != null) && NumberUtils.isDigits(value)) {
			try {
				retryAfter = Duration.ofSeconds(Long.parseLong(value));
			}
			catch (final NumberFormatException exception) {
				// Too long for a long: as long as can be.
				retryAfter = Duration.ofSeconds(Long.MAX_VALUE);
			}
		}
		else if (value != null) {
			final Instant retryAt = DateUtils.parseStandardDate(value);
			retryAfter = (retryAt == null ? null : Duration.between(Instant.now(DateTimeHelper.getClock()), retryAt));
			retryAfter = ((retryAfter == null) || !retryAfter.isNegative() ? retryAfter : Duration.ZERO);
		}
		return retryAfter;
	}

	/**
	 * Gets the bucket of a {@code Retry-After} (its metrics tag value).
	 *
	 * @param  retryAfterHeader {@code Retry-After} header ({@code null} for none).
	 * @param  retryAfter       Time to wait it says ({@code null} if not
	 *                              understood).
	 * @return                  The bucket.
	 */
	private static String getBucket(
			final Header retryAfterHeader,
			final Duration retryAfter) {
		final String bucket;
		if (retryAfterHeader == null) {
			bucket = ServiceClientRetryAfterGate.NO_RETRY_AFTER_BUCKET;
		}
		else if (retryAfter == null) {
			bucket = ServiceClientRetryAfterGate.INVALID_RETRY_AFTER_BUCKET;
		}
		else {
			bucket = ServiceClientRetryAfterGate.RETRY_AFTER_BUCKETS.stream().filter(bound -> retryAfter.compareTo(bound.getKey()) < 0).map(Map.Entry::getValue)
					.findFirst().orElse(ServiceClientRetryAfterGate.LONGEST_RETRY_AFTER_BUCKET);
		}
		return bucket;
	}

	/**
	 * Records metrics. A failure to record is logged and does not change the call.
	 *
	 * @param recording Metrics recording.
	 */
	private void recordMetrics(
			final Runnable recording) {
		try {
			recording.run();
		}
		catch (final RuntimeException exception) {
			ServiceClientRetryAfterGate.LOGGER.warn("Retry-After gate metrics not recorded ({}).", exception.getClass().getSimpleName());
			ServiceClientRetryAfterGate.LOGGER.debug("Retry-After gate metrics not recorded.", exception);
		}
	}

	/**
	 * Updates a gate with the answer of a request that went through: a throttle
	 * answer whose {@code Retry-After} is at least the minimum hold arms it (for
	 * at most the maximum hold; a longer hold already armed is kept); any other
	 * answer of the probe opens it.
	 *
	 * @param gate       Gate.
	 * @param probeState State the request took as the probe ({@code null} if it
	 *                       was not the probe).
	 * @param response   Response.
	 */
	private void updateFromAnswer(
			final Gate gate,
			final GateState probeState,
			final ClassicHttpResponse response) {
		final int status = response.getCode();
		Duration hold = null;
		if (this.statuses.contains(status)) {
			final Header retryAfterHeader = response.getFirstHeader(HttpHeaders.RETRY_AFTER);
			final Duration retryAfter = ServiceClientRetryAfterGate.parseRetryAfter(retryAfterHeader);
			this.recordMetrics(() -> this.metrics.recordRetryAfterReceived(gate.target, status,
					ServiceClientRetryAfterGate.getBucket(retryAfterHeader, retryAfter)));
			if ((retryAfter != null) && (retryAfter.compareTo(this.settings.minHold()) >= 0)) {
				hold = (retryAfter.compareTo(this.settings.maxHold()) > 0 ? this.settings.maxHold() : retryAfter);
			}
		}
		if (hold != null) {
			final long untilNanos = this.nanoClock.getAsLong() + hold.toNanos();
			gate.state.updateAndGet(current -> ((current.state() == State.THROTTLED) && ((current.deadlineOrStartNanos() - untilNanos) > 0) ? current
					: new GateState(State.THROTTLED, untilNanos)));
			ServiceClientRetryAfterGate.LOGGER.info("Retry-After gate of {} throttled for {} s ({} answered {}; mode {}).", gate.target, hold.toSeconds(),
					gate.target, status, gate.mode.getPropertyValue());
		}
		else if ((probeState != null) && gate.state.compareAndSet(probeState, GateState.OPEN)) {
			ServiceClientRetryAfterGate.LOGGER.info("Retry-After gate of {} open again ({} answered {}).", gate.target, gate.target, status);
		}
	}

	/**
	 * Creates the response of a short-circuited call (no request sent): a 429
	 * with what is left of the hold as {@code Retry-After}, the marker header and
	 * a message body.
	 *
	 * @param  gate     Gate.
	 * @param  nowNanos Now ({@link System#nanoTime()}).
	 * @return          The response.
	 */
	private ClassicHttpResponse createShortCircuitedResponse(
			final Gate gate,
			final long nowNanos) {
		final long heldNanos = ServiceClientRetryAfterGate.getHeldNanos(gate, nowNanos);
		// While another request probes, the minimum hold.
		final long retryAfterSeconds = Math.max(1,
				(heldNanos > 0 ? (heldNanos + TimeUnit.SECONDS.toNanos(1) - 1) / TimeUnit.SECONDS.toNanos(1) : this.settings.minHold().toSeconds()));
		final BasicClassicHttpResponse response = new BasicClassicHttpResponse(HttpStatus.SC_TOO_MANY_REQUESTS, "Too Many Requests");
		response.setHeader(HttpHeaders.RETRY_AFTER, Long.toString(retryAfterSeconds));
		response.setHeader(ServiceClientRetryAfterGate.SHORT_CIRCUITED_HEADER, ServiceClientRetryAfterGate.SHORT_CIRCUITED_HEADER_VALUE);
		// The message names no target or host: it may be relayed to end users.
		response.setEntity(new StringEntity("[{\"typeName\":\"" + SimpleMessage.TYPE_NAME + "\",\"code\":\"" + ServiceClientRetryAfterGate.SHORT_CIRCUITED_CODE
				+ "\",\"content\":\"Call not made: the service asked to wait, retry in " + retryAfterSeconds + " s.\"}]", ContentType.APPLICATION_JSON));
		return response;
	}

	/**
	 * Sends a request that went through, and updates the gate with its answer. A
	 * probe that fails with no answer lets the next request probe.
	 *
	 * @param  gate          Gate.
	 * @param  probeState    State the request set as the probe ({@code null} if
	 *                           it is not the probe).
	 * @param  request       Request.
	 * @param  scope         Execution scope.
	 * @param  chain         Rest of the chain.
	 * @return               The response.
	 * @throws IOException   If the request fails.
	 * @throws HttpException If the request fails.
	 */
	private ClassicHttpResponse sendAndUpdateFromAnswer(
			final Gate gate,
			final GateState probeState,
			final ClassicHttpRequest request,
			final ExecChain.Scope scope,
			final ExecChain chain) throws IOException, HttpException {
		ClassicHttpResponse response = null;
		try {
			response = chain.proceed(request, scope);
			// Only the gate's own answers carry the marker (one passed on by a proxy
			// or another service would read as a call never sent).
			response.removeHeaders(ServiceClientRetryAfterGate.SHORT_CIRCUITED_HEADER);
			this.updateFromAnswer(gate, probeState, response);
		}
		finally {
			if ((probeState != null) && (response == null)) {
				gate.state.compareAndSet(probeState, new GateState(State.THROTTLED, this.nanoClock.getAsLong()));
			}
		}
		return response;
	}

	/**
	 * @see ExecChainHandler#execute(ClassicHttpRequest, ExecChain.Scope,
	 *      ExecChain)
	 */
	@Override
	public ClassicHttpResponse execute(
			final ClassicHttpRequest request,
			final ExecChain.Scope scope,
			final ExecChain chain) throws IOException, HttpException {
		final String key = (this.isOffEverywhere ? null : ServiceClientRetryAfterGate.getKey(scope));
		final Gate gate = (key == null ? null : this.getGate(key));
		final ClassicHttpResponse response;
		if ((gate == null) || (gate.mode == Mode.OFF)) {
			response = chain.proceed(request, scope);
			response.removeHeaders(ServiceClientRetryAfterGate.SHORT_CIRCUITED_HEADER);
		}
		else {
			final long nowNanos = this.nanoClock.getAsLong();
			final Decision decision = this.admit(gate, nowNanos);
			final Admission admission = decision.admission();
			if (admission == Admission.PROBE) {
				this.recordMetrics(() -> this.metrics.recordRetryAfterProbe(gate.target));
			}
			if (admission == Admission.SHORT_CIRCUIT) {
				this.recordMetrics(() -> this.metrics.recordRetryAfterShortCircuited(gate.target, gate.mode.getPropertyValue()));
			}
			if ((admission == Admission.SHORT_CIRCUIT) && (gate.mode == Mode.ENFORCE)) {
				ServiceClientRetryAfterGate.LOGGER.debug("Call to {} short-circuited: it asked to wait.", gate.target);
				response = this.createShortCircuitedResponse(gate, nowNanos);
			}
			else {
				response = this.sendAndUpdateFromAnswer(gate, decision.probeState(), request, scope, chain);
			}
		}
		return response;
	}

	/**
	 * Opens every gate (see the shared test context); the gates and their meters
	 * are kept.
	 */
	public void clear() {
		this.gates.values().forEach(gate -> gate.state.set(GateState.OPEN));
	}

}
