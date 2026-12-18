package com.amazonaws.serverless.proxy.internal.jaxrs;

import com.amazonaws.serverless.proxy.internal.LambdaContainerHandler;
import com.amazonaws.serverless.proxy.model.AwsProxyRequest;
import com.amazonaws.serverless.proxy.internal.testutils.AwsProxyRequestBuilder;
import org.junit.jupiter.api.Test;

import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.PrivateKey;
import java.security.Principal;
import java.security.Signature;
import java.security.spec.ECGenParameterSpec;
import java.util.Arrays;
import java.util.Base64;
import java.util.concurrent.atomic.AtomicInteger;

import static com.amazonaws.serverless.proxy.internal.jaxrs.AwsProxySecurityContext.ALB_ACESS_TOKEN_HEADER;
import static com.amazonaws.serverless.proxy.internal.jaxrs.AwsProxySecurityContext.ALB_DATA_HEADER;
import static com.amazonaws.serverless.proxy.internal.jaxrs.AwsProxySecurityContext.ALB_IDENTITY_HEADER;
import static com.amazonaws.serverless.proxy.internal.jaxrs.AwsProxySecurityContext.AUTH_SCHEME_COGNITO_POOL;
import static com.amazonaws.serverless.proxy.internal.jaxrs.AwsProxySecurityContext.AUTH_SCHEME_CUSTOM;
import static org.junit.jupiter.api.Assertions.*;

public class AwsProxySecurityContextTest {
    private static final String CLAIM_KEY = "custom:claim";
    private static final String CLAIM_VALUE = "customClaimant";
    private static final String COGNITO_IDENTITY_ID = "us-east-2:123123123123";
    private static final AwsProxyRequest REQUEST_NO_AUTH = new AwsProxyRequestBuilder("/hello", "GET").build();
    private static final AwsProxyRequest ALB_REQUEST_NO_AUTH = new AwsProxyRequestBuilder("/hello", "GET").alb().build();
    private static final AwsProxyRequest REQUEST_COGNITO_USER_POOL = new AwsProxyRequestBuilder("/hello", "GET")
            .cognitoUserPool(COGNITO_IDENTITY_ID).claim(CLAIM_KEY, CLAIM_VALUE).build();
    private static final String KEY_ID = "1a2b3c4d-1234-5678-9abc-def012345678";
    private static final String TARGET_GROUP_ARN = "arn:aws:elasticloadbalancing:us-east-1:123456789012:targetgroup/lambda-target/d6190d154bc908a5";
    private static final String ALB_ARN = "arn:aws:elasticloadbalancing:us-east-1:123456789012:loadbalancer/app/my-alb/50dc6c495c0c9188";
    private static final long NOW_MS = 1_800_000_000_000L;
    private static final long NOW_S = NOW_MS / 1000L;
    private static final String ALB_SUB = "34380498-c021-708c-6f0e-830f68adb11d";
    private static final String OTHER_SUB = "e46844f8-6021-7052-ff35-fa3f0358aec4";
    private static final KeyPair ALB_KEY = newKeyPair();
    private static final KeyPair OTHER_KEY = newKeyPair();
    private static final AtomicInteger KEY_LOOKUPS = new AtomicInteger();
    private static final AlbOidcDataVerifier VERIFIER = new AlbOidcDataVerifier((partition, region, kid) -> {
        KEY_LOOKUPS.incrementAndGet();
        return "aws".equals(partition) && "us-east-1".equals(region) && KEY_ID.equals(kid) ? ALB_KEY.getPublic() : null;
    }, () -> NOW_MS);

    @Test
    void localVars_constructor_nullValues() {
        AwsProxySecurityContext context = new AwsProxySecurityContext(null, null);
        assertNull(context.getEvent());
        assertNull(context.getLambdaContext());
    }

    @Test
    void localVars_constructor_ValidRequest() {
        AwsProxySecurityContext context = new AwsProxySecurityContext(null, REQUEST_NO_AUTH);
        assertEquals(REQUEST_NO_AUTH, context.getEvent());
        assertNull(context.getLambdaContext());
    }

    @Test
    void alb_noAuth_expectEmptyScheme() {
        AwsProxySecurityContext context = new AwsProxySecurityContext(null, ALB_REQUEST_NO_AUTH);
        assertEquals(ALB_REQUEST_NO_AUTH, context.getEvent());
        assertNull(context.getLambdaContext());
        assertFalse(context.isSecure());
        assertNull(context.getAuthenticationScheme());
    }

