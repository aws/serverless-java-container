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
package com.amazonaws.serverless.proxy.jersey;

import com.amazonaws.serverless.proxy.internal.LambdaContainerHandler;
import com.amazonaws.serverless.proxy.internal.testutils.AwsProxyRequestBuilder;
import com.amazonaws.serverless.proxy.internal.testutils.MockLambdaContext;
import com.amazonaws.serverless.proxy.model.AwsProxyRequest;
import com.amazonaws.serverless.proxy.model.AwsProxyResponse;
import org.glassfish.jersey.server.ResourceConfig;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

import jakarta.servlet.Filter;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.ServletRequest;
import jakarta.servlet.ServletResponse;
import jakarta.servlet.http.Cookie;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.ws.rs.CookieParam;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.core.Context;
import jakarta.ws.rs.core.HttpHeaders;
import jakarta.ws.rs.core.MediaType;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * A request can carry more than one Cookie header: HTTP/2 clients may split cookies across several, and an ALB target
 * group with multi-value headers enabled passes each one to the function. Servlet filters and JAX-RS resources must
 * agree on the cookies a request carries. <code>getCookies()</code> used to read only the first Cookie header while
 * <code>@CookieParam</code> read all of them, with the last header winning, so a filter could authorize one tenant
 * while the resource served another.
 */
public class JerseyCookieHeadersTest {
    private static final String TENANT_COOKIE = "tenant";
    private static final String ALLOWED_TENANT = "tenant-a";
    private static final String OTHER_TENANT = "tenant-b";
    private static final String FORBIDDEN_BODY = "FORBIDDEN";
    private static final String COOKIE_NAMES_ATTRIBUTE = "com.amazonaws.serverless.jersey.test.cookieNames";

    private static final AtomicInteger RESOURCE_INVOCATIONS = new AtomicInteger(0);

    private final MockLambdaContext lambdaContext = new MockLambdaContext();

    // the event types that carry multi-value headers
    public static Collection<Object> data() {
        return Arrays.asList(new Object[]{"API_GW", "ALB"});
    }

    @BeforeEach
    void resetInvocations() {
        RESOURCE_INVOCATIONS.set(0);
    }

    @MethodSource("data")
    @ParameterizedTest
    void everyTenantCookieFilter_otherTenantInSecondHeader_denied(String reqType) {
        AwsProxyResponse resp = get(reqType, "/cookies/tenant", new EveryTenantCookieFilter(),
                TENANT_COOKIE + "=" + ALLOWED_TENANT, TENANT_COOKIE + "=" + OTHER_TENANT);

        assertEquals(403, resp.getStatusCode());
        assertEquals(FORBIDDEN_BODY, resp.getBody());
        assertEquals(0, RESOURCE_INVOCATIONS.get());
    }

    @MethodSource("data")
    @ParameterizedTest
    void firstTenantCookieFilter_otherTenantInSecondHeader_resourceSeesAuthorizedTenant(String reqType) {
        AwsProxyResponse resp = get(reqType, "/cookies/tenant", new FirstTenantCookieFilter(),
                TENANT_COOKIE + "=" + ALLOWED_TENANT, TENANT_COOKIE + "=" + OTHER_TENANT);

        assertEquals(200, resp.getStatusCode());
        assertEquals(ALLOWED_TENANT, resp.getBody());
    }

    @MethodSource("data")
    @ParameterizedTest
    void firstTenantCookieFilter_otherTenantInFirstHeader_denied(String reqType) {
        AwsProxyResponse resp = get(reqType, "/cookies/tenant", new FirstTenantCookieFilter(),
                TENANT_COOKIE + "=" + OTHER_TENANT, TENANT_COOKIE + "=" + ALLOWED_TENANT);

        assertEquals(403, resp.getStatusCode());
        assertEquals(0, RESOURCE_INVOCATIONS.get());
    }

    /** The legitimate case: cookies split across headers reach both the filter and the resource. */
    @MethodSource("data")
    @ParameterizedTest
    void cookiesSplitAcrossHeaders_filterAndResourceSeeAllCookies(String reqType) {
        AwsProxyResponse resp = get(reqType, "/cookies/all", new CookieNamesFilter(),
                "session=abc; theme=dark", TENANT_COOKIE + "=" + ALLOWED_TENANT);

        assertEquals(200, resp.getStatusCode());
        assertEquals("filter=session,theme,tenant;resource=abc,dark," + ALLOWED_TENANT, resp.getBody());
    }

