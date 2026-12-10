package org.coldis.library.service.client;

import java.time.Duration;
import java.util.Arrays;
import java.util.Base64;
import java.util.Enumeration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.apache.commons.collections4.CollectionUtils;
import org.apache.commons.collections4.EnumerationUtils;
import org.apache.commons.lang3.ArrayUtils;
import org.apache.commons.lang3.StringUtils;
import org.apache.commons.lang3.math.NumberUtils;
import org.coldis.library.exception.BusinessException;
import org.coldis.library.exception.IntegrationException;
import org.coldis.library.model.SimpleMessage;
import org.coldis.library.serialization.ObjectMapperHelper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.ParameterizedTypeReference;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.ResponseEntity;
import org.springframework.util.LinkedMultiValueMap;
import org.springframework.util.MultiValueMap;
import org.springframework.web.client.HttpStatusCodeException;
import org.springframework.web.client.RestOperations;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

import com.fasterxml.jackson.databind.ObjectMapper;

/**
 * Generic RESTful service client.
 */
public class GenericRestServiceClient {

	/**
	 * Logger.
	 */
	private static final Logger LOGGER = LoggerFactory.getLogger(GenericRestServiceClient.class);

	/**
	 * REST operations template.
	 */
	@Autowired
	private RestOperations restTemplate;

	/**
	 * Failover executor (absent when the auto-configuration is not used: one
	 * attempt only, see {@link ServiceClientFailoverExecutor#SINGLE_ATTEMPT}).
	 */
	@Autowired(required = false)
	private ServiceClientFailoverExecutor failoverExecutor;

	/**
	 * Object mapper to be used on REST operations.
	 */
	@Autowired
	private ObjectMapper objectMapper;

	/**
	 * Gets the REST operations template.
	 *
	 * @return The REST operations template.
	 */
	public RestOperations getRestTemplate() {
		return this.restTemplate;
	}

	/**
	 * Sets the REST operations template.
	 *
	 * @param restTemplate New REST operations template.
	 */
	public void setRestTemplate(
			final RestOperations restTemplate) {
		this.restTemplate = restTemplate;
	}

	/**
	 * Gets the failover executor (a single attempt if none is configured).
	 *
	 * @return The failover executor.
	 */
	public ServiceClientFailoverExecutor getFailoverExecutor() {
		return (this.failoverExecutor == null ? ServiceClientFailoverExecutor.SINGLE_ATTEMPT : this.failoverExecutor);
	}

	/**
	 * Sets the failover executor.
	 *
	 * @param failoverExecutor New failover executor.
	 */
	public void setFailoverExecutor(
			final ServiceClientFailoverExecutor failoverExecutor) {
		this.failoverExecutor = failoverExecutor;
	}

	/**
	 * Gets the objectMapper.
	 *
	 * @return The objectMapper.
	 */
	protected ObjectMapper getObjectMapper() {
		return this.objectMapper;
	}

	/**
	 * Sets the objectMapper.
	 *
	 * @param newObjectMapper New objectMapper.
	 */
	protected void setObjectMapper(
			final ObjectMapper newObjectMapper) {
		this.objectMapper = newObjectMapper;
	}

	/**
	 * If HTTP status code should be considered a business exception.
	 *
	 * @param  httpException HTTP exception.
	 * @return               If HTTP status code should be considered a business
	 *                       exception.
	 */
	protected boolean isBusinessExceptionStatusCodes(
			final HttpStatusCodeException httpException) {
		return httpException.getStatusCode().is4xxClientError();
	}

	/**
	 * Parses the numeric {@code Retry-After} header (seconds).
	 *
	 * @param  retryAfterHeaders {@code Retry-After} header values ({@code null} for
	 *                               none).
	 * @return                   The retry after seconds (negative as sent), or
	 *                           {@code null} if there is no header or it is not an
	 *                           integer a long holds (as an HTTP date).
	 */
	private static Long parseRetryAfterSeconds(
			final List<String> retryAfterHeaders) {
		final String retryAfter = (CollectionUtils.isEmpty(retryAfterHeaders) ? null : StringUtils.trim(retryAfterHeaders.get(0)));
		Long retryAfterSeconds = null;
		// If the header is an integer, parses it (null if a long does not hold it).
		if ((retryAfter != null) && NumberUtils.isDigits(StringUtils.removeStart(retryAfter, "-"))) {
			try {
				retryAfterSeconds = Long.valueOf(retryAfter);
			}
			catch (final NumberFormatException exception) {
				GenericRestServiceClient.LOGGER.debug("Retry-After header too long for a long: {}.", retryAfter, exception);
			}
		}
		return retryAfterSeconds;
	}

