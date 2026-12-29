package com.webgis.ancientdata.application.service;

import com.webgis.ancientdata.config.GeoServerProxyConfig;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Service;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;
import org.springframework.web.servlet.mvc.method.annotation.StreamingResponseBody;

import java.net.URI;
import java.net.URLDecoder;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * Forwards WMS map requests for layers in the public raster catalog.
 */
@Service
public class RasterProxyService {

    private static final Logger logger = LoggerFactory.getLogger(RasterProxyService.class);

    /** Caching-relevant headers worth passing through from GeoServer/GWC as-is. */
    private static final List<String> FORWARDED_HEADER_NAMES = List.of(
            HttpHeaders.CACHE_CONTROL,
            HttpHeaders.ETAG,
            HttpHeaders.LAST_MODIFIED,
            HttpHeaders.EXPIRES
    );

    /** GWC's own diagnostic prefix (e.g. "geowebcache-cache-result") - forwarded for
     * observability (confirming whether a tile was a cache HIT/MISS) even though the
     * app itself doesn't act on it. */
    private static final String GEOWEBCACHE_HEADER_PREFIX = "geowebcache-";

    /** Map tiles are public and don't vary per requester, so they're safely cacheable -
     * unlike this app's other endpoints, which correctly default to no-store. Only
     * applied when GeoServer/GWC didn't already specify its own Cache-Control. */
    private static final String DEFAULT_CACHE_CONTROL = "public, max-age=3600";

    private static final Pattern WMS_PATH = Pattern.compile("/([\\w-]+)/wms");
    private static final Set<String> WMS_PARAMS = Set.of(
            "service", "request", "layers", "styles", "format", "transparent", "version",
            "width", "height", "crs", "srs", "bbox", "tiled");

    private final GeoServerProxyConfig config;
    private final RasterCatalogService rasterCatalog;
    private final RestClient restClient;

    public RasterProxyService(GeoServerProxyConfig config, RasterCatalogService rasterCatalog) {
        this.config = config;
        this.rasterCatalog = rasterCatalog;
        this.restClient = RestClient.create();
    }

    /**
     * @param subPath     the request path after "/api/raster", e.g. "/ancientdata/wms"
     * @param queryString raw query string (may be null)
     */
    public ResponseEntity<StreamingResponseBody> forward(String subPath, String queryString) {
        var path = WMS_PATH.matcher(subPath);
        if (!path.matches()) {
            logger.warn("Blocked non-WMS raster proxy path: {}", subPath);
            return ResponseEntity.status(HttpStatus.FORBIDDEN).build();
        }

        try {
            Map<String, String> params = parseWmsParams(queryString);
            String layer = params.get("layers");
            if (!"WMS".equalsIgnoreCase(params.get("service"))
                    || !"GetMap".equalsIgnoreCase(params.get("request"))
                    || layer == null || !layer.startsWith(path.group(1) + ":")
                    || layer.contains(",") || !rasterCatalog.isPublished(layer)) {
                logger.warn("Blocked raster proxy request outside the public catalog: {}", subPath);
                return ResponseEntity.status(HttpStatus.FORBIDDEN).build();
            }

            String query = params.entrySet().stream()
                    .map(param -> param.getKey() + "=" + URLEncoder.encode(param.getValue(), StandardCharsets.UTF_8))
                    .collect(Collectors.joining("&"));
            URI uri = URI.create(config.getInternalUrl() + subPath + "?" + query);
            // exchange(fn, false) keeps the upstream ClientHttpResponse open past this callback
            // instead of closing it once headers are read, so the StreamingResponseBody below can
            // pipe the body straight to the client in bounded chunks - a large upstream DEM/GeoTIFF
            // response used to be fully buffered into a byte[] here, which was the root cause of
            // the 2026-08-20 host-wide outage (see ADR-016).
            return restClient.get().uri(uri).exchange((_, response) -> {
                HttpHeaders upstreamHeaders = response.getHeaders();

                HttpHeaders headers = new HttpHeaders();
                MediaType contentType = upstreamHeaders.getContentType();
                if (contentType != null) {
                    headers.setContentType(contentType);
                }
                FORWARDED_HEADER_NAMES.forEach(name -> {
                    List<String> values = upstreamHeaders.get(name);
                    if (values != null) {
                        headers.put(name, values);
                    }
                });
                upstreamHeaders.forEach((name, values) -> {
                    if (name.toLowerCase(Locale.ROOT).startsWith(GEOWEBCACHE_HEADER_PREFIX)) {
                        headers.put(name, values);
                    }
                });
                if (headers.getFirst(HttpHeaders.CACHE_CONTROL) == null) {
                    headers.set(HttpHeaders.CACHE_CONTROL, DEFAULT_CACHE_CONTROL);
                }

                HttpStatusCode status = response.getStatusCode();
                StreamingResponseBody body = outputStream -> {
                    // try-with-resources on the upstream response (not just its InputStream) so the
                    // underlying connection is released once streaming finishes, whether it succeeds,
                    // the client disconnects mid-stream, or upstream drops the connection.
                    try (response) {
                        response.getBody().transferTo(outputStream);
                    }
                };

                return new ResponseEntity<>(body, headers, status);
            }, false);
        } catch (IllegalArgumentException e) {
            logger.warn("Malformed raster proxy request {}: {}", subPath, e.getMessage());
            return ResponseEntity.status(HttpStatus.BAD_REQUEST).build();
        } catch (RestClientException e) {
            logger.error("GeoServer unreachable for {}: {}", subPath, e.getMessage());
            return ResponseEntity.status(HttpStatus.BAD_GATEWAY).build();
        }
    }

    private Map<String, String> parseWmsParams(String queryString) {
        Map<String, String> params = new LinkedHashMap<>();
        if (queryString == null || queryString.isEmpty()) return params;

        for (String part : queryString.split("&", -1)) {
            int separator = part.indexOf('=');
            if (separator <= 0) throw new IllegalArgumentException("Invalid WMS parameter");
            String name = part.substring(0, separator).toLowerCase(Locale.ROOT);
            if (!WMS_PARAMS.contains(name) || params.containsKey(name)) {
                throw new IllegalArgumentException("Unsupported or duplicate WMS parameter");
            }
            params.put(name, URLDecoder.decode(part.substring(separator + 1), StandardCharsets.UTF_8));
        }
        return params;
    }
}