    @Test
    void authScheme_getAuthenticationScheme_userPool() {
        AwsProxySecurityContext context = new AwsProxySecurityContext(null, REQUEST_COGNITO_USER_POOL);
        assertNotNull(context.getAuthenticationScheme());
        assertEquals(AUTH_SCHEME_COGNITO_POOL, context.getAuthenticationScheme());
    }

    @Test
    void authScheme_getPrincipal_userPool() {
        AwsProxySecurityContext context = new AwsProxySecurityContext(null, REQUEST_COGNITO_USER_POOL);
        assertEquals(AUTH_SCHEME_COGNITO_POOL, context.getAuthenticationScheme());
        assertEquals(COGNITO_IDENTITY_ID, context.getUserPrincipal().getName());
    }

    @Test
    void alb_unsignedHeadersOnly_notAuthenticated() {
        AwsProxyRequest request = new AwsProxyRequestBuilder("/hello", "GET")
                .alb()
                .header(ALB_ACESS_TOKEN_HEADER, "forged-token")
                .header(ALB_IDENTITY_HEADER, OTHER_SUB)
                .build();
        AwsProxySecurityContext context = new AwsProxySecurityContext(null, request, VERIFIER);
        assertFalse(context.isSecure());
        assertNull(context.getAuthenticationScheme());
        assertNull(context.getUserPrincipal().getName());
    }

    @Test
    void alb_forgedOidcData_notAuthenticated() {
        AwsProxyRequest request = new AwsProxyRequestBuilder("/hello", "GET")
                .alb()
                .header(ALB_ACESS_TOKEN_HEADER, "forged-token")
                .header(ALB_IDENTITY_HEADER, OTHER_SUB)
                .header(ALB_DATA_HEADER, "forged-data")
                .build();
        AwsProxySecurityContext context = new AwsProxySecurityContext(null, request, VERIFIER);
        assertFalse(context.isSecure());
        assertNull(context.getAuthenticationScheme());
        assertNull(context.getUserPrincipal().getName());
    }

    @Test
    void alb_tokenSignedByOtherKey_notAuthenticated() {
        AwsProxyRequest request = new AwsProxyRequestBuilder("/hello", "GET")
                .alb()
                .header(ALB_DATA_HEADER, token(newKeyPair().getPrivate(), OTHER_SUB))
                .build();
        AwsProxySecurityContext context = new AwsProxySecurityContext(null, request, VERIFIER);
        assertFalse(context.isSecure());
        assertNull(context.getUserPrincipal().getName());
    }

    @Test
    void alb_validOidcData_principalIsSubFromToken() {
        AwsProxyRequest request = new AwsProxyRequestBuilder("/hello", "GET")
                .alb()
                .header(ALB_ACESS_TOKEN_HEADER, "access-token")
                .header(ALB_IDENTITY_HEADER, OTHER_SUB)
                .header(ALB_DATA_HEADER, token(ALB_KEY.getPrivate(), ALB_SUB))
                .build();
        AwsProxySecurityContext context = new AwsProxySecurityContext(null, request, VERIFIER);
        assertTrue(context.isSecure());
        assertEquals(AUTH_SCHEME_CUSTOM, context.getAuthenticationScheme());
        assertEquals(ALB_SUB, context.getUserPrincipal().getName());
    }

    @Test
    void alb_clientHeadersBeforeAlbHeaders_usesAlbToken() {
        // ALB appends its headers after any the client sent
        AwsProxyRequest request = new AwsProxyRequestBuilder("/hello", "GET")
                .alb()
                .header(ALB_IDENTITY_HEADER, OTHER_SUB)
                .header(ALB_DATA_HEADER, "forged-data")
                .header(ALB_IDENTITY_HEADER, ALB_SUB)
                .header(ALB_DATA_HEADER, token(ALB_KEY.getPrivate(), ALB_SUB))
                .build();
        AwsProxySecurityContext context = new AwsProxySecurityContext(null, request, VERIFIER);
        assertTrue(context.isSecure());
        assertEquals(ALB_SUB, context.getUserPrincipal().getName());
    }