	/**
	 * Gets the retry in of a business exception from a remote 4xx: the numeric
	 * {@code Retry-After} header when the server sent one (seconds; a negative one,
	 * as the coldis exception handler sends for an exception not worth retrying,
	 * for none), else the default retry in for the status
	 * ({@link BusinessException#getDefaultRetryIn(Integer)}, from the core
	 * process-wide set of status codes not worth retrying; override this method for
	 * a per-client rule).
	 *
	 * @param  statusCode        Response status code.
	 * @param  retryAfterHeaders {@code Retry-After} header values ({@code null} for
	 *                               none).
	 * @return                   The retry in ({@code null} for not worth retrying).
	 */
	protected Duration getBusinessExceptionRetryIn(
			final Integer statusCode,
			final List<String> retryAfterHeaders) {
		final Long retryAfterSeconds = GenericRestServiceClient.parseRetryAfterSeconds(retryAfterHeaders);
		Duration retryIn = BusinessException.getDefaultRetryIn(statusCode);
		// If the server sent a numeric retry after, it wins.
		if (retryAfterSeconds != null) {
			retryIn = (retryAfterSeconds < 0 ? null : Duration.ofSeconds(retryAfterSeconds));
		}
		return retryIn;
	}

	/**
	 * Gets the retry in of an integration exception from a remote non-4xx error:
	 * {@link IntegrationException#DEFAULT_RETRY_IN} with no {@code Retry-After}
	 * header, the header seconds when it is a non-negative integer, else none.
	 *
	 * @param  retryAfterHeaders {@code Retry-After} header values ({@code null} for
	 *                               none).
	 * @return                   The retry in ({@code null} for not worth retrying).
	 */
	protected Duration getIntegrationExceptionRetryIn(
			final List<String> retryAfterHeaders) {
		final Long retryAfterSeconds = GenericRestServiceClient.parseRetryAfterSeconds(retryAfterHeaders);
		Duration retryIn = null;
		// Without the header, the default retry in.
		if (CollectionUtils.isEmpty(retryAfterHeaders)) {
			retryIn = IntegrationException.DEFAULT_RETRY_IN;
		}
		// With a non-negative numeric header, its seconds.
		else if ((retryAfterSeconds != null) && (retryAfterSeconds >= 0)) {
			retryIn = Duration.ofSeconds(retryAfterSeconds);
		}
		return retryIn;
	}

	/**
	 * Adds another headers entry to an existing one.
	 *
	 * @param  headers    Existent headers.
	 * @param  replaceKey If existent keys should be replaced in the given headers.
	 * @param  key        The headers key.
	 * @param  values     The headers values.
	 * @return            The updated headers.
	 */
	public static MultiValueMap<String, String> addHeaders(
			final MultiValueMap<String, String> headers,
			final Boolean replaceKey,
			final String key,
			final String... values) {
		// Headers are created if none are given.
		final MultiValueMap<String, String> actualHeaders = headers == null ? new LinkedMultiValueMap<>() : headers;
		// If the key should be actually replaced.
		if (replaceKey) {
			// Removes any existing keys from the headers.
			actualHeaders.remove(key);
		}
		// For each headers value.
		if (values != null) {
			for (final String value : values) {
				// Adds the headers entry.
				actualHeaders.add(key, value);
			}
		}
		// Returns the updated.
		return actualHeaders;
	}

	/**
	 * Adds any type of plain authorization headers.
	 *
	 * @param  headers   Existent headers.
	 * @param  authType  Authentication type (Basic, Bearer...).
	 * @param  authValue Authentication value (token...).
	 * @return           The updated headers.
	 */
	public static MultiValueMap<String, String> addPlainAuthorizationBasicHeaders(
			final MultiValueMap<String, String> headers,
			final String authType,
			final String authValue) {
		return GenericRestServiceClient.addHeaders(headers, true, HttpHeaders.AUTHORIZATION, authType + " " + authValue);
	}

