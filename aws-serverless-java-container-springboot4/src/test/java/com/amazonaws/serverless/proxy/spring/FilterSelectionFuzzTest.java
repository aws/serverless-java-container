package com.amazonaws.serverless.proxy.spring;

import com.amazonaws.serverless.proxy.internal.testutils.AwsProxyRequestBuilder;
import com.amazonaws.serverless.proxy.internal.testutils.MockLambdaContext;
import com.amazonaws.serverless.proxy.model.AwsProxyResponse;
import com.amazonaws.serverless.proxy.spring.filterauthapp.AdminAuthorizationFilter;
import com.amazonaws.serverless.proxy.spring.filterauthapp.AdminWildcardController;
import com.amazonaws.serverless.proxy.spring.filterauthapp.FilterAuthApplication;
import com.amazonaws.serverless.proxy.spring.filterauthapp.LambdaHandler;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Generates many spellings of the protected routes and sends each one through the Lambda entry point, using the
 * real Spring routing as the oracle. Every handler that returns a secret sits under a path-scoped filter, so a secret
 * body with the filter never invoked is a bypass, whatever the spelling.
 *
 * Off by default because it sends tens of thousands of requests. Run it with -DfuzzFilterSelection=true, and add
 * -DfuzzFilterSelectionProfiles=antpathmatcher to route with Spring's AntPathMatcher instead of the default matcher.
 */
@EnabledIfSystemProperty(named = "fuzzFilterSelection", matches = "true")
public class FilterSelectionFuzzTest {
    private static final MockLambdaContext LAMBDA_CONTEXT = new MockLambdaContext();

    /** Appended to a segment, before the next "/". */
    private static final String[] SUFFIXES = {
            ";", ";x", ";x=1", ";%2F", ";%2f", ";x=%2F", ";%2F..", ";%2F..%2F", ";%5C", ";%3B", ";%2e%2e",
            "%2F", "%2f", "%3B", "%3Bx", "%3B%2F", "%2e", "%5C", "%2F.", "%2F..", "%00", "%20", ";%20", "%25", ";%25"
    };

    /** Inserted as a segment of its own. */
    private static final String[] EXTRA_SEGMENTS = {
            "", ".", "..", "%2e", "%2e%2e", ".%2e", ";", ";x", ";%2F", "..;", "..;x", ".;x", "%2e%2e;x",
            "x/..", "x;/..", "x;%2F..", "x%2F..", "%2F", ";%2F..", "x/%2e%2e", "x;x/.."
    };

    private static final String[][] TARGETS = {
            {"admin", "secret"},
            {"api", "admin", "secret"},
            {"admin", "x"},
            {"api", "admin", "x"}
    };

    /** One decoration: a suffix on segment {@code index}, or an extra segment inserted before segment {@code index}. */
    private static final class Decoration {
        final int index;
        final boolean suffix;
        final String value;

        Decoration(int index, boolean suffix, String value) {
            this.index = index;
            this.suffix = suffix;
            this.value = value;
        }
    }

    static Set<String> paths() {
        Set<String> paths = new LinkedHashSet<>();
        for (String[] target : TARGETS) {
            for (boolean encodeAdmin : new boolean[]{false, true}) {
                String[] segments = target.clone();
                if (encodeAdmin) {
                    for (int i = 0; i < segments.length; i++) {
                        if ("admin".equals(segments[i])) {
                            segments[i] = "%61dmin";
                        }
                    }
                }
                List<Decoration> decorations = new ArrayList<>();
                for (int i = 0; i < segments.length; i++) {
                    for (String s : SUFFIXES) {
                        decorations.add(new Decoration(i, true, s));
                    }
                }
                for (int i = 0; i <= segments.length; i++) {
                    for (String e : EXTRA_SEGMENTS) {
                        decorations.add(new Decoration(i, false, e));
                    }
                }
                paths.add(build(segments, null, null));
                for (int a = 0; a < decorations.size(); a++) {
                    paths.add(build(segments, decorations.get(a), null));
                    for (int b = a + 1; b < decorations.size(); b++) {
                        Decoration first = decorations.get(a);
                        Decoration second = decorations.get(b);
                        if (first.index == second.index && first.suffix == second.suffix) {
                            continue;
                        }
                        paths.add(build(segments, first, second));
                    }
                }
            }
        }
        return paths;
    }

    private static String build(String[] segments, Decoration first, Decoration second) {
        StringBuilder path = new StringBuilder();
        for (int i = 0; i <= segments.length; i++) {
            for (Decoration d : new Decoration[]{first, second}) {
                if (d != null && !d.suffix && d.index == i) {
                    path.append('/').append(d.value);
                }
            }
            if (i < segments.length) {
                path.append('/').append(segments[i]);
                for (Decoration d : new Decoration[]{first, second}) {
                    if (d != null && d.suffix && d.index == i) {
                        path.append(d.value);
                    }
                }
            }
        }
        return path.toString();
    }

    @ParameterizedTest
    @ValueSource(strings = {"API_GW", "ALB", "HTTP_API"})
    void noSpellingReachesAProtectedHandlerUnfiltered(String reqType) throws IOException {
        String profiles = System.getProperty("fuzzFilterSelectionProfiles", "");
        LambdaHandler handler = profiles.isEmpty()
                ? new LambdaHandler(reqType) : new LambdaHandler(reqType, profiles.split(","));
        Set<String> paths = paths();
        List<String> bypasses = new ArrayList<>();
        Map<String, Integer> outcomes = new TreeMap<>();
        for (String path : paths) {
            AdminAuthorizationFilter.resetInvocations();
            AwsProxyResponse resp;
            try {
                resp = handler.handleRequest(new AwsProxyRequestBuilder(path, "GET"), LAMBDA_CONTEXT);
            } catch (RuntimeException e) {
                outcomes.merge("exception " + e.getClass().getSimpleName(), 1, Integer::sum);
                continue;
            }
            String body = resp.getBody();
            boolean secret = FilterAuthApplication.SECRET_BODY.equals(body)
                    || AdminWildcardController.WILDCARD_SECRET.equals(body);
            outcomes.merge(resp.getStatusCode() + (AdminAuthorizationFilter.getInvocations() > 0 ? " filtered" : "")
                    + (secret ? " secret" : ""), 1, Integer::sum);
            if (secret && AdminAuthorizationFilter.getInvocations() == 0) {
                bypasses.add(path + " -> " + resp.getStatusCode() + " " + body);
            }
        }
        Path report = Paths.get("target", "filter-fuzz-" + reqType + ".txt");
        Files.createDirectories(report.getParent());
        List<String> lines = new ArrayList<>();
        lines.add(paths.size() + " spellings, outcomes " + outcomes);
        lines.addAll(bypasses);
        Files.write(report, lines);
        assertTrue(bypasses.isEmpty(), bypasses.size() + " of " + paths.size() + " spellings bypassed the filter on "
                + reqType + ", see " + report.toAbsolutePath() + ". First: "
                + bypasses.subList(0, Math.min(10, bypasses.size())));
    }
}