    @Test
    void alb_configuredAlbArn_rejectsOtherAlbInSameAccount() {
        AwsProxyRequest request = new AwsProxyRequestBuilder("/hello", "GET")
                .alb()
                .header(ALB_DATA_HEADER, token(ALB_KEY.getPrivate(), ALB_SUB))
                .build();
        String previous = LambdaContainerHandler.getContainerConfig().getAlbArn();
        try {
            LambdaContainerHandler.getContainerConfig().setAlbArn(
                    "arn:aws:elasticloadbalancing:us-east-1:123456789012:loadbalancer/app/other-alb/aaaaaaaaaaaaaaaa");
            assertFalse(new AwsProxySecurityContext(null, request, VERIFIER).isSecure());

            LambdaContainerHandler.getContainerConfig().setAlbArn(ALB_ARN);
            assertTrue(new AwsProxySecurityContext(null, request, VERIFIER).isSecure());
        } finally {
            LambdaContainerHandler.getContainerConfig().setAlbArn(previous);
        }
    }

    @Test
    void userPool_getClaims_retrieveCustomClaim() {
        AwsProxySecurityContext context = new AwsProxySecurityContext(null, REQUEST_COGNITO_USER_POOL);
        Principal userPrincipal = context.getUserPrincipal();
        assertNotNull(userPrincipal.getName());
        assertEquals(COGNITO_IDENTITY_ID, userPrincipal.getName());

        assertTrue(userPrincipal instanceof AwsProxySecurityContext.CognitoUserPoolPrincipal);
        assertNotNull(((AwsProxySecurityContext.CognitoUserPoolPrincipal)userPrincipal).getClaims().getClaim(CLAIM_KEY));
        assertEquals(CLAIM_VALUE, ((AwsProxySecurityContext.CognitoUserPoolPrincipal)userPrincipal).getClaims().getClaim(CLAIM_KEY));
    }

    @Test
    void verifier_validToken_returnsSub() {
        assertEquals(ALB_SUB, VERIFIER.verify(token(ALB_KEY.getPrivate(), ALB_SUB), TARGET_GROUP_ARN, null));
    }

    @Test
    void verifier_missingToken_returnsNull() {
        assertNull(VERIFIER.verify(null, TARGET_GROUP_ARN, null));
        assertNull(VERIFIER.verify("", TARGET_GROUP_ARN, null));
    }

    @Test
    void verifier_notAJwt_returnsNull() {
        assertNull(VERIFIER.verify("forged-data", TARGET_GROUP_ARN, null));
        assertNull(VERIFIER.verify("a.b", TARGET_GROUP_ARN, null));
        assertNull(VERIFIER.verify("!!!.@@@.###", TARGET_GROUP_ARN, null));
    }

    @Test
    void verifier_signedWithOtherKey_returnsNull() {
        assertNull(VERIFIER.verify(token(OTHER_KEY.getPrivate(), ALB_SUB), TARGET_GROUP_ARN, null));
    }

    @Test
    void verifier_tamperedPayload_returnsNull() {
        String[] parts = token(ALB_KEY.getPrivate(), ALB_SUB).split("\\.");
        String otherPayload = Base64.getUrlEncoder().encodeToString("{\"sub\":\"someone-else\"}".getBytes(StandardCharsets.UTF_8));
        assertNull(VERIFIER.verify(parts[0] + "." + otherPayload + "." + parts[2], TARGET_GROUP_ARN, null));
    }

    @Test
    void verifier_expiredToken_returnsNull() {
        assertNull(VERIFIER.verify(token(ALB_KEY.getPrivate(), "ES256", KEY_ID, ALB_ARN, NOW_S, ALB_SUB), TARGET_GROUP_ARN, null));
        assertNull(VERIFIER.verify(token(ALB_KEY.getPrivate(), "ES256", KEY_ID, ALB_ARN, NOW_S - 1, ALB_SUB), TARGET_GROUP_ARN, null));
    }

    @Test
    void verifier_missingExp_returnsNull() {
        String header = "{\"alg\":\"ES256\",\"kid\":\"" + KEY_ID + "\",\"signer\":\"" + ALB_ARN + "\"}";
        assertNull(VERIFIER.verify(sign(ALB_KEY.getPrivate(), header, "{\"sub\":\"" + ALB_SUB + "\"}"), TARGET_GROUP_ARN, null));
    }

