/*
 * Copyright 2026 Amazon.com, Inc. or its affiliates. All Rights Reserved.
 *
 * Licensed under the Apache License, Version 2.0 (the "License"). You may not use this file except in compliance
 * with the License. A copy of the License is located at
 *
 * http://aws.amazon.com/apache2.0/
 *
 * or in the "license" file accompanying this file. This file is distributed on an "AS IS" BASIS, WITHOUT WARRANTIES
 * OR CONDITIONS OF ANY KIND, either express or implied. See the License for the specific language governing permissions
 * and limitations under the License.
 */
package com.amazonaws.serverless.proxy.internal.jaxrs;

import com.amazonaws.serverless.proxy.internal.LambdaContainerHandler;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.math.BigInteger;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.security.KeyFactory;
import java.security.PublicKey;
import java.security.Signature;
import java.security.interfaces.ECPublicKey;
import java.security.spec.X509EncodedKeySpec;
import java.util.Arrays;
import java.util.Base64;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.LongSupplier;
import java.util.regex.Pattern;

/**
 * Verifies the signed <code>x-amzn-oidc-data</code> header that an Application Load Balancer adds to requests after
 * it authenticates a user. Only the subject from a verified token should be trusted: the
 * <code>x-amzn-oidc-identity</code> and <code>x-amzn-oidc-accesstoken</code> headers are unsigned and can be sent by
 * any client.
 *
 * A token is accepted only if:
 * <ul>
 *     <li>it is an ES256 JWT signed with the ALB public key named by its <code>kid</code>,</li>
 *     <li>its <code>signer</code> is an ALB in the same partition, region and account as the target group that invoked
 *     the function (or exactly matches {@link com.amazonaws.serverless.proxy.model.ContainerConfig#getAlbArn()}
 *     when configured),</li>
 *     <li>it has not expired, and</li>
 *     <li>it contains a <code>sub</code> claim.</li>
 * </ul>
 *
 * See https://docs.aws.amazon.com/elasticloadbalancing/latest/application/listener-authenticate-users.html
 */
class AlbOidcDataVerifier {

    /**
     * Looks up an ALB public key. Implementations return null when the key cannot be found.
     */
    @FunctionalInterface
    interface PublicKeyProvider {
        PublicKey getKey(String partition, String region, String keyId);
    }

    private static final Logger log = LoggerFactory.getLogger(AlbOidcDataVerifier.class);

    private static final Pattern KEY_ID_PATTERN = Pattern.compile("^[A-Za-z0-9-]{1,128}$");
    private static final Pattern REGION_PATTERN = Pattern.compile("^[a-z0-9-]{1,32}$");
    private static final String EXPECTED_ALG = "ES256";
    private static final int ES256_SIGNATURE_LENGTH = 64;
    private static final int P256_FIELD_SIZE = 256;

    private static final AlbOidcDataVerifier DEFAULT = new AlbOidcDataVerifier(new HttpPublicKeyProvider(), System::currentTimeMillis);

    private final PublicKeyProvider keyProvider;
    private final LongSupplier clock;

    AlbOidcDataVerifier(PublicKeyProvider keyProvider, LongSupplier currentTimeMillis) {
        this.keyProvider = keyProvider;
        this.clock = currentTimeMillis;
    }

    static AlbOidcDataVerifier getDefault() {
        return DEFAULT;
    }

    /**
     * Verifies an <code>x-amzn-oidc-data</code> token.
     *
     * @param token The value of the x-amzn-oidc-data header
     * @param targetGroupArn The ARN of the target group that invoked the function, from the ALB event
     * @param expectedAlbArn If not null, the token signer must be exactly this ALB ARN
     * @return The verified <code>sub</code> claim, or null if the token is missing or not valid
     */
    String verify(String token, String targetGroupArn, String expectedAlbArn) {
        if (token == null || token.isEmpty()) {
            return null;
        }
        try {
            return verifyOrThrow(token.trim(), targetGroupArn, expectedAlbArn);
        } catch (InvalidTokenException e) {
            log.debug("Ignoring ALB x-amzn-oidc-data header: {}", e.getMessage());
            return null;
        } catch (Exception e) {
            log.debug("Ignoring ALB x-amzn-oidc-data header: could not verify token ({})", e.getClass().getSimpleName());
            return null;
        }
    }