	/**
	 * Adds basic authorization headers.
	 *
	 * @param  headers  Existent headers.
	 * @param  username User name.
	 * @param  password user password.
	 * @return          The updated headers.
	 */
	public static MultiValueMap<String, String> addBasicAuthorizationHeaders(
			final MultiValueMap<String, String> headers,
			final String username,
			final String password) {
		return GenericRestServiceClient.addPlainAuthorizationBasicHeaders(headers, "Basic",
				Base64.getEncoder().encodeToString(new String(username + ":" + password).getBytes()));
	}

	/**
	 * Adds content type headers.
	 *
	 * @param  headers      Existent headers.
	 * @param  contentTypes Headers content types to be added.
	 * @return              The updated headers.
	 */
	public static MultiValueMap<String, String> addContentTypeHeaders(
			final MultiValueMap<String, String> headers,
			final String... contentTypes) {
		return GenericRestServiceClient.addHeaders(headers, false, HttpHeaders.CONTENT_TYPE, contentTypes);
	}

	/**
	 * Adds the original HTTP request headers for a given entry (if any) to the
	 * existent headers.
	 *
	 * @param  headers Existent headers.
	 * @param  key     Headers entry keys to be added.
	 * @return         The updated headers.
	 */
	public static MultiValueMap<String, String> addOriginalRequestHeaders(
			final MultiValueMap<String, String> headers,
			final String key) {
		// Tries to get the original request attributes.
		final ServletRequestAttributes requestAttrs = (ServletRequestAttributes) RequestContextHolder.getRequestAttributes();
		// If request attributes are available.
		if ((requestAttrs != null) && (requestAttrs.getRequest() != null)) {
			// Gets the headers from the original request.
			final Enumeration<String> values = requestAttrs.getRequest().getHeaders(key);
			// Copies the original headers to the existent ones.
			GenericRestServiceClient.addHeaders(headers, false, key, EnumerationUtils.toList(values).toArray(new String[0]));
		}
		// Returns the updated (or not) headers.
		return headers;
	}

	/**
	 * Extension point to modify headers before a REST operation call. No
	 * modification is made by default.
	 *
	 * @param  headers           Current headers.
	 * @return                   Returns the updated headers.
	 * @throws BusinessException If the headers cannot be modified.
	 */
	protected MultiValueMap<String, String> autoModifyHeaders(
			final MultiValueMap<String, String> headers) throws BusinessException {
		return headers;
	}

	/**
	 * Extension point to handle REST operation execution exceptions. No handling is
	 * done by default.
	 *
	 * @param  <ResponseType>     REST operation response type.
	 * @param  path               REST operation path.
	 * @param  method             REST operation method.
	 * @param  headers            REST operation headers.
	 * @param  body               REST operation body.
	 * @param  uriParameters      REST operation URI parameters.
	 * @param  responseType       REST operation response type.
	 * @param  operationException REST operation exception.
	 * @return                    The REST operation response (if nicely handled).
	 * @throws Exception          If the operation exception could not be handled.
	 *
	 */
	protected <ResponseType> ResponseEntity<ResponseType> autoHandleExecutionExceptions(
			final String path,
			final HttpMethod method,
			final MultiValueMap<String, String> headers,
			final Object body,
			final Map<String, Object> uriParameters,
			final ParameterizedTypeReference<ResponseType> responseType,
			final Exception operationException) throws Exception {
		throw operationException;
	}

