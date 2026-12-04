package com.amazonaws.serverless.proxy.internal.servlet;

import com.amazonaws.serverless.proxy.internal.LambdaContainerHandler;
import com.amazonaws.serverless.proxy.internal.servlet.filters.UrlPathValidator;

import com.amazonaws.serverless.proxy.internal.testutils.AwsProxyRequestBuilder;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Disabled;
import org.junit.jupiter.api.Test;

import jakarta.servlet.*;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.CountDownLatch;

import static org.junit.jupiter.api.Assertions.*;

public class AwsServletContextTest {
    private static String TMP_DIR = System.getProperty("java.io.tmpdir");
    private static final AwsServletContext STATIC_CTX = new AwsServletContext(null);

    @BeforeAll
    public static void setUp() {
        LambdaContainerHandler.getContainerConfig().addValidFilePath("/private/var/task");
        File tmpFile = new File(TMP_DIR);
        try {
            LambdaContainerHandler.getContainerConfig().addValidFilePath(tmpFile.getCanonicalPath());
        } catch (IOException e) {
            e.printStackTrace();
            fail("Could not add tmp dir to valid paths");
        }
        LambdaContainerHandler.getContainerConfig().addValidFilePath("C:\\MyTestFolder");
    }

    @Test
    @Disabled
    void getMimeType_disabledPath_expectException() {
        AwsServletContext ctx = new AwsServletContext(null);
        try {
            assertNull(ctx.getMimeType("/usr/local/lib/nothing"));
        } catch (IllegalArgumentException e) {
            assertTrue(e.getMessage().startsWith("File path not allowed"));
        } catch (Exception e) {
            e.printStackTrace();
            fail("Unrecognized exception");
        }
    }

    @Test
    void getMimeType_nonExistentFileInTaskPath_expectNull() {
        AwsServletContext ctx = new AwsServletContext(null);
        assertNull(ctx.getMimeType("/var/task/nothing"));
    }

    @Test
    void getMimeType_mimeTypeOfCorrectFile_expectMime() {
        String tmpFilePath = TMP_DIR + "test_text.txt";
        AwsServletContext ctx = new AwsServletContext(null);
        String mimeType = ctx.getMimeType(tmpFilePath);
        assertEquals("text/plain", mimeType);

        mimeType = ctx.getMimeType("file://" + tmpFilePath);
        assertEquals("text/plain", mimeType);
    }
    @Test
    void getMimeType_mimeTypeOfJavascript_expectApplicationJavascript() {
        String tmpFilePath = TMP_DIR + "some.js";
        AwsServletContext ctx = new AwsServletContext(null);
        String mimeType = ctx.getMimeType(tmpFilePath);
        assertEquals("text/javascript", mimeType);
    }

    @Test
    void getMimeType_unknownExtension_expectNull() {
        AwsServletContext ctx = new AwsServletContext(null);
        String mimeType = ctx.getMimeType("myfile.unkext");
        assertNull(mimeType);
    }


    @Test
    void addFilter_nonExistentFilterClass_expectException() {
        AwsServletContext ctx = new AwsServletContext(null);
        String filterClass = "com.amazonaws.serverless.TestingFilterClassNonExistent";
        try {
            ctx.addFilter("filter", filterClass);
        } catch (IllegalStateException e) {
            assertTrue(e.getMessage().startsWith("Filter class " + filterClass));
            return;
        }
        fail("Expected IllegalStateException");
    }

    @Test
    void addFilter_doesNotImplementFilter_expectException() {
        AwsServletContext ctx = new AwsServletContext(null);
        try {
            ctx.addFilter("filter", this.getClass().getName());
        } catch (IllegalArgumentException e) {
            assertTrue(e.getMessage().startsWith(this.getClass().getName() + " does not implement Filter"));
            return;
        }
        fail("Expected IllegalArgumentException");
    }

