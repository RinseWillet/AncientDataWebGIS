package com.webgis.ancientdata.rastertests;

import com.sun.net.httpserver.HttpServer;
import com.webgis.ancientdata.application.service.RasterCatalogService;
import com.webgis.ancientdata.application.service.RasterProxyService;
import com.webgis.ancientdata.config.GeoServerProxyConfig;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.servlet.mvc.method.annotation.StreamingResponseBody;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class RasterProxyServiceTests {

    private HttpServer stubGeoServer;
    private RasterProxyService service;
    private static final String MAP_QUERY = "service=WMS&request=GetMap&layers=ancientdata%3Apublic-map";

    @BeforeEach
    void setUp() throws IOException {
        stubGeoServer = HttpServer.create(new InetSocketAddress("localhost", 0), 0);
        stubGeoServer.createContext("/geoserver/ancientdata/wms", exchange -> {
            // getRawQuery() (not getQuery()) — asserts on the exact bytes received on the
            // wire, so encoding/double-encoding bugs are visible rather than silently
            // decoded away by URI's own query accessor.
            byte[] body = ("query=" + exchange.getRequestURI().getRawQuery()).getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "image/png");
            exchange.sendResponseHeaders(200, body.length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(body);
            }
        });
        stubGeoServer.createContext("/geoserver/missing/wms", exchange -> {
            exchange.sendResponseHeaders(404, -1);
            exchange.close();
        });
        stubGeoServer.createContext("/geoserver/cached/wms", exchange -> {
            byte[] body = "tile".getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "image/png");
            exchange.getResponseHeaders().add("Cache-Control", "max-age=86400");
            exchange.getResponseHeaders().add("geowebcache-cache-result", "HIT");
            exchange.getResponseHeaders().add("ETag", "\"abc123\"");
            exchange.sendResponseHeaders(200, body.length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(body);
            }
        });
        stubGeoServer.start();

        GeoServerProxyConfig config = new GeoServerProxyConfig();
        config.setInternalUrl("http://localhost:" + stubGeoServer.getAddress().getPort() + "/geoserver");

        RasterCatalogService rasterCatalog = mock(RasterCatalogService.class);
        for (String workspace : List.of("ancientdata", "missing", "cached", "large")) {
            when(rasterCatalog.isPublished(workspace + ":public-map")).thenReturn(true);
        }
        service = new RasterProxyService(config, rasterCatalog);
    }

    @AfterEach
    void tearDown() {
        stubGeoServer.stop(0);
    }

    /** Drains a StreamingResponseBody the way Spring MVC would when writing to the client. */
    private static byte[] readBody(StreamingResponseBody body) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        body.writeTo(out);
        return out.toByteArray();
    }

    @Test
    void forward_ForwardsAllowedPathWithQueryString_AndPropagatesResponse() throws IOException {
        ResponseEntity<StreamingResponseBody> response = service.forward("/ancientdata/wms", MAP_QUERY);

        assertEquals(HttpStatus.OK, response.getStatusCode());
        assertNotNull(response.getHeaders().getContentType());
        assertEquals("image/png", response.getHeaders().getContentType().toString());
        assertNotNull(response.getBody());
        assertEquals("query=" + MAP_QUERY, new String(readBody(response.getBody()), StandardCharsets.UTF_8));
    }

    @Test
    void forward_DoesNotDoubleEncodeAlreadyEncodedQueryParams() throws IOException {
        // bbox commas arrive pre-encoded as %2C (e.g. from a browser-built WMS GetMap URL).
        // A naive uri(String) call would re-encode the literal "%" into "%25", corrupting it
        // into "%252C" — GeoServer would then see one coordinate instead of four.
        String query = MAP_QUERY + "&bbox=1%2C2%2C3%2C4";
        ResponseEntity<StreamingResponseBody> response = service.forward("/ancientdata/wms", query);

        assertEquals(HttpStatus.OK, response.getStatusCode());
        assertNotNull(response.getBody());
        assertEquals("query=" + query, new String(readBody(response.getBody()), StandardCharsets.UTF_8));
    }

    @Test
    void forward_BlocksRestAdminPaths() {
        ResponseEntity<StreamingResponseBody> response = service.forward("/rest/workspaces", null);

        assertEquals(HttpStatus.FORBIDDEN, response.getStatusCode());
    }

    @Test
    void forward_BlocksWebAdminPaths() {
        ResponseEntity<StreamingResponseBody> response = service.forward("/web/", null);

        assertEquals(HttpStatus.FORBIDDEN, response.getStatusCode());
    }

    @Test
    void forward_RejectsOperationsAndLayersOutsideThePublicCatalog() {
        assertEquals(HttpStatus.FORBIDDEN,
                service.forward("/ancientdata/wms", MAP_QUERY.replace("GetMap", "GetCapabilities")).getStatusCode());
        assertEquals(HttpStatus.FORBIDDEN,
                service.forward("/ancientdata/wms", MAP_QUERY.replace("public-map", "unlisted-map")).getStatusCode());
        assertEquals(HttpStatus.FORBIDDEN,
                service.forward("/cached/wms", MAP_QUERY).getStatusCode());
    }

    @Test
    void forward_RejectsUnsupportedAndDuplicateParameters() {
        assertEquals(HttpStatus.BAD_REQUEST,
                service.forward("/ancientdata/wms", MAP_QUERY + "&unknown=value").getStatusCode());
        assertEquals(HttpStatus.BAD_REQUEST,
                service.forward("/ancientdata/wms", MAP_QUERY + "&LAYERS=ancientdata%3Apublic-map").getStatusCode());
    }

    @Test
    void forward_PropagatesUpstreamErrorStatus() {
        ResponseEntity<StreamingResponseBody> response = service.forward("/missing/wms", MAP_QUERY.replace("ancientdata", "missing"));

        assertEquals(HttpStatus.NOT_FOUND, response.getStatusCode());
    }

    @Test
    void forward_PropagatesUpstreamCachingAndGwcDiagnosticHeaders() throws IOException {
        ResponseEntity<StreamingResponseBody> response = service.forward("/cached/wms", MAP_QUERY.replace("ancientdata", "cached"));

        assertEquals(HttpStatus.OK, response.getStatusCode());
        assertEquals("max-age=86400", response.getHeaders().getFirst("Cache-Control"));
        assertEquals("HIT", response.getHeaders().getFirst("geowebcache-cache-result"));
        assertEquals("\"abc123\"", response.getHeaders().getFirst("ETag"));
        assertNotNull(response.getBody());
        readBody(response.getBody());
    }

    @Test
    void forward_DefaultsToPubliclyCacheableWhenUpstreamSetsNoCacheControl() throws IOException {
        // The plain /ancientdata/wms stub context (unlike /cached above) never sets its
        // own Cache-Control - map tiles are public and requester-independent, so the
        // proxy should still make them cacheable rather than leaving Spring Security's
        // app-wide no-store default in place for this specific, safe-to-cache endpoint.
        ResponseEntity<StreamingResponseBody> response = service.forward("/ancientdata/wms", MAP_QUERY);

        assertEquals("public, max-age=3600", response.getHeaders().getFirst("Cache-Control"));
        assertNotNull(response.getBody());
        readBody(response.getBody());
    }

    @Test
    void forward_StreamsLargeUpstreamResponseInBoundedChunksRatherThanFullyBuffering() throws IOException {
        // Regression test for the 2026-08-20 outage root cause: RasterProxyService used to call
        // response.getBody().readAllBytes(), fully buffering a large upstream DEM/GeoTIFF response
        // into a single byte[] before returning it. Rather than actually allocating a
        // multi-gigabyte payload in this test to prove that's gone, this asserts on the shape of
        // the writes reaching the client's OutputStream: a genuinely streamed response arrives as
        // many bounded chunks (InputStream#transferTo's internal buffer is 8KB), while a
        // fully-buffered-then-written response would arrive as one write() call the size of the
        // whole body.
        int totalSize = 2 * 1024 * 1024;
        byte[] largeBody = new byte[totalSize];
        new Random(42).nextBytes(largeBody);
        stubGeoServer.createContext("/geoserver/large/wms", exchange -> {
            exchange.getResponseHeaders().add("Content-Type", "image/tiff");
            exchange.sendResponseHeaders(200, largeBody.length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(largeBody);
            }
        });

        ResponseEntity<StreamingResponseBody> response = service.forward("/large/wms", MAP_QUERY.replace("ancientdata", "large"));

        assertEquals(HttpStatus.OK, response.getStatusCode());
        StreamingResponseBody body = response.getBody();
        assertNotNull(body);

        ByteArrayOutputStream captured = new ByteArrayOutputStream();
        List<Integer> writeSizes = new ArrayList<>();
        OutputStream trackingStream = new OutputStream() {
            @Override
            public void write(int b) {
                captured.write(b);
                writeSizes.add(1);
            }

            @Override
            public void write(byte[] b, int off, int len) {
                captured.write(b, off, len);
                writeSizes.add(len);
            }
        };

        body.writeTo(trackingStream);

        assertArrayEquals(largeBody, captured.toByteArray());
        int maxSingleWrite = writeSizes.stream().mapToInt(Integer::intValue).max().orElseThrow();
        assertTrue(maxSingleWrite < totalSize,
                "expected the " + totalSize + "-byte body to arrive as bounded chunks, but the largest single "
                        + "write() was " + maxSingleWrite + " bytes - looks like it was buffered in full first");
    }
}