	/**
	 * Handles a failed REST operation: runs the extension point
	 * {@link #autoHandleExecutionExceptions} and maps what it does not handle to a
	 * business or integration exception.
	 *
	 * @param  <ResponseType>       REST operation response type.
	 * @param  path                 REST operation path.
	 * @param  method               REST operation method.
	 * @param  headers              REST operation headers.
	 * @param  body                 REST operation body.
	 * @param  uriParameters        REST operation URI parameters.
	 * @param  responseType         REST operation response type.
	 * @param  originalException    REST operation exception.
	 * @return                      The REST operation response (if nicely handled).
	 *
	 * @throws IntegrationException If an unexpected exception is raised.
	 * @throws BusinessException    If a business exception is raised.
	 */
	private <ResponseType> ResponseEntity<ResponseType> handleExecutionException(
			final String path,
			final HttpMethod method,
			final MultiValueMap<String, String> headers,
			final Object body,
			final Map<String, Object> uriParameters,
			final ParameterizedTypeReference<ResponseType> responseType,
			final Exception originalException) throws IntegrationException, BusinessException {
		// Actual REST operation exception is the current one.
		Exception actualException = originalException;
		// Tries to handle the operation exception.
		try {
			return this.autoHandleExecutionExceptions(path, method, headers, body, uriParameters, responseType, actualException);
		}
		// If the REST operation exception cannot be handled.
		catch (final Exception newException) {
			// Actual REST operation exception is the new one.
			actualException = newException;
		}
		// Exception response.
		String exceptionResponse = null;
		// If the exception is a HTTP exception.
		if (actualException instanceof HttpStatusCodeException) {
			// Gets the HTTP exception and its response.
			final HttpStatusCodeException httpException = ((HttpStatusCodeException) actualException);
			exceptionResponse = httpException.getResponseBodyAsString();
			final HttpHeaders responseHeaders = httpException.getResponseHeaders();
			final List<String> retryAfterHeaders = (responseHeaders != null ? responseHeaders.get(HttpHeaders.RETRY_AFTER) : null);
			// Exception messages.
			SimpleMessage[] exceptionMessages = null;
			// If there is an exception response.
			if (StringUtils.isNotBlank(exceptionResponse)) {
				// Tries to get the exception messages.
				exceptionMessages = ObjectMapperHelper.deserialize(this.objectMapper, exceptionResponse, SimpleMessage[].class, true);
			}
			// If no messages are available.
			if (ArrayUtils.isEmpty(exceptionMessages) || Arrays.stream(exceptionMessages)
					.allMatch(message -> (message == null) || (StringUtils.isBlank(message.getCode()) && StringUtils.isBlank(message.getContent())))) {
				// Creates a default message.
				exceptionMessages = new SimpleMessage[] { new SimpleMessage("rest.operation.execution.error",
						StringUtils.isBlank(exceptionResponse) ? "No error message. HTTP status: " + httpException.getStatusCode().value() : exceptionResponse) };
			}
			// If the exception status code is for a client error.
			if (this.isBusinessExceptionStatusCodes(httpException)) {
				// Throws a business exception with the exception messages.
				throw new BusinessException(Arrays.asList(exceptionMessages), httpException.getStatusCode().value(),
						this.getBusinessExceptionRetryIn(httpException.getStatusCode().value(), retryAfterHeaders), httpException);
			}
			// If the exception status code is not for bad request.
			else {
				// Throws an integration exception with the exception messages.
				throw new IntegrationException(new SimpleMessage(exceptionMessages[0].getCode(), exceptionMessages[0].getContent()),
						httpException.getStatusCode().value(), this.getIntegrationExceptionRetryIn(retryAfterHeaders), httpException);
			}
		}
		// For every other exception.
		else {
			// Logs the exception.
			// Logs the endpoint's scheme, host and port only, not the URL nor the message
			// (they may carry path parameters or credentials; the debug log keeps them).
			GenericRestServiceClient.LOGGER.error("REST operation {} on {} failed ({}).", method, ServiceClientFailoverExecutor.getLoggableEndpoint(path),
					actualException.getClass().getSimpleName());
			GenericRestServiceClient.LOGGER.debug("REST operation execution failed.", actualException);
			// Throws an integration exception with a generic exception message.
			throw new IntegrationException(new SimpleMessage("rest.operation.execution.error", exceptionResponse), actualException);
		}
	}