    @Test
    void addFilter_validFilter_expectSuccess() {
        AwsServletContext ctx = new AwsServletContext(null);
        FilterRegistration.Dynamic reg = ctx.addFilter("filter", UrlPathValidator.class.getName());
        assertNotNull(reg);
        assertNotNull(ctx.getFilterHolders());
        assertEquals(1, ctx.getFilterHolders().size());
        // uses annotated filter name
        assertEquals(reg, ctx.getFilterRegistration("UrlPathValidator"));

        assertNotNull(ctx.getFilterRegistrations());
        assertEquals(1, ctx.getFilterRegistrations().size());
    }

    @Test
    void addFilter_validFilter_expectSuccessWithCustomFilterName() {
        AwsServletContext ctx = new AwsServletContext(null);
        FilterRegistration.Dynamic reg = ctx.addFilter("filter", TestFilter.class.getName());
        assertNotNull(reg);
        assertNotNull(ctx.getFilterHolders());
        assertEquals(1, ctx.getFilterHolders().size());
        // uses annotated filter name
        assertEquals(reg, ctx.getFilterRegistration("filter"));

        assertNotNull(ctx.getFilterRegistrations());
        assertEquals(1, ctx.getFilterRegistrations().size());
    }

    @Test
    void getContextPath_expectEmpty() {
        assertEquals("", STATIC_CTX.getContextPath());
    }

    @Test
    void getContext_returnsSameContext() {
        assertEquals(STATIC_CTX, STATIC_CTX.getContext("1"));
        assertEquals(STATIC_CTX, STATIC_CTX.getContext("2"));
    }

    @Test
    void getVersions_expectStaticVersions() {
        assertEquals(AwsServletContext.SERVLET_API_MAJOR_VERSION, STATIC_CTX.getMajorVersion());
        assertEquals(AwsServletContext.SERVLET_API_MINOR_VERSION, STATIC_CTX.getMinorVersion());
        assertEquals(AwsServletContext.SERVLET_API_MAJOR_VERSION, STATIC_CTX.getEffectiveMajorVersion());
        assertEquals(AwsServletContext.SERVLET_API_MINOR_VERSION, STATIC_CTX.getEffectiveMinorVersion());
    }

    @Test
    void startAsync_expectPopulatedAsyncContext() {
        HttpServletRequest req = new AwsProxyHttpServletRequest(
                new AwsProxyRequestBuilder("/", "GET").build(),
                null,
                null
        );
        assertNotNull(req);
        AsyncContext ctx = req.startAsync();
        assertNotNull(ctx);
        assertEquals(req, ctx.getRequest());
    }

    @Test
    void startAsyncWithNewRequest_expectPopulatedAsyncContext() {
        HttpServletRequest req = new AwsProxyHttpServletRequest(
                new AwsProxyRequestBuilder("/", "GET").build(),
                null,
                null
        );
        assertNotNull(req);
        HttpServletRequest newReq = new AwsHttpServletRequestWrapper(req, "/new");
        HttpServletResponse newResp = new AwsHttpServletResponse(newReq, new CountDownLatch(1));
        AsyncContext ctx = req.startAsync(newReq, newResp);
        assertNotNull(ctx);
        assertNotNull(req.getAsyncContext());
        assertNotNull(newReq.getAsyncContext());
        assertEquals(newReq, ctx.getRequest());
        assertEquals(newResp, ctx.getResponse());
    }

    @Test
    void unsupportedOperations_expectExceptions() {
        int exCount = 0;
        try {
            STATIC_CTX.getResourcePaths("1");
        } catch (UnsupportedOperationException e) {
            exCount++;
        }
        assertEquals(1, exCount);

        assertNull(STATIC_CTX.getServletRegistration("1"));
    }

