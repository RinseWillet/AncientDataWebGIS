package com.webgis.ancientdata.application.service;

import com.webgis.ancientdata.constants.ErrorMessages;
import com.webgis.ancientdata.domain.dto.MediaAssetDTO;
import com.webgis.ancientdata.domain.dto.MediaUpdateRequest;
import com.webgis.ancientdata.domain.dto.MediaUploadRequest;
import com.webgis.ancientdata.domain.model.MediaAsset;
import com.webgis.ancientdata.domain.model.TargetType;
import com.webgis.ancientdata.domain.model.VisibilityStatus;
import com.webgis.ancientdata.domain.repository.MediaAssetRepository;
import com.webgis.ancientdata.utils.ExifGpsExtractor;
import com.webgis.ancientdata.web.mapper.MediaAssetMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.io.Resource;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.web.server.ResponseStatusException;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.List;
import java.util.Set;
import java.util.UUID;

@Service
@Transactional
public class MediaService {

    private static final Logger logger = LoggerFactory.getLogger(MediaService.class);

    private static final Set<String> ALLOWED_MIME_TYPES = Set.of(
            "image/jpeg", "image/png", "image/webp"
    );
    // Files at or under this size are stored as-is. Larger files are downscaled/
    // recompressed by ImageResizeService to fit this ceiling instead of being rejected.
    private static final long MAX_FILE_SIZE = 10L * 1024 * 1024; // 10 MB
    // Outright reject above this — bounds worst-case resize CPU/memory work and
    // catches files too large or corrupt to be worth processing.
    private static final long HARD_REJECT_CEILING = 50L * 1024 * 1024; // 50 MB

    private final MediaAssetRepository mediaAssetRepository;
    private final MediaStorageService mediaStorageService;
    private final ImageResizeService imageResizeService;
    private final String mediaBaseUrl;

    public MediaService(
            MediaAssetRepository mediaAssetRepository,
            MediaStorageService mediaStorageService,
            ImageResizeService imageResizeService,
            @Value("${media.base-url}") String mediaBaseUrl) {
        this.mediaAssetRepository = mediaAssetRepository;
        this.mediaStorageService = mediaStorageService;
        this.imageResizeService = imageResizeService;
        this.mediaBaseUrl = mediaBaseUrl;
    }