	/**
	 * Executes a REST operation on a full URL, with a single attempt (no failover;
	 * the endpoint-list overload may send the request several times). Generated
	 * clients call the endpoint-list overload: overriding this method does not
	 * change them.
	 * <p>
	 * An absolute URL (a scheme and a host) goes through the
	 * {@link ServiceClientFailoverExecutor}, as a single attempt on that URL, under
	 * the current {@link ServiceClientTarget}, or its host outside any target (see
	 * {@link ServiceClientTarget#getUrlTarget(String)}): it takes a permit of the
	 * target's {@link ServiceClientConcurrencyLimiter} (which may reject it, in
	 * enforce mode, when the target is overloaded and over its limit) and feeds
	 * its metrics, and the request's deadline
	 * ({@link ServiceClientRequestDeadline}) is neither applied nor sent, as
	 * before. A URL that is not absolute (a URI template for the host, or a path
	 * for a template with a root URI) is sent through the template directly.
	 *
	 * @param  <ResponseType>       REST operation response type.
	 * @param  path                 REST operation path.
	 * @param  method               REST operation method.
	 * @param  headers              REST operation headers.
	 * @param  body                 REST operation body.
	 * @param  uriParameters        REST operation URI parameters.
	 * @param  responseType         REST operation response type.
	 * @return                      The REST operation response.
	 *
	 * @throws IntegrationException If an unexpected exception is raised, or the
	 *                                  concurrency limiter rejects the operation.
	 * @throws BusinessException    If a business exception is raised.
	 */
	public <ResponseType> ResponseEntity<ResponseType> executeOperation(
			final String path,
			final HttpMethod method,
			final MultiValueMap<String, String> headers,
			final Object body,
			final Map<String, Object> uriParameters,
			final ParameterizedTypeReference<ResponseType> responseType) throws IntegrationException, BusinessException {
		// Modifies the headers as for service client implementation.
		final MultiValueMap<String, String> actualHeaders = this.autoModifyHeaders(headers);
		// Makes sure parameters are not null.
		final Map<String, Object> actualUriParameters = (uriParameters == null ? new HashMap<>() : uriParameters);
		ResponseEntity<ResponseType> response = null;
		// An absolute URL with a plain host goes through the executor (one attempt,
		// with a permit).
		if (ServiceClientFailoverExecutor.isAbsoluteUrl(path) && !StringUtils.contains(StringUtils.substringBefore(StringUtils.substringAfter(path, "://"), "/"), "{")) {
			final String currentTarget = ServiceClientTarget.getCurrent();
			final String target = (ServiceClientTarget.NONE.equals(currentTarget) ? ServiceClientTarget.getUrlTarget(path) : currentTarget);
			final ServiceClientFailoverExecutor.Outcome<ResponseType> outcome = ServiceClientTarget.runFor(target,
					() -> ServiceClientRequestDeadline.runWithout(() -> this.getFailoverExecutor().executeOverEndpoints(List.of(), path, method,
							new HttpEntity<>(body, actualHeaders), responseType, actualUriParameters, null, null, this.getRestTemplate())));
			response = (outcome.failure() == null ? outcome.response()
					: this.handleExecutionException(path, method, actualHeaders, body, actualUriParameters, responseType, outcome.failure()));
		}
		// Anything else is sent through the template directly.
		else {
			try {
				response = this.getRestTemplate().exchange(path, method, new HttpEntity<>(body, actualHeaders), responseType, actualUriParameters);
			}
			// If the REST operation raises an exception.
			catch (final Exception originalException) {
				response = this.handleExecutionException(path, method, actualHeaders, body, actualUriParameters, responseType, originalException);
			}
		}
		return response;
	}

	/**
	 * Executes a REST operation over a list of endpoints (instances of the same
	 * service) through the {@link ServiceClientFailoverExecutor}: unlike the
	 * full-URL overload, it may send the request several times, failing over to
	 * another endpoint (the first one random, the next ones in list order, up to
	 * the configured maximum attempts). A failure where the connection was never
	 * established is retried for any method; a dropped connection or a retry
	 * status (502, 503, 504 by default) only for idempotent operations; anything
	 * else is not retried. Exception
	 * handling ({@link #autoHandleExecutionExceptions} and the mapping to business
	 * and integration exceptions) runs once, after the last attempt. An empty
	 * endpoint list goes to the target's last non-empty one, and fails at once
	 * (no request) when the target never had one; the attempts share the
	 * executor's time budget (see {@link ServiceClientFailoverExecutor}). When the
	 * thread serves a request with a deadline
	 * ({@link ServiceClientRequestDeadline}), the attempts are capped to what is
	 * left of it and send it on, and a call with nothing left fails at once with
	 * no request.
	 *
	 * @param  <ResponseType>       REST operation response type.
	 * @param  endpoints            Endpoints (base URLs) to try.
	 * @param  path                 REST operation path (appended to the
	 *                                  endpoint).
	 * @param  method               REST operation method.
	 * @param  headers              REST operation headers.
	 * @param  body                 REST operation body.
	 * @param  uriParameters        REST operation URI parameters.
	 * @param  responseType         REST operation response type.
	 * @param  declaredIdempotent   If the operation is idempotent, as declared
	 *                                  ({@code null} if not: decided by the HTTP
	 *                                  method).
	 * @param  readTimeout          Read timeout of this operation ({@code null},
	 *                                  zero or negative keeps the template's).
	 * @param  target               Target of the operation, its metrics tag
	 *                                  (the generated client's name; see
	 *                                  {@link ServiceClientTarget}, {@code null}
	 *                                  for none).
	 * @return                      The REST operation response.
	 *
	 * @throws IntegrationException If an unexpected exception is raised.
	 * @throws BusinessException    If a business exception is raised.
	 */
	public <ResponseType> ResponseEntity<ResponseType> executeOperation(
			final List<String> endpoints,
			final String path,
			final HttpMethod method,
			final MultiValueMap<String, String> headers,
			final Object body,
			final Map<String, Object> uriParameters,
			final ParameterizedTypeReference<ResponseType> responseType,
			final Boolean declaredIdempotent,
			final Duration readTimeout,
			final String target) throws IntegrationException, BusinessException {
		// Modifies the headers as for service client implementation.
		final MultiValueMap<String, String> actualHeaders = this.autoModifyHeaders(headers);
		// Makes sure parameters are not null.
		final Map<String, Object> actualUriParameters = (uriParameters == null ? new HashMap<>() : uriParameters);
		// Executes the attempts, then handles the failure of the last one (if any).
		final ServiceClientFailoverExecutor.Outcome<ResponseType> outcome = ServiceClientTarget.runFor(target,
				() -> this.getFailoverExecutor().executeOverEndpoints(endpoints, (path == null ? "" : path), method, new HttpEntity<>(body, actualHeaders),
						responseType, actualUriParameters, declaredIdempotent, readTimeout, this.getRestTemplate()));
		return (outcome.failure() == null ? outcome.response()
				: this.handleExecutionException(outcome.url(), method, actualHeaders, body, actualUriParameters, responseType, outcome.failure()));
	}