    @Test
    void servletMappings_expectCorrectServlet() {
        AwsServletContext ctx = new AwsServletContext(null);
        TestServlet srv1 = new TestServlet("srv1");
        TestServlet srv2 = new TestServlet("srv2");

        ServletRegistration.Dynamic reg1 = ctx.addServlet("srv1", srv1);
        ServletRegistration.Dynamic reg2 = ctx.addServlet("srv2", srv2);

        reg1.addMapping("/srv1");
        reg2.addMapping("/srv2");

        assertEquals(srv1, ctx.getServletForPath("/srv1/hello"));
        assertEquals(srv1, ctx.getServletForPath("/srv1/hello/test"));
        assertEquals(srv2, ctx.getServletForPath("/srv2"));
        assertEquals(srv2, ctx.getServletForPath("/srv2/hello"));
        assertNull(ctx.getServletForPath("/srv3"));
        assertNull(ctx.getServletForPath(""));

        reg2.addMapping("/");
        assertEquals(srv2, ctx.getServletForPath("/srv3"));
    }

    @Test
    void addServlet_callsDefaultConstructor() throws ServletException {
        AwsServletContext ctx = new AwsServletContext(null);
        ctx.addServlet("srv1", TestServlet.class);
        assertNotNull(((AwsServletRegistration) ctx.getServletRegistration("srv1")).getServlet());
        assertEquals("", ((TestServlet)((AwsServletRegistration) ctx.getServletRegistration("srv1")).getServlet()).getId());
    }

    @Test
    void getNamedDispatcher_returnsDispatcher() {
        AwsServletContext ctx = new AwsServletContext(null);
        assertNotNull(ctx.getNamedDispatcher("/hello"));
    }

    public static class TestServlet implements Servlet {
        private String id;

        public TestServlet() {
            this("");
        }

        public TestServlet(String identifier) {
            id = identifier;
        }

        @Override
        public void init(ServletConfig servletConfig) throws ServletException {

        }

        @Override
        public ServletConfig getServletConfig() {
            return null;
        }

        @Override
        public void service(ServletRequest servletRequest, ServletResponse servletResponse) throws ServletException, IOException {

        }

        @Override
        public String getServletInfo() {
            return null;
        }

        @Override
        public void destroy() {

        }

        public String getId() {
            return id;
        }
    }

    @Test
    void getResource_fileInWebRoot_expectFound() throws IOException {
        assertNotNull(STATIC_CTX.getResource("/web-root-test.txt"));
        try (InputStream in = STATIC_CTX.getResourceAsStream("/web-root-test.txt")) {
            assertNotNull(in);
            assertEquals("public", new String(in.readAllBytes(), StandardCharsets.UTF_8).trim());
        }
    }

    @Test
    void getResource_classpathRootFile_expectNull() throws IOException {
        // This class file is on the classpath but outside META-INF/resources.
        String classFile = "/" + AwsServletContextTest.class.getName().replace('.', '/') + ".class";
        assertNotNull(AwsServletContextTest.class.getResource(classFile), "test setup: class file should exist");
        assertNull(STATIC_CTX.getResource(classFile));
        assertNull(STATIC_CTX.getResourceAsStream(classFile));
    }

    @Test
    void getResource_pathEscapingWebRoot_expectNull() throws IOException {
        String classFile = "/../../" + AwsServletContextTest.class.getName().replace('.', '/') + ".class";
        assertNull(STATIC_CTX.getResource(classFile));
        assertNull(STATIC_CTX.getResourceAsStream(classFile));
        assertNull(STATIC_CTX.getResource("/a/../../web-root-test.txt"));
        assertNull(STATIC_CTX.getResource("/..\\..\\web-root-test.txt"));
    }

    @Test
    void getResource_pathWithoutLeadingSlash_expectNull() throws IOException {
        assertNull(STATIC_CTX.getResource("web-root-test.txt"));
        assertNull(STATIC_CTX.getResource(null));
    }

    @Test
    void getRealPath_anyPath_expectNull() {
        assertNull(STATIC_CTX.getRealPath("/web-root-test.txt"));
        assertNull(STATIC_CTX.getRealPath("/"));
    }

    public static class TestFilter implements Filter {

        @Override
        public void init(FilterConfig filterConfig)
                throws ServletException {

        }


        @Override
        public void doFilter(ServletRequest request, ServletResponse response, FilterChain chain)
                throws IOException, ServletException {

        }


        @Override
        public void destroy() {

        }
    }
}