    @Test
    void verifier_expInPayload_isUsedWhenNotInHeader() {
        String header = "{\"alg\":\"ES256\",\"kid\":\"" + KEY_ID + "\",\"signer\":\"" + ALB_ARN + "\"}";
        String payload = "{\"sub\":\"" + ALB_SUB + "\",\"exp\":" + (NOW_S + 60) + "}";
        assertEquals(ALB_SUB, VERIFIER.verify(sign(ALB_KEY.getPrivate(), header, payload), TARGET_GROUP_ARN, null));
    }

    @Test
    void verifier_missingSub_returnsNull() {
        assertNull(VERIFIER.verify(token(ALB_KEY.getPrivate(), null), TARGET_GROUP_ARN, null));
    }

    @Test
    void verifier_wrongAlg_returnsNull() {
        KEY_LOOKUPS.set(0);
        assertNull(VERIFIER.verify(token(ALB_KEY.getPrivate(), "none", KEY_ID, ALB_ARN, NOW_S + 60, ALB_SUB), TARGET_GROUP_ARN, null));
        assertNull(VERIFIER.verify(token(ALB_KEY.getPrivate(), "HS256", KEY_ID, ALB_ARN, NOW_S + 60, ALB_SUB), TARGET_GROUP_ARN, null));
        assertEquals(0, KEY_LOOKUPS.get());
    }

    @Test
    void verifier_signerInOtherAccount_returnsNullWithoutKeyLookup() {
        KEY_LOOKUPS.set(0);
        String otherAccountAlb = "arn:aws:elasticloadbalancing:us-east-1:999999999999:loadbalancer/app/attacker/1234567890abcdef";
        assertNull(VERIFIER.verify(token(ALB_KEY.getPrivate(), "ES256", KEY_ID, otherAccountAlb, NOW_S + 60, ALB_SUB), TARGET_GROUP_ARN, null));
        assertEquals(0, KEY_LOOKUPS.get());
    }

    @Test
    void verifier_signerInOtherRegion_returnsNull() {
        String otherRegionAlb = "arn:aws:elasticloadbalancing:us-west-2:123456789012:loadbalancer/app/my-alb/50dc6c495c0c9188";
        assertNull(VERIFIER.verify(token(ALB_KEY.getPrivate(), "ES256", KEY_ID, otherRegionAlb, NOW_S + 60, ALB_SUB), TARGET_GROUP_ARN, null));
    }

    @Test
    void verifier_signerNotALoadBalancer_returnsNull() {
        String notAnAlb = "arn:aws:iam::123456789012:role/something";
        assertNull(VERIFIER.verify(token(ALB_KEY.getPrivate(), "ES256", KEY_ID, notAnAlb, NOW_S + 60, ALB_SUB), TARGET_GROUP_ARN, null));
    }

    @Test
    void verifier_missingTargetGroup_returnsNull() {
        assertNull(VERIFIER.verify(token(ALB_KEY.getPrivate(), ALB_SUB), null, null));
    }

    @Test
    void verifier_configuredAlbArn_mustMatchExactly() {
        String token = token(ALB_KEY.getPrivate(), ALB_SUB);
        assertEquals(ALB_SUB, VERIFIER.verify(token, TARGET_GROUP_ARN, ALB_ARN));
        String otherAlbSameAccount = "arn:aws:elasticloadbalancing:us-east-1:123456789012:loadbalancer/app/other-alb/aaaaaaaaaaaaaaaa";
        assertNull(VERIFIER.verify(token, TARGET_GROUP_ARN, otherAlbSameAccount));
    }

    @Test
    void verifier_invalidKeyId_returnsNullWithoutKeyLookup() {
        KEY_LOOKUPS.set(0);
        assertNull(VERIFIER.verify(token(ALB_KEY.getPrivate(), "ES256", "../../evil", ALB_ARN, NOW_S + 60, ALB_SUB), TARGET_GROUP_ARN, null));
        assertNull(VERIFIER.verify(token(ALB_KEY.getPrivate(), "ES256", "a/b?c", ALB_ARN, NOW_S + 60, ALB_SUB), TARGET_GROUP_ARN, null));
        assertEquals(0, KEY_LOOKUPS.get());
    }