	/**
	 * Executes a REST operation over a list of endpoints, with no target (see the
	 * overload with a target).
	 *
	 * @param  <ResponseType>       REST operation response type.
	 * @param  endpoints            Endpoints (base URLs) to try.
	 * @param  path                 REST operation path.
	 * @param  method               REST operation method.
	 * @param  headers              REST operation headers.
	 * @param  body                 REST operation body.
	 * @param  uriParameters        REST operation URI parameters.
	 * @param  responseType         REST operation response type.
	 * @param  declaredIdempotent   If the operation is idempotent, as declared
	 *                                  ({@code null} if not).
	 * @param  readTimeout          Read timeout of this operation ({@code null},
	 *                                  zero or negative keeps the template's).
	 * @return                      The REST operation response.
	 *
	 * @throws IntegrationException If an unexpected exception is raised.
	 * @throws BusinessException    If a business exception is raised.
	 */
	public <ResponseType> ResponseEntity<ResponseType> executeOperation(
			final List<String> endpoints,
			final String path,
			final HttpMethod method,
			final MultiValueMap<String, String> headers,
			final Object body,
			final Map<String, Object> uriParameters,
			final ParameterizedTypeReference<ResponseType> responseType,
			final Boolean declaredIdempotent,
			final Duration readTimeout) throws IntegrationException, BusinessException {
		return this.executeOperation(endpoints, path, method, headers, body, uriParameters, responseType, declaredIdempotent, readTimeout, null);
	}


	/**
	 * Executes a REST operation over a list of endpoints, with the template's read
	 * timeout (see the overload with a read timeout).
	 *
	 * @param  <ResponseType>       REST operation response type.
	 * @param  endpoints            Endpoints (base URLs) to try.
	 * @param  path                 REST operation path.
	 * @param  method               REST operation method.
	 * @param  headers              REST operation headers.
	 * @param  body                 REST operation body.
	 * @param  uriParameters        REST operation URI parameters.
	 * @param  responseType         REST operation response type.
	 * @param  declaredIdempotent   If the operation is idempotent, as declared
	 *                                  ({@code null} if not).
	 * @return                      The REST operation response.
	 *
	 * @throws IntegrationException If an unexpected exception is raised.
	 * @throws BusinessException    If a business exception is raised.
	 */
	public <ResponseType> ResponseEntity<ResponseType> executeOperation(
			final List<String> endpoints,
			final String path,
			final HttpMethod method,
			final MultiValueMap<String, String> headers,
			final Object body,
			final Map<String, Object> uriParameters,
			final ParameterizedTypeReference<ResponseType> responseType,
			final Boolean declaredIdempotent) throws IntegrationException, BusinessException {
		return this.executeOperation(endpoints, path, method, headers, body, uriParameters, responseType, declaredIdempotent, null);
	}

}
