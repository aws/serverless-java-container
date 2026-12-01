package com.amazonaws.serverless.proxy.spring;

import com.amazonaws.serverless.proxy.spring.filterauthapp.LambdaHandler;

/**
 * Runs every filter-bypass case again with Spring's AntPathMatcher, which applications can still switch to. It
 * normalizes request paths differently from the default matcher: it collapses repeated slashes but leaves dot
 * segments in place, so filter selection has to cover that form too.
 */
public class FilterAuthorizationBypassAntPathMatcherTest extends FilterAuthorizationBypassTest {
    @Override
    protected LambdaHandler newHandler(String reqType) {
        return new LambdaHandler(reqType, "antpathmatcher");
    }
}
