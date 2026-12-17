package com.onlinepayments.authentication;

import java.io.ByteArrayOutputStream;
import java.net.URI;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.security.InvalidKeyException;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

import org.apache.commons.codec.binary.Base64;

import com.onlinepayments.CommunicatorConfiguration;
import com.onlinepayments.communication.RequestHeader;

/**
 * V1HMAC {@link Authenticator} implementation.
 */
public class V1HmacAuthenticator implements Authenticator {

    private static final Charset CHARSET = StandardCharsets.UTF_8;

    private static final String HMAC_ALGORITHM = "HmacSHA256";
    private static final Pattern CANONICALIZE_HEADER_REGEXP = Pattern.compile("\r?\n[\\s&&[^\r\n]]*");

    private static final Pattern ENCODED_SLASH = Pattern.compile("%2[Ff]");

    private static final Comparator<RequestHeader> REQUEST_HEADER_COMPARATOR = Comparator.comparing(RequestHeader::getName);

    private final AuthorizationType authorizationType;

    private final String apiKeyId;

    private final String secretApiKey;

    /**
     * Constructs a new V1HmacAuthenticator instance using the provided CommunicatorConfiguration.
     *
     * @param communicatorConfiguration The configuration object containing the API key, and API key secret,
     *                                  connect timeout, and socket timeout. None of these can be {@code null} or empty, and
     *                                  the timeout values must be positive.
     * @throws IllegalArgumentException If the API key, and API key secret from the communicator configuration
     *                                  is {@code null} or empty, or if the connect timeout or socket timeout is non-positive.
     */
    public V1HmacAuthenticator(CommunicatorConfiguration communicatorConfiguration) {
        this(communicatorConfiguration.getApiKeyId(), communicatorConfiguration.getSecretApiKey(), communicatorConfiguration.getAuthorizationType());
    }

    /**
     * @param apiKeyId
     *            An identifier for the secret API key. This identifier is
     *            visible in the HTTP request and is also used to identify
     *            the correct account.
     * @param secretApiKey
     *            A shared secret. An {@code apiKeyId} and {@code secretApiKey}
     *            always go hand-in-hand, the difference is that {@code secretApiKey}
     *            is never visible in the HTTP request. This secret is used as input
     *            for the HMAC algorithm.
     */
    public V1HmacAuthenticator(String apiKeyId, String secretApiKey) {
        this(apiKeyId, secretApiKey, AuthorizationType.V1HMAC);
    }

    /**
     * @param authorizationType
     *            Based on this value both the Online Payments platform and the merchant know
     *            which security implementation is used. A version number is
     *            used for backward compatibility in the future.
     * @param apiKeyId
     *            An identifier for the secret API key. This identifier is
     *            visible in the HTTP request and is also used to identify
     *            the correct account.
     * @param secretApiKey
     *            A shared secret. An {@code apiKeyId} and {@code secretApiKey}
     *            always go hand-in-hand, the difference is that {@code secretApiKey}
     *            is never visible in the HTTP request. This secret is used as input
     *            for the HMAC algorithm.
     */
    public V1HmacAuthenticator(String apiKeyId, String secretApiKey, AuthorizationType authorizationType) {
        if (secretApiKey == null || secretApiKey.trim().isEmpty()) {
            throw new IllegalArgumentException("secretApiKey is required");
        }
        if (apiKeyId == null || apiKeyId.trim().isEmpty()) {
            throw new IllegalArgumentException("apiKeyId is required");
        }
        this.authorizationType = authorizationType == null ? AuthorizationType.V1HMAC : authorizationType;
        this.apiKeyId = apiKeyId;
        this.secretApiKey = secretApiKey;
    }

    @Override
    public String getAuthorization(String httpMethod, URI resourceUri, List<RequestHeader> httpHeaders) {

        if (httpMethod == null || httpMethod.trim().isEmpty()) {
            throw new IllegalArgumentException("httpMethod is required");
        }
        if (resourceUri == null) {
            throw new IllegalArgumentException("resourceUri is required");
        }

        String dataToSign = toDataToSign(httpMethod, resourceUri, httpHeaders);
        return "GCS " + authorizationType.getSignatureString() + ":" + apiKeyId + ":" + createAuthenticationSignature(dataToSign);
    }