    private String verifyOrThrow(String token, String targetGroupArn, String expectedAlbArn) throws Exception {
        String[] parts = token.split("\\.", -1);
        if (parts.length != 3) {
            throw new InvalidTokenException("token is not a JWT");
        }

        Map<String, Object> header = parseJson(base64UrlDecode(parts[0]));
        Map<String, Object> payload = parseJson(base64UrlDecode(parts[1]));
        byte[] signature = base64UrlDecode(parts[2]);

        if (!EXPECTED_ALG.equals(header.get("alg"))) {
            throw new InvalidTokenException("unexpected alg");
        }

        // reject tokens from other accounts or regions before making any network call
        String signer = asString(header.get("signer"));
        Arn targetGroup = Arn.parse(targetGroupArn);
        Arn signerArn = Arn.parse(signer);
        if (targetGroup == null || signerArn == null) {
            throw new InvalidTokenException("missing or invalid signer or target group ARN");
        }
        if (expectedAlbArn != null && !expectedAlbArn.isEmpty()) {
            if (!expectedAlbArn.equals(signer)) {
                throw new InvalidTokenException("signer does not match the configured ALB ARN");
            }
        } else if (!signerArn.isLoadBalancer() || !signerArn.sameLocation(targetGroup)) {
            throw new InvalidTokenException("signer is not an ALB in the same account and region as the target group");
        }

        String keyId = asString(header.get("kid"));
        if (keyId == null || !KEY_ID_PATTERN.matcher(keyId).matches()) {
            throw new InvalidTokenException("missing or invalid kid");
        }
        if (!REGION_PATTERN.matcher(targetGroup.region).matches()) {
            throw new InvalidTokenException("invalid region");
        }

        PublicKey key = keyProvider.getKey(targetGroup.partition, targetGroup.region, keyId);
        if (key == null) {
            throw new InvalidTokenException("ALB public key not found");
        }
        if (!(key instanceof ECPublicKey) || ((ECPublicKey) key).getParams().getCurve().getField().getFieldSize() != P256_FIELD_SIZE) {
            throw new InvalidTokenException("ALB public key is not a P-256 key");
        }

        if (signature.length != ES256_SIGNATURE_LENGTH) {
            throw new InvalidTokenException("invalid signature length");
        }
        // 1.x supports Java 8, which does not have SHA256withECDSAinP1363Format, so convert the signature to DER
        Signature verifier = Signature.getInstance("SHA256withECDSA");
        verifier.initVerify(key);
        verifier.update((parts[0] + "." + parts[1]).getBytes(StandardCharsets.US_ASCII));
        if (!verifier.verify(rawToDer(signature))) {
            throw new InvalidTokenException("invalid signature");
        }

        // ALB puts exp in the JWT header. Fall back to the payload in case that changes.
        Object exp = header.containsKey("exp") ? header.get("exp") : payload.get("exp");
        long expSeconds;
        if (exp instanceof Number) {
            expSeconds = ((Number) exp).longValue();
        } else if (exp instanceof String && ((String) exp).matches("\\d{1,18}")) {
            expSeconds = Long.parseLong((String) exp);
        } else {
            throw new InvalidTokenException("missing exp");
        }
        if (clock.getAsLong() / 1000L >= expSeconds) {
            throw new InvalidTokenException("token expired");
        }

        String sub = asString(payload.get("sub"));
        if (sub == null || sub.isEmpty()) {
            throw new InvalidTokenException("missing sub");
        }
        return sub;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> parseJson(byte[] json) throws InvalidTokenException {
        Object value;
        try {
            value = LambdaContainerHandler.getObjectMapper().readValue(json, Map.class);
        } catch (Exception e) {
            throw new InvalidTokenException("token is not valid JSON");
        }
        if (value == null) {
            throw new InvalidTokenException("token is not valid JSON");
        }
        return (Map<String, Object>) value;
    }

    private static String asString(Object value) {
        return value instanceof String ? (String) value : null;
    }

    private static byte[] base64UrlDecode(String value) throws InvalidTokenException {
        try {
            // ALB tokens include base64 padding, which the URL decoder accepts
            return Base64.getUrlDecoder().decode(value);
        } catch (IllegalArgumentException e) {
            throw new InvalidTokenException("token is not base64url encoded");
        }
    }

    /**
     * JWT ES256 signatures are the raw R and S values (32 bytes each). Java expects a DER encoded sequence.
     */
    static byte[] rawToDer(byte[] raw) {
        int half = raw.length / 2;
        byte[] r = new BigInteger(1, Arrays.copyOfRange(raw, 0, half)).toByteArray();
        byte[] s = new BigInteger(1, Arrays.copyOfRange(raw, half, raw.length)).toByteArray();

        ByteArrayOutputStream out = new ByteArrayOutputStream();
        int length = 2 + r.length + 2 + s.length;
        out.write(0x30);
        out.write(length);
        out.write(0x02);
        out.write(r.length);
        out.write(r, 0, r.length);
        out.write(0x02);
        out.write(s.length);
        out.write(s, 0, s.length);
        return out.toByteArray();
    }

    static PublicKey parsePemPublicKey(String pem) throws Exception {
        String base64 = pem
                .replace("-----BEGIN PUBLIC KEY-----", "")
                .replace("-----END PUBLIC KEY-----", "")
                .replaceAll("\\s", "");
        byte[] der = Base64.getDecoder().decode(base64);
        return KeyFactory.getInstance("EC").generatePublic(new X509EncodedKeySpec(der));
    }

    private static class InvalidTokenException extends Exception {
        InvalidTokenException(String message) {
            super(message);
        }
    }

    /**
     * The parts of an ARN we compare: arn:partition:service:region:account:resource
     */
    static final class Arn {
        final String partition;
        final String service;
        final String region;
        final String account;
        final String resource;

        private Arn(String partition, String service, String region, String account, String resource) {
            this.partition = partition;
            this.service = service;
            this.region = region;
            this.account = account;
            this.resource = resource;
        }

        static Arn parse(String arn) {
            if (arn == null) {
                return null;
            }
            String[] parts = arn.split(":", 6);
            if (parts.length != 6 || !"arn".equals(parts[0])) {
                return null;
            }
            for (String part : parts) {
                if (part.isEmpty()) {
                    return null;
                }
            }
            return new Arn(parts[1], parts[2], parts[3], parts[4], parts[5]);
        }

        boolean isLoadBalancer() {
            return "elasticloadbalancing".equals(service) && resource.startsWith("loadbalancer/app/");
        }

        boolean sameLocation(Arn other) {
            return "elasticloadbalancing".equals(other.service)
                    && partition.equals(other.partition)
                    && region.equals(other.region)
                    && account.equals(other.account);
        }
    }

    /**
     * Downloads ALB public keys from the regional ELB public key endpoint and caches them. Failed lookups are also
     * cached for a short time, so repeated requests for a missing key do not each make a network call.
     */
    static class HttpPublicKeyProvider implements PublicKeyProvider {
        private static final int TIMEOUT_MS = 2000;
        private static final int MAX_KEY_BYTES = 4096;
        private static final int MAX_CACHED_KEYS = 32;
        static final long MISS_CACHE_MS = 2 * 60 * 1000L;

        @FunctionalInterface
        interface KeyDownloader {
            String download(String url) throws Exception;
        }

        private final Map<String, PublicKey> cache = lruMap();
        private final Map<String, Long> missesUntil = lruMap();
        // log the first key problem as a warning so it is visible, and later ones at debug so clients cannot flood logs
        private final AtomicBoolean warned = new AtomicBoolean();
        private final KeyDownloader downloader;
        private final LongSupplier clock;

        HttpPublicKeyProvider() {
            this(HttpPublicKeyProvider::download, System::currentTimeMillis);
        }

        HttpPublicKeyProvider(KeyDownloader downloader, LongSupplier currentTimeMillis) {
            this.downloader = downloader;
            this.clock = currentTimeMillis;
        }

        @Override
        public PublicKey getKey(String partition, String region, String keyId) {
            String url = keyUrl(partition, region, keyId);
            if (url == null) {
                logKeyProblem("No known ALB public key endpoint for partition {} region {}", partition, region);
                return null;
            }
            PublicKey cached = cache.get(url);
            if (cached != null) {
                return cached;
            }
            Long missUntil = missesUntil.get(url);
            if (missUntil != null && clock.getAsLong() < missUntil) {
                return null;
            }
            try {
                PublicKey key = parsePemPublicKey(downloader.download(url));
                cache.put(url, key);
                missesUntil.remove(url);
                return key;
            } catch (Exception e) {
                missesUntil.put(url, clock.getAsLong() + MISS_CACHE_MS);
                logKeyProblem("Could not get ALB public key from {} ({})", url, e.getClass().getSimpleName());
                return null;
            }
        }

        private void logKeyProblem(String message, Object first, Object second) {
            if (warned.compareAndSet(false, true)) {
                log.warn(message, first, second);
            } else {
                log.debug(message, first, second);
            }
        }

        private static <V> Map<String, V> lruMap() {
            return Collections.synchronizedMap(new LinkedHashMap<String, V>(16, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<String, V> eldest) {
                    return size() > MAX_CACHED_KEYS;
                }
            });
        }

        static String keyUrl(String partition, String region, String keyId) {
            if ("aws".equals(partition)) {
                return "https://public-keys.auth.elb." + region + ".amazonaws.com/" + keyId;
            }
            if ("aws-us-gov".equals(partition) && ("us-gov-west-1".equals(region) || "us-gov-east-1".equals(region))) {
                return "https://s3-" + region + ".amazonaws.com/aws-elb-public-keys-prod-" + region + "/" + keyId;
            }
            if ("aws-cn".equals(partition) && ("cn-north-1".equals(region) || "cn-northwest-1".equals(region))) {
                return "https://aws-elb-public-keys-prod-" + region + ".s3." + region + ".amazonaws.com.cn/" + keyId;
            }
            return null;
        }

        private static String download(String url) throws Exception {
            HttpURLConnection connection = (HttpURLConnection) new URL(url).openConnection();
            connection.setConnectTimeout(TIMEOUT_MS);
            connection.setReadTimeout(TIMEOUT_MS);
            connection.setInstanceFollowRedirects(false);
            try {
                if (connection.getResponseCode() != HttpURLConnection.HTTP_OK) {
                    throw new IllegalStateException("HTTP " + connection.getResponseCode());
                }
                try (InputStream in = connection.getInputStream()) {
                    ByteArrayOutputStream out = new ByteArrayOutputStream();
                    byte[] buffer = new byte[1024];
                    int read;
                    while ((read = in.read(buffer)) != -1) {
                        out.write(buffer, 0, read);
                        if (out.size() > MAX_KEY_BYTES) {
                            throw new IllegalStateException("key too large");
                        }
                    }
                    return new String(out.toByteArray(), StandardCharsets.US_ASCII);
                }
            } finally {
                connection.disconnect();
            }
        }
    }
}