    @Test
    void verifier_unknownKeyId_returnsNull() {
        assertNull(VERIFIER.verify(token(ALB_KEY.getPrivate(), "ES256", "00000000-0000-0000-0000-000000000000", ALB_ARN, NOW_S + 60, ALB_SUB), TARGET_GROUP_ARN, null));
    }

    @Test
    void verifier_nonP256Key_returnsNull() throws Exception {
        KeyPairGenerator generator = KeyPairGenerator.getInstance("EC");
        generator.initialize(new ECGenParameterSpec("secp384r1"));
        KeyPair p384 = generator.generateKeyPair();
        AlbOidcDataVerifier p384Verifier = new AlbOidcDataVerifier((partition, region, kid) -> p384.getPublic(), () -> NOW_MS);
        assertNull(p384Verifier.verify(token(ALB_KEY.getPrivate(), ALB_SUB), TARGET_GROUP_ARN, null));
    }

    @Test
    void verifier_expAsNumericString_isAccepted() {
        String header = "{\"alg\":\"ES256\",\"kid\":\"" + KEY_ID + "\",\"signer\":\"" + ALB_ARN + "\",\"exp\":\"" + (NOW_S + 60) + "\"}";
        assertEquals(ALB_SUB, VERIFIER.verify(sign(ALB_KEY.getPrivate(), header, "{\"sub\":\"" + ALB_SUB + "\"}"), TARGET_GROUP_ARN, null));
        String expired = "{\"alg\":\"ES256\",\"kid\":\"" + KEY_ID + "\",\"signer\":\"" + ALB_ARN + "\",\"exp\":\"" + (NOW_S - 1) + "\"}";
        assertNull(VERIFIER.verify(sign(ALB_KEY.getPrivate(), expired, "{\"sub\":\"" + ALB_SUB + "\"}"), TARGET_GROUP_ARN, null));
        String notANumber = "{\"alg\":\"ES256\",\"kid\":\"" + KEY_ID + "\",\"signer\":\"" + ALB_ARN + "\",\"exp\":\"soon\"}";
        assertNull(VERIFIER.verify(sign(ALB_KEY.getPrivate(), notANumber, "{\"sub\":\"" + ALB_SUB + "\"}"), TARGET_GROUP_ARN, null));
    }

    @Test
    void keyProvider_cachesFoundKeys() {
        AtomicInteger downloads = new AtomicInteger();
        String pem = "-----BEGIN PUBLIC KEY-----\n" + Base64.getMimeEncoder().encodeToString(ALB_KEY.getPublic().getEncoded()) + "\n-----END PUBLIC KEY-----\n";
        AlbOidcDataVerifier.HttpPublicKeyProvider provider = new AlbOidcDataVerifier.HttpPublicKeyProvider(url -> {
            downloads.incrementAndGet();
            return pem;
        }, () -> NOW_MS);
        assertEquals(ALB_KEY.getPublic(), provider.getKey("aws", "us-east-1", KEY_ID));
        assertEquals(ALB_KEY.getPublic(), provider.getKey("aws", "us-east-1", KEY_ID));
        assertEquals(1, downloads.get());
    }

    @Test
    void keyProvider_cachesMissesForAShortTime() {
        AtomicInteger downloads = new AtomicInteger();
        long[] now = {NOW_MS};
        AlbOidcDataVerifier.HttpPublicKeyProvider provider = new AlbOidcDataVerifier.HttpPublicKeyProvider(url -> {
            downloads.incrementAndGet();
            throw new java.io.IOException("not found");
        }, () -> now[0]);
        assertNull(provider.getKey("aws", "us-east-1", KEY_ID));
        assertNull(provider.getKey("aws", "us-east-1", KEY_ID));
        assertEquals(1, downloads.get());

        now[0] += AlbOidcDataVerifier.HttpPublicKeyProvider.MISS_CACHE_MS;
        assertNull(provider.getKey("aws", "us-east-1", KEY_ID));
        assertEquals(2, downloads.get());
    }