    String toDataToSign(String httpMethod, URI resourceUri, List<RequestHeader> httpHeaders) {

        String contentType = null;
        String date = null;
        String canonicalizedResource = toCanonicalizedResource(resourceUri);

        List<RequestHeader> xgcsHttpHeaders = new ArrayList<>();

        if (httpHeaders != null) {

            for (RequestHeader httpHeader : httpHeaders) {
                if ("Content-Type".equalsIgnoreCase(httpHeader.getName())) {
                    contentType = httpHeader.getValue();
                } else if ("Date".equalsIgnoreCase(httpHeader.getName())) {
                    date = httpHeader.getValue();
                } else {
                    String name = toCanonicalizeHeaderName(httpHeader.getName());
                    if (name.startsWith("x-gcs")) {
                        String value =  toCanonicalizeHeaderValue(httpHeader.getValue());
                        RequestHeader xgcsHttpHeader = new RequestHeader(name, value);
                        xgcsHttpHeaders.add(xgcsHttpHeader);
                    }
                }
            }
        }

        xgcsHttpHeaders.sort(REQUEST_HEADER_COMPARATOR);

        StringBuilder sb = new StringBuilder(100);
        sb.append(httpMethod.toUpperCase()).append('\n');
        if (contentType != null) {
            sb.append(contentType).append('\n');
        } else {
            sb.append('\n');
        }
        sb.append(date).append('\n');
        for (RequestHeader xgcsHttpHeader : xgcsHttpHeaders) {
            sb.append(xgcsHttpHeader.getName()).append(':').append(xgcsHttpHeader.getValue()).append('\n');
        }
        sb.append(canonicalizedResource).append('\n');

        return sb.toString();
    }

    /**
     * Returns the URI path without the HTTP method and including all query parameters. Both are percent-decoded once,
     * except for encoded forward slashes ({@code %2F}), which stay encoded. This matches how the platform calculates
     * the signature.
     */
    private String toCanonicalizedResource(URI resourceUri) {
        String path = canonicalizeComponent(resourceUri.getRawPath());
        if (resourceUri.getRawQuery() == null) {
            return path;
        }

        return path + '?' + canonicalizeComponent(resourceUri.getRawQuery());
    }

    /**
     * Percent-decodes (once) a raw path or query. An encoded forward slash ({@code %2F} or {@code %2f}) stays encoded
     * and {@code +} is not treated as a space.
     */
    static String canonicalizeComponent(String raw) {
        if (raw == null) {
            return null;
        }

        StringBuilder result = new StringBuilder(raw.length());
        Matcher encodedSlash = ENCODED_SLASH.matcher(raw);
        int last = 0;
        while (encodedSlash.find()) {
            result.append(percentDecode(raw.substring(last, encodedSlash.start()))).append(encodedSlash.group());
            last = encodedSlash.end();
        }
        return result.append(percentDecode(raw.substring(last))).toString();
    }

    /**
     * Decodes every {@code %XX} sequence as UTF-8. Anything else, including invalid sequences, is left untouched.
     * Unlike {@link java.net.URLDecoder}, this does not turn {@code +} into a space.
     */
    private static String percentDecode(String value) {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream(value.length());
        int i = 0;
        while (i < value.length()) {
            char c = value.charAt(i);
            if (c == '%' && i + 2 < value.length()
                    && Character.digit(value.charAt(i + 1), 16) >= 0 && Character.digit(value.charAt(i + 2), 16) >= 0) {
                bytes.write(Character.digit(value.charAt(i + 1), 16) * 16 + Character.digit(value.charAt(i + 2), 16));
                i += 3;
            } else {
                int codePoint = value.codePointAt(i);
                byte[] encoded = new String(Character.toChars(codePoint)).getBytes(CHARSET);
                bytes.write(encoded, 0, encoded.length);
                i += Character.charCount(codePoint);
            }
        }
        return new String(bytes.toByteArray(), CHARSET);
    }

    private String toCanonicalizeHeaderName(String originalName) {
        return originalName == null ? null : originalName.toLowerCase(Locale.ENGLISH);
    }

    String toCanonicalizeHeaderValue(String originalValue) {

        if (originalValue == null) {
            return "";
        }

        return CANONICALIZE_HEADER_REGEXP.matcher(originalValue).replaceAll(" ").trim();
    }

    /*
     * For now V1HMAC is the only supported AuthorizationType so always use the same logic.
     */
    String createAuthenticationSignature(String dataToSign) {

        try {
            Mac sha256Hmac = Mac.getInstance(HMAC_ALGORITHM);
            SecretKeySpec secretKey = new SecretKeySpec(secretApiKey.getBytes(CHARSET), HMAC_ALGORITHM);
            sha256Hmac.init(secretKey);

            byte[] unencodedResult = sha256Hmac.doFinal(dataToSign.getBytes(CHARSET));
            return Base64.encodeBase64String(unencodedResult);

        } catch (NoSuchAlgorithmException e) {
            // should not happen, this hardcoded MAC is included by default
            throw new RuntimeException("No such HMAC algorithm " + HMAC_ALGORITHM, e);
        } catch (InvalidKeyException e) {
            throw new RuntimeException("Invalid HMAC key", e);
        }
    }
}
