/*
 * Copyright 2016 Amazon.com, Inc. or its affiliates. All Rights Reserved.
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
import com.amazonaws.serverless.proxy.model.AwsProxyRequest;
import com.amazonaws.serverless.proxy.model.CognitoAuthorizerClaims;
import com.amazonaws.serverless.proxy.model.RequestSource;
import com.amazonaws.services.lambda.runtime.Context;

import javax.ws.rs.core.SecurityContext;

import java.security.Principal;

/**
 * default implementation of the <code>SecurityContext</code> object. This class supports 3 API Gateway's authorization methods:
 * AWS_IAM, CUSTOM_AUTHORIZER, and COGNITO_USER_POOL (oidc). The Principal returned by the object depends on the authorization
 * model:
 *  * AWS_IAM: User ARN
 *  * CUSTOM_AUTHORIZER: Custom user principal
 *  * COGNITO_USER_POOL: Cognito identity id
 *
 * For ALB requests, the user is only treated as authenticated when the signed <code>x-amzn-oidc-data</code> header is
 * valid (see {@link AlbOidcDataVerifier}). The Principal is the <code>sub</code> claim from that token. The unsigned
 * <code>x-amzn-oidc-identity</code> and <code>x-amzn-oidc-accesstoken</code> headers are not used for authentication.
 */
public class AwsProxySecurityContext
        implements SecurityContext {

    //-------------------------------------------------------------
    // Constants - Package
    //-------------------------------------------------------------

    static final String AUTH_SCHEME_CUSTOM = "CUSTOM_AUTHORIZER";
    static final String AUTH_SCHEME_COGNITO_POOL = "COGNITO_USER_POOL";
    static final String AUTH_SCHEME_AWS_IAM = "AWS_IAM";

    static final String ALB_ACESS_TOKEN_HEADER = "x-amzn-oidc-accesstoken";
    static final String ALB_IDENTITY_HEADER = "x-amzn-oidc-identity";
    static final String ALB_DATA_HEADER = "x-amzn-oidc-data";


    //-------------------------------------------------------------
    // Variables - Private
    //-------------------------------------------------------------

    private Context lambdaContext;
    private AwsProxyRequest event;
    private final AlbOidcDataVerifier albVerifier;
    private boolean albSubjectResolved;
    private String albSubject;


    public Context getLambdaContext() {
        return lambdaContext;
    }


    public AwsProxyRequest getEvent() {
        return event;
    }

    //-------------------------------------------------------------
    // Constructors
    //-------------------------------------------------------------

    public AwsProxySecurityContext(final Context lambdaContext, final AwsProxyRequest event) {
        this(lambdaContext, event, AlbOidcDataVerifier.getDefault());
    }

    AwsProxySecurityContext(final Context lambdaContext, final AwsProxyRequest event, final AlbOidcDataVerifier albVerifier) {
        this.lambdaContext = lambdaContext;
        this.event = event;
        this.albVerifier = albVerifier;
    }


    //-------------------------------------------------------------
    // Implementation - SecurityContext
    //-------------------------------------------------------------

    @Override
    public Principal getUserPrincipal() {
        if (getAuthenticationScheme() == null) {
            return () -> null;
        }

        if (getAuthenticationScheme().equals(AUTH_SCHEME_CUSTOM) || getAuthenticationScheme().equals(AUTH_SCHEME_AWS_IAM)) {
            return () -> {
                if (getAuthenticationScheme().equals(AUTH_SCHEME_CUSTOM)) {
                    switch (event.getRequestSource()) {
                    case API_GATEWAY:
                        return event.getRequestContext().getAuthorizer().getPrincipalId();
                    case ALB:
                        return getAlbSubject();
                    }
                } else if (getAuthenticationScheme().equals(AUTH_SCHEME_AWS_IAM)) {
                    // if we received credentials from Cognito Federated Identities then we return the identity id
                    if (event.getRequestContext().getIdentity().getCognitoIdentityId() != null) {
                        return event.getRequestContext().getIdentity().getCognitoIdentityId();
                    } else { // otherwise the user arn from the credentials
                        return event.getRequestContext().getIdentity().getUserArn();
                    }
                }

                // return null if we couldn't find a valid scheme
                return null;
            };
        }

        if (getAuthenticationScheme().equals(AUTH_SCHEME_COGNITO_POOL)) {
            return new CognitoUserPoolPrincipal(event.getRequestContext().getAuthorizer().getClaims());
        }

        throw new RuntimeException("Cannot recognize authorization scheme in event");
    }


    @Override
    public boolean isUserInRole(String role) {
        return (role.equals(event.getRequestContext().getIdentity().getUserArn()));
    }


    @Override
    public boolean isSecure() {
        return getAuthenticationScheme() != null;
    }


    @Override
    public String getAuthenticationScheme() {
        switch (event.getRequestSource()) {
        case API_GATEWAY:
            if (event.getRequestContext().getAuthorizer() != null && event.getRequestContext().getAuthorizer().getClaims() != null
                && event.getRequestContext().getAuthorizer().getClaims().getSubject() != null) {
                return AUTH_SCHEME_COGNITO_POOL;
            } else if (event.getRequestContext().getAuthorizer() != null) {
                return AUTH_SCHEME_CUSTOM;
            } else if (event.getRequestContext().getIdentity().getAccessKey() != null) {
                return AUTH_SCHEME_AWS_IAM;
            } else {
                return null;
            }
        case ALB:
            if (getAlbSubject() != null) {
                return AUTH_SCHEME_CUSTOM;
            }
        }
        return null;
    }


    /**
     * Returns the subject from the verified x-amzn-oidc-data header, or null if the header is missing or not valid.
     * ALB adds its header after any value sent by the client, so the last value is used.
     */
    private String getAlbSubject() {
        if (!albSubjectResolved) {
            albSubjectResolved = true;
            String token = event.getMultiValueHeaders() == null ? null : event.getMultiValueHeaders().getLast(ALB_DATA_HEADER);
            String targetGroupArn = event.getRequestContext() == null || event.getRequestContext().getElb() == null
                    ? null : event.getRequestContext().getElb().getTargetGroupArn();
            albSubject = albVerifier.verify(token, targetGroupArn, LambdaContainerHandler.getContainerConfig().getAlbArn());
        }
        return albSubject;
    }


    /**
     * Custom object for request authorized with a Cognito User Pool authorizer. By casting the Principal
     * object to this you can extract the Claims object included in the token.
     */
    public static class CognitoUserPoolPrincipal implements Principal {

        private CognitoAuthorizerClaims claims;

        CognitoUserPoolPrincipal(CognitoAuthorizerClaims c) {
            claims = c;
        }

        @Override
        public String getName() {
            return claims.getSubject();
        }

        public CognitoAuthorizerClaims getClaims() {
            return claims;
        }
    }
}