    @MethodSource("data")
    @ParameterizedTest
    void singleCookieHeader_filterAndResourceSeeAllCookies(String reqType) {
        AwsProxyResponse resp = get(reqType, "/cookies/all", new CookieNamesFilter(),
                "session=abc; theme=dark; " + TENANT_COOKIE + "=" + ALLOWED_TENANT);

        assertEquals(200, resp.getStatusCode());
        assertEquals("filter=session,theme,tenant;resource=abc,dark," + ALLOWED_TENANT, resp.getBody());
    }

    private AwsProxyResponse get(String reqType, String path, Filter filter, String... cookieHeaders) {
        JerseyLambdaContainerHandler<AwsProxyRequest, AwsProxyResponse> handler =
                JerseyLambdaContainerHandler.getAwsProxyHandler(new ResourceConfig().register(CookieResource.class));
        handler.onStartup(ctx -> ctx.addFilter("cookies", filter).addMappingForUrlPatterns(null, true, "/*"));

        AwsProxyRequestBuilder request = new AwsProxyRequestBuilder(path, "GET");
        for (String cookieHeader : cookieHeaders) {
            request.header(HttpHeaders.COOKIE, cookieHeader);
        }
        InputStream event = "ALB".equals(reqType) ? request.alb().buildStream() : request.buildStream();

        ByteArrayOutputStream output = new ByteArrayOutputStream();
        try {
            handler.proxyStream(event, output, lambdaContext);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        return LambdaContainerHandler.getObjectMapper().readValue(output.toByteArray(), AwsProxyResponse.class);
    }

    private static List<String> tenantCookies(ServletRequest request) {
        List<String> tenants = new ArrayList<>();
        Cookie[] cookies = ((HttpServletRequest) request).getCookies();
        if (cookies != null) {
            for (Cookie cookie : cookies) {
                if (TENANT_COOKIE.equals(cookie.getName())) {
                    tenants.add(cookie.getValue());
                }
            }
        }
        return tenants;
    }

    private static void deny(ServletResponse response) throws IOException {
        HttpServletResponse httpResponse = (HttpServletResponse) response;
        httpResponse.setStatus(403);
        httpResponse.setContentType(MediaType.TEXT_PLAIN);
        httpResponse.getWriter().write(FORBIDDEN_BODY);
    }

    @Path("/cookies")
    public static class CookieResource {
        @GET
        @Path("/tenant")
        @Produces(MediaType.TEXT_PLAIN)
        public String tenant(@CookieParam(TENANT_COOKIE) String tenant) {
            RESOURCE_INVOCATIONS.incrementAndGet();
            return tenant;
        }

        @GET
        @Path("/all")
        @Produces(MediaType.TEXT_PLAIN)
        public String all(@CookieParam("session") String session, @CookieParam("theme") String theme,
                          @CookieParam(TENANT_COOKIE) String tenant, @Context HttpServletRequest request) {
            RESOURCE_INVOCATIONS.incrementAndGet();
            return "filter=" + request.getAttribute(COOKIE_NAMES_ATTRIBUTE)
                    + ";resource=" + session + "," + theme + "," + tenant;
        }
    }

    /** Lets the request through only if every tenant cookie names the tenant the caller may access. */
    private static class EveryTenantCookieFilter implements Filter {
        @Override
        public void doFilter(ServletRequest request, ServletResponse response, FilterChain chain)
                throws IOException, ServletException {
            List<String> tenants = tenantCookies(request);
            if (tenants.isEmpty() || !tenants.stream().allMatch(ALLOWED_TENANT::equals)) {
                deny(response);
                return;
            }
            chain.doFilter(request, response);
        }
    }

    /** Authorizes the first tenant cookie, the way a lookup that stops at the first match does. */
    private static class FirstTenantCookieFilter implements Filter {
        @Override
        public void doFilter(ServletRequest request, ServletResponse response, FilterChain chain)
                throws IOException, ServletException {
            List<String> tenants = tenantCookies(request);
            if (tenants.isEmpty() || !ALLOWED_TENANT.equals(tenants.get(0))) {
                deny(response);
                return;
            }
            chain.doFilter(request, response);
        }
    }

    /** Records the names of the cookies the filter sees, so the resource can report them. */
    private static class CookieNamesFilter implements Filter {
        @Override
        public void doFilter(ServletRequest request, ServletResponse response, FilterChain chain)
                throws IOException, ServletException {
            List<String> names = new ArrayList<>();
            Cookie[] cookies = ((HttpServletRequest) request).getCookies();
            if (cookies != null) {
                for (Cookie cookie : cookies) {
                    names.add(cookie.getName());
                }
            }
            request.setAttribute(COOKIE_NAMES_ATTRIBUTE, String.join(",", names));
            chain.doFilter(request, response);
        }
    }
}
