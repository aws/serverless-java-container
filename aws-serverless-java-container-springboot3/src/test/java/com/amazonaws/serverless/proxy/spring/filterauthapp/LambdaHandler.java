package com.amazonaws.serverless.proxy.spring.filterauthapp;

import com.amazonaws.serverless.exceptions.ContainerInitializationException;
import com.amazonaws.serverless.proxy.InitializationWrapper;
import com.amazonaws.serverless.proxy.internal.testutils.AwsProxyRequestBuilder;
import com.amazonaws.serverless.proxy.model.AwsProxyRequest;
import com.amazonaws.serverless.proxy.model.AwsProxyResponse;
import com.amazonaws.serverless.proxy.model.HttpApiV2ProxyRequest;
import com.amazonaws.serverless.proxy.spring.SpringBootLambdaContainerHandler;
import com.amazonaws.serverless.proxy.spring.SpringBootProxyHandlerBuilder;
import com.amazonaws.services.lambda.runtime.Context;
import com.amazonaws.services.lambda.runtime.RequestHandler;

/**
 * Drives requests through the shipped Lambda entry point, the same one a deployed function executes.
 */
public class LambdaHandler implements RequestHandler<AwsProxyRequestBuilder, AwsProxyResponse> {
    private static SpringBootLambdaContainerHandler<AwsProxyRequest, AwsProxyResponse> handler;
    private static SpringBootLambdaContainerHandler<HttpApiV2ProxyRequest, AwsProxyResponse> httpApiHandler;
    private String type;

    public LambdaHandler(String reqType) {
        this(reqType, new String[0]);
    }

    /**
     * @param reqType The event source to simulate
     * @param profiles Spring profiles to activate, for example to switch the handler matcher
     */
    public LambdaHandler(String reqType, String... profiles) {
        type = reqType;
        try {
            switch (type) {
                case "API_GW":
                case "ALB":
                    SpringBootProxyHandlerBuilder<AwsProxyRequest> builder = new SpringBootProxyHandlerBuilder<AwsProxyRequest>()
                            .defaultProxy()
                            .initializationWrapper(new InitializationWrapper())
                            .servletApplication()
                            .springBootApplication(FilterAuthApplication.class);
                    if (profiles.length > 0) {
                        builder.profiles(profiles);
                    }
                    handler = builder.buildAndInitialize();
                    break;
                case "HTTP_API":
                    SpringBootProxyHandlerBuilder<HttpApiV2ProxyRequest> httpApiBuilder = new SpringBootProxyHandlerBuilder<HttpApiV2ProxyRequest>()
                            .defaultHttpApiV2Proxy()
                            .initializationWrapper(new InitializationWrapper())
                            .servletApplication()
                            .springBootApplication(FilterAuthApplication.class);
                    if (profiles.length > 0) {
                        httpApiBuilder.profiles(profiles);
                    }
                    httpApiHandler = httpApiBuilder.buildAndInitialize();
                    break;
            }
        } catch (ContainerInitializationException e) {
            e.printStackTrace();
        }
    }

    @Override
    public AwsProxyResponse handleRequest(AwsProxyRequestBuilder awsProxyRequest, Context context) {
        switch (type) {
            case "API_GW":
                return handler.proxy(awsProxyRequest.build(), context);
            case "ALB":
                return handler.proxy(awsProxyRequest.alb().build(), context);
            case "HTTP_API":
                return httpApiHandler.proxy(awsProxyRequest.toHttpApiV2Request(), context);
            default:
                throw new RuntimeException("Unknown request type: " + type);
        }
    }
}
