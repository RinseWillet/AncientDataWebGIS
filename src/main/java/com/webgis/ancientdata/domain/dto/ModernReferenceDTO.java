package com.webgis.ancientdata.domain.dto;

import com.fasterxml.jackson.annotation.JsonIgnore;
import jakarta.validation.constraints.AssertTrue;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

import java.net.URI;
import java.net.URISyntaxException;

public record ModernReferenceDTO(
        Long id,

        @NotBlank(message = "Short reference is required")
        @Size(max = 255, message = "Short reference must be less than 255 characters")
        String shortRef,

        @NotBlank(message = "Full reference is required")
        @Size(max = 1000, message = "Full reference must be less than 1000 characters")
        String fullRef,

        @Size(max = 1000, message = "URL must be less than 1000 characters")
        String url
) {
    @JsonIgnore
    @AssertTrue(message = "URL must be an absolute HTTP or HTTPS URL")
    public boolean isUrlValid() {
        if (url == null || url.isBlank()) return true;
        try {
            URI uri = new URI(url);
            return uri.getHost() != null
                    && ("https".equalsIgnoreCase(uri.getScheme()) || "http".equalsIgnoreCase(uri.getScheme()));
        } catch (URISyntaxException e) {
            return false;
        }
    }
}