    public MediaAssetDTO upload(MediaUploadRequest request) {

        validateFile(request.file());

        byte[] content;
        String contentType;
        boolean resized = false;

        if (request.file().getSize() > MAX_FILE_SIZE) {
            try {
                ImageResizeService.ResizeResult result =
                        imageResizeService.resize(request.file().getInputStream(), MAX_FILE_SIZE);
                content = result.data();
                contentType = result.mimeType();
                resized = true;
            } catch (ImageProcessingException | IOException e) {
                logger.warn("Failed to resize oversized upload for {} {}: {}",
                        request.targetType(), request.targetId(), e.getMessage());
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST, ErrorMessages.MEDIA_FILE_CORRUPT);
            }
        } else {
            try {
                content = request.file().getBytes();
            } catch (IOException e) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST, ErrorMessages.MEDIA_FILE_CORRUPT);
            }
            contentType = request.file().getContentType();
        }
        // contentType is guaranteed non-null here — validateFile rejects null, and
        // ImageResizeService always returns "image/jpeg" on the resize path
        assert contentType != null;

        String extension = extensionFromMimeType(contentType);
        String filename = UUID.randomUUID() + extension;
        String targetDir = request.targetType().name().toLowerCase() + "/" + request.targetId();

        String storageKey;
        try {
            storageKey = mediaStorageService.store(targetDir, filename, new ByteArrayInputStream(content));
        } catch (IOException e) {
            logger.error("Failed to store media file for {} {}: {}", request.targetType(), request.targetId(), e.getMessage());
            throw new ResponseStatusException(HttpStatus.INTERNAL_SERVER_ERROR, ErrorMessages.MEDIA_STORAGE_FAILED);
        }

        MediaAsset asset = new MediaAsset();
        asset.setTargetType(request.targetType());
        asset.setTargetId(request.targetId());
        asset.setStorageKey(storageKey);
        asset.setMimeType(contentType);
        asset.setFileSizeBytes((long) content.length);
        asset.setCaption(request.caption());
        asset.setAuthor(request.author());
        asset.setSource(request.source());
        asset.setLicense(request.license());
        asset.setDateTaken(request.dateTaken());
        applyGeotag(asset, request.file(), request.latitude(), request.longitude());
        asset.setCover(request.isCover());
        asset.setVisibilityStatus(VisibilityStatus.APPROVED);
        asset.setCreatedBy(request.createdBy());

        MediaAsset saved = mediaAssetRepository.save(asset);
        logger.info("Uploaded media asset {} for {} {}{}", saved.getId(), request.targetType(), request.targetId(),
                resized ? " (resized to fit size limit)" : "");

        return MediaAssetMapper.toDto(saved, mediaBaseUrl, resized);
    }

    @Transactional(readOnly = true)
    public List<MediaAssetDTO> findByTarget(TargetType targetType, Long targetId, boolean approvedOnly) {
        List<MediaAsset> assets;
        if (approvedOnly) {
            assets = mediaAssetRepository.findByTargetTypeAndTargetIdAndVisibilityStatus(
                    targetType, targetId, VisibilityStatus.APPROVED);
        } else {
            assets = mediaAssetRepository.findByTargetTypeAndTargetId(targetType, targetId);
        }
        return assets.stream()
                .map(a -> MediaAssetMapper.toDto(a, mediaBaseUrl))
                .toList();
    }

    @Transactional(readOnly = true)
    public Resource loadPublicFile(String storageKey) {
        MediaAsset asset = mediaAssetRepository.findByStorageKeyAndVisibilityStatus(storageKey, VisibilityStatus.APPROVED)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, ErrorMessages.MEDIA_NOT_FOUND));
        return loadFile(asset);
    }

    @Transactional(readOnly = true)
    public MediaFile loadAdminFile(Long id) {
        MediaAsset asset = mediaAssetRepository.findById(id)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, ErrorMessages.MEDIA_NOT_FOUND));
        return new MediaFile(loadFile(asset), asset.getMimeType());
    }

    public record MediaFile(Resource resource, String mimeType) {}

    private Resource loadFile(MediaAsset asset) {
        String storageKey = asset.getStorageKey();
        try {
            return mediaStorageService.load(storageKey);
        } catch (IOException e) {
            logger.warn("Media file not found: {}", storageKey);
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, ErrorMessages.MEDIA_NOT_FOUND);
        }
    }

    public MediaAssetDTO updateMetadata(MediaUpdateRequest request) {
        MediaAsset asset = mediaAssetRepository.findById(request.id())
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, ErrorMessages.MEDIA_NOT_FOUND));

        // Rejected = auto-delete (file + DB record)
        if (request.visibilityStatus() == VisibilityStatus.REJECTED) {
            delete(request.id());
            logger.info("Media asset {} rejected and deleted", request.id());
            return MediaAssetMapper.toDto(asset, mediaBaseUrl);
        }

        if (request.caption() != null) asset.setCaption(request.caption());
        if (request.author() != null) asset.setAuthor(request.author());
        if (request.source() != null) asset.setSource(request.source());
        if (request.license() != null) asset.setLicense(request.license());
        if (request.dateTaken() != null) asset.setDateTaken(request.dateTaken());
        // Manual pin always wins over any previously auto-extracted EXIF value
        if (request.latitude() != null) asset.setLatitude(request.latitude());
        if (request.longitude() != null) asset.setLongitude(request.longitude());
        if (request.isCover() != null) asset.setCover(request.isCover());
        if (request.visibilityStatus() != null) asset.setVisibilityStatus(request.visibilityStatus());

        MediaAsset saved = mediaAssetRepository.save(asset);
        logger.info("Updated media asset {}", request.id());
        return MediaAssetMapper.toDto(saved, mediaBaseUrl);
    }

    public void delete(Long id) {
        MediaAsset asset = mediaAssetRepository.findById(id)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, ErrorMessages.MEDIA_NOT_FOUND));

        try {
            mediaStorageService.delete(asset.getStorageKey());
        } catch (IOException e) {
            logger.warn("Failed to delete media file {}: {}", asset.getStorageKey(), e.getMessage());
        }

        mediaAssetRepository.deleteById(id);
        logger.info("Deleted media asset {}", id);
    }

    private void validateFile(MultipartFile file) {
        if (file == null || file.isEmpty()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, ErrorMessages.MEDIA_FILE_EMPTY);
        }
        if (file.getSize() > HARD_REJECT_CEILING) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, ErrorMessages.MEDIA_FILE_TOO_LARGE);
        }
        if (file.getContentType() == null || !ALLOWED_MIME_TYPES.contains(file.getContentType())) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, ErrorMessages.MEDIA_INVALID_TYPE);
        }
    }

    private String extensionFromMimeType(String mimeType) {
        return switch (mimeType) {
            case "image/jpeg" -> ".jpg";
            case "image/png" -> ".png";
            case "image/webp" -> ".webp";
            default -> "";
        };
    }

    // Manual pin (if provided by the client) always takes precedence over EXIF.
    private void applyGeotag(MediaAsset asset, MultipartFile file, Double manualLatitude, Double manualLongitude) {
        if (manualLatitude != null && manualLongitude != null) {
            asset.setLatitude(manualLatitude);
            asset.setLongitude(manualLongitude);
            return;
        }

        try (InputStream inputStream = file.getInputStream()) {
            ExifGpsExtractor.extract(inputStream).ifPresent(geoPoint -> {
                asset.setLatitude(geoPoint.latitude());
                asset.setLongitude(geoPoint.longitude());
            });
        } catch (IOException e) {
            logger.warn("Could not read uploaded file for EXIF GPS extraction: {}", e.getMessage());
        }
    }
}
