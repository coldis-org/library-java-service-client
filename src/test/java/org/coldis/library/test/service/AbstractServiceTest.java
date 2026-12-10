package org.coldis.library.test.service;

import org.apache.commons.lang3.reflect.FieldUtils;
import org.coldis.library.exception.BusinessException;
import org.coldis.library.helper.ReflectionHelper;
import org.coldis.library.service.client.ServiceClientConcurrencyLimiter;
import org.coldis.library.service.client.ServiceClientEndpointBalancer;
import org.coldis.library.service.client.ServiceClientEndpointResolver;
import org.coldis.library.service.client.ServiceClientRequestDeadlinePolicy;
import org.coldis.library.service.client.ServiceClientRetryAfterGate;
import org.coldis.library.service.client.ServiceClientTarget;
import org.coldis.library.test.StartTestWithContainerExtension;
import org.coldis.library.test.StopTestWithContainerExtension;
import org.coldis.library.test.TestHelper;
import org.coldis.library.test.TestWithContainer;
import org.coldis.library.test.service.client.TestService2Client;
import org.coldis.library.test.service.client.TestServiceClient;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.SpringBootTest.WebEnvironment;
import org.testcontainers.containers.GenericContainer;

/**
 * Base of the Spring tests: one configuration and one set of containers for every
 * test class, so all of them run on the same cached Spring context (its
 * connection properties point at these containers, which are started once and
 * kept between classes). Nothing may give a class its own context
 * ({@code @DirtiesContext}, {@code @TestPropertySource}, {@code @MockBean},
 * properties on {@code @SpringBootTest}): behaviour a class needs is switched at
 * runtime in its {@code beforeEach()}, after {@code super.beforeEach()}, which
 * puts every switch back to its default.
 */
@TestWithContainer(stopDelay = 600)
@ExtendWith(StartTestWithContainerExtension.class)
@SpringBootTest(webEnvironment = WebEnvironment.RANDOM_PORT)
@ExtendWith(StopTestWithContainerExtension.class)
public abstract class AbstractServiceTest extends TestHelper {

	/**
	 * Postgres container.
	 */
	public static GenericContainer<?> POSTGRES_CONTAINER = TestHelper.createPostgresContainer();

	/**
	 * Artemis container.
	 */
	public static GenericContainer<?> ARTEMIS_CONTAINER = TestHelper.createArtemisContainer();

	/**
	 * Endpoint balancer of the generated clients.
	 */
	@Autowired
	private ServiceClientEndpointBalancer serviceClientEndpointBalancer;

	/**
	 * Endpoint resolver of the generated clients.
	 */
	@Autowired
	private ServiceClientEndpointResolver serviceClientEndpointResolver;

	/**
	 * Concurrency limiter of the generated clients.
	 */
	@Autowired
	private ServiceClientConcurrencyLimiter serviceClientConcurrencyLimiter;

	/**
	 * Retry-After gate of the library HTTP client.
	 */
	@Autowired
	private ServiceClientRetryAfterGate serviceClientRetryAfterGate;

	/**
	 * Generated service client.
	 */
	@Autowired
	private TestServiceClient testServiceClient;

	/**
	 * Request deadline policy of the generated clients.
	 */
	@Autowired
	private ServiceClientRequestDeadlinePolicy serviceClientRequestDeadlinePolicy;

	/**
	 * Generated service client.
	 */
	@Autowired
	private TestService2Client testService2Client;

	/**
	 * Sets if the generated clients call asynchronous operations synchronously
	 * ({@code always-sync}, off by default).
	 *
	 * @param isAlwaysSync If the generated clients call asynchronous operations
	 *                         synchronously.
	 */
	protected void setAlwaysSync(
			final Boolean isAlwaysSync) {
		ReflectionHelper.setAttribute(this.testServiceClient, "alwaysSync", isAlwaysSync);
		ReflectionHelper.setAttribute(this.testService2Client, "alwaysSync", isAlwaysSync);
	}

	/**
	 * Sets the read timeout of the second generated client (as its
	 * {@code org.coldis.library.service-client.timeout.TestService2Client} property
	 * would; none by default).
	 *
	 * @param readTimeoutSeconds Read timeout in seconds ({@code null} for none).
	 */
	protected void setService2ReadTimeoutSeconds(
			final Long readTimeoutSeconds) {
		try {
			FieldUtils.writeField(this.testService2Client, "readTimeoutSeconds", readTimeoutSeconds, true);
		}
		catch (final IllegalAccessException exception) {
			throw new IllegalStateException(exception);
		}
	}

	/**
	 * Puts the runtime test switches back to their defaults before each test, and
	 * makes the balancer forget the requests and failures of earlier tests, the
	 * resolver the last endpoint lists, the concurrency limiter what it learnt,
	 * and the Retry-After gate its holds; puts the business exception no-retry
	 * status codes back to the default.
	 */
	@BeforeEach
	public void beforeEach() {
		this.setAlwaysSync(false);
		this.setService2ReadTimeoutSeconds(null);
		this.serviceClientEndpointBalancer.clear();
		this.serviceClientEndpointResolver.clear();
		this.serviceClientConcurrencyLimiter.clear();
		this.serviceClientRetryAfterGate.clear();
		ServiceClientTarget.clear();
		this.serviceClientRequestDeadlinePolicy.setEnabled(true);
		BusinessException.setNoRetryStatusCodes(null);
	}

}