    @Test
    void verifier_keyUrl_knownPartitions() {
        assertEquals("https://public-keys.auth.elb.eu-west-1.amazonaws.com/" + KEY_ID,
                AlbOidcDataVerifier.HttpPublicKeyProvider.keyUrl("aws", "eu-west-1", KEY_ID));
        assertEquals("https://s3-us-gov-west-1.amazonaws.com/aws-elb-public-keys-prod-us-gov-west-1/" + KEY_ID,
                AlbOidcDataVerifier.HttpPublicKeyProvider.keyUrl("aws-us-gov", "us-gov-west-1", KEY_ID));
        assertEquals("https://aws-elb-public-keys-prod-cn-north-1.s3.cn-north-1.amazonaws.com.cn/" + KEY_ID,
                AlbOidcDataVerifier.HttpPublicKeyProvider.keyUrl("aws-cn", "cn-north-1", KEY_ID));
        assertEquals("https://aws-elb-public-keys-prod-cn-northwest-1.s3.cn-northwest-1.amazonaws.com.cn/" + KEY_ID,
                AlbOidcDataVerifier.HttpPublicKeyProvider.keyUrl("aws-cn", "cn-northwest-1", KEY_ID));
        assertNull(AlbOidcDataVerifier.HttpPublicKeyProvider.keyUrl("aws-iso", "us-iso-east-1", KEY_ID));
    }

    @Test
    void verifier_parsePemPublicKey_roundTrip() throws Exception {
        String pem = "-----BEGIN PUBLIC KEY-----\n"
                + Base64.getMimeEncoder().encodeToString(ALB_KEY.getPublic().getEncoded())
                + "\n-----END PUBLIC KEY-----\n";
        assertEquals(ALB_KEY.getPublic(), AlbOidcDataVerifier.parsePemPublicKey(pem));
    }

    //-------------------------------------------------------------
    // Helpers - build tokens shaped like the x-amzn-oidc-data header ALB sends
    //-------------------------------------------------------------

    private static KeyPair newKeyPair() {
        try {
            KeyPairGenerator generator = KeyPairGenerator.getInstance("EC");
            generator.initialize(new ECGenParameterSpec("secp256r1"));
            return generator.generateKeyPair();
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }

    private static String token(PrivateKey key, String alg, String kid, String signer, long exp, String sub) {
        String header = "{\"alg\":\"" + alg + "\",\"kid\":\"" + kid + "\",\"signer\":\"" + signer
                + "\",\"iss\":\"https://cognito-idp.us-east-1.amazonaws.com/us-east-1_example\",\"client\":\"client-id\",\"exp\":" + exp + "}";
        String payload = sub == null ? "{\"email\":\"user@example.com\"}" : "{\"sub\":\"" + sub + "\",\"email\":\"user@example.com\"}";
        return sign(key, header, payload);
    }

    private static String token(PrivateKey key, String sub) {
        return token(key, "ES256", KEY_ID, ALB_ARN, NOW_S + 60, sub);
    }

    private static String sign(PrivateKey key, String headerJson, String payloadJson) {
        try {
            // ALB uses base64url with padding
            Base64.Encoder encoder = Base64.getUrlEncoder();
            String signingInput = encoder.encodeToString(headerJson.getBytes(StandardCharsets.UTF_8)) + "."
                    + encoder.encodeToString(payloadJson.getBytes(StandardCharsets.UTF_8));
            Signature signer = Signature.getInstance("SHA256withECDSA");
            signer.initSign(key);
            signer.update(signingInput.getBytes(StandardCharsets.US_ASCII));
            return signingInput + "." + encoder.encodeToString(derToRaw(signer.sign()));
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }

    /**
     * Converts a DER encoded ECDSA signature to the raw R || S format used by JWTs.
     */
    private static byte[] derToRaw(byte[] der) {
        int offset = 2;
        int rLength = der[offset + 1];
        BigInteger r = new BigInteger(1, Arrays.copyOfRange(der, offset + 2, offset + 2 + rLength));
        offset = offset + 2 + rLength;
        int sLength = der[offset + 1];
        BigInteger s = new BigInteger(1, Arrays.copyOfRange(der, offset + 2, offset + 2 + sLength));
        byte[] raw = new byte[64];
        copyUnsigned(r, raw, 0);
        copyUnsigned(s, raw, 32);
        return raw;
    }

    private static void copyUnsigned(BigInteger value, byte[] target, int offset) {
        byte[] bytes = value.toByteArray();
        int start = bytes.length > 32 ? bytes.length - 32 : 0;
        int length = bytes.length - start;
        System.arraycopy(bytes, start, target, offset + 32 - length, length);
    }
}
