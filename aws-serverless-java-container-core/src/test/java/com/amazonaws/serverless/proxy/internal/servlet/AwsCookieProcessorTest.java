package com.amazonaws.serverless.proxy.internal.servlet;

import jakarta.servlet.http.Cookie;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;

import static org.junit.jupiter.api.Assertions.*;

public class AwsCookieProcessorTest {

    private static final String SECRET = "invented-session-DO-NOT-USE";

    private final AwsCookieProcessor cookieProcessor = new AwsCookieProcessor();
    private final ByteArrayOutputStream stderr = new ByteArrayOutputStream();
    private PrintStream originalStderr;

    @BeforeEach
    void captureStderr() {
        originalStderr = System.err;
        System.setErr(new PrintStream(stderr, true, StandardCharsets.UTF_8));
    }

    @AfterEach
    void restoreStderr() {
        System.setErr(originalStderr);
    }

    @ParameterizedTest
    @ValueSource(strings = {
            SECRET,
            "session@id=" + SECRET,
            "SESSION=" + SECRET + ",x",
    })
    void parseCookieHeader_invalidCookie_doesNotLogValue(String invalidPair) {
        Cookie[] cookies = cookieProcessor.parseCookieHeader(invalidPair + "; tasty_cookie=strawberry");

        assertEquals(1, cookies.length);
        assertEquals("tasty_cookie", cookies[0].getName());
        String logged = stderr.toString(StandardCharsets.UTF_8);
        assertTrue(logged.contains("Ignoring"), logged);
        assertFalse(logged.contains(SECRET), logged);
    }
}
