package com.webgis.ancientdata.mediatests;

import com.webgis.ancientdata.application.service.ImageResizeService;
import com.webgis.ancientdata.application.service.MediaService;
import com.webgis.ancientdata.application.service.MediaStorageService;
import com.webgis.ancientdata.domain.dto.MediaAssetDTO;
import com.webgis.ancientdata.domain.dto.MediaUpdateRequest;
import com.webgis.ancientdata.domain.dto.MediaUploadRequest;
import com.webgis.ancientdata.domain.model.MediaAsset;
import com.webgis.ancientdata.domain.model.TargetType;
import com.webgis.ancientdata.domain.model.VisibilityStatus;
import com.webgis.ancientdata.domain.repository.MediaAssetRepository;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.Spy;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.core.io.ByteArrayResource;
import org.springframework.http.HttpStatus;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.web.server.ResponseStatusException;

import java.awt.Color;
import java.awt.Graphics2D;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.time.Instant;
import java.util.List;
import java.util.Optional;

import javax.imageio.ImageIO;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class MediaServiceTests {

    @Mock
    private MediaAssetRepository mediaAssetRepository;

    @Mock
    private MediaStorageService mediaStorageService;

    // Real instance (spied so Mockito's constructor injection wires it in) — resize
    // is pure image processing, cheaper and more meaningful to exercise for real
    // than to mock out.
    @Spy
    private ImageResizeService imageResizeService = new ImageResizeService();

    @InjectMocks
    private MediaService mediaService;

    private void setBaseUrl() {
        ReflectionTestUtils.setField(mediaService, "mediaBaseUrl", "http://localhost:8081/api/media/files");
    }

    @Test
    void loadPublicFile_loadsApprovedAsset() throws IOException {
        String key = "site/42/approved.jpg";
        var asset = new MediaAsset();
        asset.setStorageKey(key);
        var image = new ByteArrayResource(new byte[]{1, 2, 3});
        when(mediaAssetRepository.findByStorageKeyAndVisibilityStatus(key, VisibilityStatus.APPROVED))
                .thenReturn(Optional.of(asset));
        when(mediaStorageService.load(key)).thenReturn(image);

        assertSame(image, mediaService.loadPublicFile(key));
    }

    @Test
    void loadPublicFile_neverReadsStorageWithoutAnApprovedAsset() {
        String key = "site/42/hidden.jpg";
        when(mediaAssetRepository.findByStorageKeyAndVisibilityStatus(key, VisibilityStatus.APPROVED))
                .thenReturn(Optional.empty());

        var error = assertThrows(ResponseStatusException.class, () -> mediaService.loadPublicFile(key));
        assertEquals(HttpStatus.NOT_FOUND, error.getStatusCode());
        verifyNoInteractions(mediaStorageService);
    }

    @Test
    void upload_validFile_savesAssetAndReturnsDto() throws IOException {
        setBaseUrl();
        MockMultipartFile file = new MockMultipartFile(
                "file", "photo.jpg", "image/jpeg", new byte[]{1, 2, 3});

        when(mediaStorageService.store(anyString(), anyString(), any())).thenReturn("site/42/uuid.jpg");

        MediaAsset saved = new MediaAsset();
        saved.setId(1L);
        saved.setTargetType(TargetType.SITE);
        saved.setTargetId(42L);
        saved.setStorageKey("site/42/uuid.jpg");
        saved.setMimeType("image/jpeg");
        saved.setFileSizeBytes(3L);
        saved.setVisibilityStatus(VisibilityStatus.APPROVED);
        saved.setCreatedAt(Instant.now());
        saved.setUpdatedAt(Instant.now());

        when(mediaAssetRepository.save(any())).thenReturn(saved);

        MediaAssetDTO result = mediaService.upload(new MediaUploadRequest(
                file, TargetType.SITE, 42L,
                null, null, null, null, null, null, null, false, "admin"));

        assertNotNull(result);
        assertEquals(1L, result.id());
        assertEquals("SITE", result.targetType());
        assertTrue(result.fullUrl().contains("site/42/uuid.jpg"));

        ArgumentCaptor<MediaAsset> captor = ArgumentCaptor.forClass(MediaAsset.class);
        verify(mediaAssetRepository).save(captor.capture());
        assertEquals(VisibilityStatus.APPROVED, captor.getValue().getVisibilityStatus());
    }

    @Test
    void upload_emptyFile_throwsBadRequest() {
        setBaseUrl();
        MockMultipartFile file = new MockMultipartFile(
                "file", "photo.jpg", "image/jpeg", new byte[]{});
        MediaUploadRequest request = new MediaUploadRequest(file, TargetType.SITE, 42L,
                null, null, null, null, null, null, null, false, "admin");

        assertThrows(ResponseStatusException.class, () -> mediaService.upload(request));
    }

    @Test
    void upload_invalidMimeType_throwsBadRequest() {
        setBaseUrl();
        MockMultipartFile file = new MockMultipartFile(
                "file", "doc.pdf", "application/pdf", new byte[]{1, 2, 3});
        MediaUploadRequest request = new MediaUploadRequest(file, TargetType.SITE, 42L,
                null, null, null, null, null, null, null, false, "admin");

        assertThrows(ResponseStatusException.class, () -> mediaService.upload(request));
    }

    @Test
    void findByTarget_approvedOnly_filtersCorrectly() {
        setBaseUrl();
        MediaAsset asset = new MediaAsset();
        asset.setId(1L);
        asset.setTargetType(TargetType.SITE);
        asset.setTargetId(42L);
        asset.setStorageKey("site/42/a.jpg");
        asset.setMimeType("image/jpeg");
        asset.setFileSizeBytes(100L);
        asset.setVisibilityStatus(VisibilityStatus.APPROVED);
        asset.setCreatedAt(Instant.now());
        asset.setUpdatedAt(Instant.now());

        when(mediaAssetRepository.findByTargetTypeAndTargetIdAndVisibilityStatus(
                TargetType.SITE, 42L, VisibilityStatus.APPROVED))
                .thenReturn(List.of(asset));

        List<MediaAssetDTO> result = mediaService.findByTarget(TargetType.SITE, 42L, true);
        assertEquals(1, result.size());
        assertEquals("APPROVED", result.getFirst().visibilityStatus());
    }

    @Test
    void delete_existingAsset_removesFileAndRecord() throws IOException {
        setBaseUrl();
        MediaAsset asset = new MediaAsset();
        asset.setId(1L);
        asset.setStorageKey("site/42/a.jpg");

        when(mediaAssetRepository.findById(1L)).thenReturn(Optional.of(asset));

        mediaService.delete(1L);

        verify(mediaStorageService).delete("site/42/a.jpg");
        verify(mediaAssetRepository).deleteById(1L);
    }

    @Test
    void delete_notFound_throws404() {
        setBaseUrl();
        when(mediaAssetRepository.findById(99L)).thenReturn(Optional.empty());

        assertThrows(ResponseStatusException.class, () -> mediaService.delete(99L));
    }

    @Test
    void updateMetadata_existingAsset_updatesFields() {
        setBaseUrl();
        MediaAsset asset = new MediaAsset();
        asset.setId(1L);
        asset.setTargetType(TargetType.SITE);
        asset.setTargetId(42L);
        asset.setStorageKey("site/42/a.jpg");
        asset.setMimeType("image/jpeg");
        asset.setFileSizeBytes(100L);
        asset.setVisibilityStatus(VisibilityStatus.PENDING);
        asset.setCreatedAt(Instant.now());
        asset.setUpdatedAt(Instant.now());

        when(mediaAssetRepository.findById(1L)).thenReturn(Optional.of(asset));
        when(mediaAssetRepository.save(any())).thenAnswer(inv -> inv.getArgument(0));

        MediaAssetDTO result = mediaService.updateMetadata(new MediaUpdateRequest(
                1L, "New caption", null, null, null, null, null, null, null, VisibilityStatus.APPROVED));

        assertEquals("New caption", result.caption());
        assertEquals("APPROVED", result.visibilityStatus());
    }

    @Test
    void upload_photoWithExifGps_setsCoordinatesFromExif() throws Exception {
        setBaseUrl();
        byte[] bytes = readTestFixture("photo-with-gps.jpg");
        MockMultipartFile file = new MockMultipartFile("file", "photo-with-gps.jpg", "image/jpeg", bytes);

        when(mediaStorageService.store(anyString(), anyString(), any())).thenReturn("site/42/uuid.jpg");
        when(mediaAssetRepository.save(any())).thenAnswer(inv -> inv.getArgument(0));

        mediaService.upload(new MediaUploadRequest(
                file, TargetType.SITE, 42L,
                null, null, null, null, null, null, null, false, "admin"));

        ArgumentCaptor<MediaAsset> captor = ArgumentCaptor.forClass(MediaAsset.class);
        verify(mediaAssetRepository).save(captor.capture());
        assertNotNull(captor.getValue().getLatitude());
        assertNotNull(captor.getValue().getLongitude());
        assertEquals(52.0907, captor.getValue().getLatitude(), 0.001);
        assertEquals(5.1214, captor.getValue().getLongitude(), 0.001);
    }

    @Test
    void upload_manualPin_overridesExifGps() throws Exception {
        setBaseUrl();
        byte[] bytes = readTestFixture("photo-with-gps.jpg");
        MockMultipartFile file = new MockMultipartFile("file", "photo-with-gps.jpg", "image/jpeg", bytes);

        when(mediaStorageService.store(anyString(), anyString(), any())).thenReturn("site/42/uuid.jpg");
        when(mediaAssetRepository.save(any())).thenAnswer(inv -> inv.getArgument(0));

        mediaService.upload(new MediaUploadRequest(
                file, TargetType.SITE, 42L,
                null, null, null, null, null, 10.0, 20.0, false, "admin"));

        ArgumentCaptor<MediaAsset> captor = ArgumentCaptor.forClass(MediaAsset.class);
        verify(mediaAssetRepository).save(captor.capture());
        assertEquals(10.0, captor.getValue().getLatitude());
        assertEquals(20.0, captor.getValue().getLongitude());
    }

    @Test
    void upload_photoWithoutExifGps_leavesCoordinatesNull() throws Exception {
        setBaseUrl();
        byte[] bytes = readTestFixture("photo-without-gps.jpg");
        MockMultipartFile file = new MockMultipartFile("file", "photo-without-gps.jpg", "image/jpeg", bytes);

        when(mediaStorageService.store(anyString(), anyString(), any())).thenReturn("site/42/uuid.jpg");
        when(mediaAssetRepository.save(any())).thenAnswer(inv -> inv.getArgument(0));

        mediaService.upload(new MediaUploadRequest(
                file, TargetType.SITE, 42L,
                null, null, null, null, null, null, null, false, "admin"));

        ArgumentCaptor<MediaAsset> captor = ArgumentCaptor.forClass(MediaAsset.class);
        verify(mediaAssetRepository).save(captor.capture());
        assertNull(captor.getValue().getLatitude());
        assertNull(captor.getValue().getLongitude());
    }

    @Test
    void updateMetadata_manualPin_setsCoordinates() {
        setBaseUrl();
        MediaAsset asset = new MediaAsset();
        asset.setId(1L);
        asset.setTargetType(TargetType.SITE);
        asset.setTargetId(42L);
        asset.setStorageKey("site/42/a.jpg");
        asset.setMimeType("image/jpeg");
        asset.setFileSizeBytes(100L);
        asset.setVisibilityStatus(VisibilityStatus.APPROVED);
        asset.setCreatedAt(Instant.now());
        asset.setUpdatedAt(Instant.now());

        when(mediaAssetRepository.findById(1L)).thenReturn(Optional.of(asset));
        when(mediaAssetRepository.save(any())).thenAnswer(inv -> inv.getArgument(0));

        MediaAssetDTO result = mediaService.updateMetadata(new MediaUpdateRequest(
                1L, null, null, null, null, null, 51.5, 4.5, null, null));

        assertEquals(51.5, result.latitude());
        assertEquals(4.5, result.longitude());
    }

    @Test
    void upload_fileUnderThreshold_isNotResized() throws IOException {
        setBaseUrl();
        MockMultipartFile file = new MockMultipartFile(
                "file", "photo.jpg", "image/jpeg", new byte[]{1, 2, 3});

        when(mediaStorageService.store(anyString(), anyString(), any())).thenReturn("site/42/uuid.jpg");
        when(mediaAssetRepository.save(any())).thenAnswer(inv -> inv.getArgument(0));

        MediaAssetDTO result = mediaService.upload(new MediaUploadRequest(
                file, TargetType.SITE, 42L,
                null, null, null, null, null, null, null, false, "admin"));

        assertFalse(result.resized());
        verifyNoInteractions(imageResizeService);
    }

    @Test
    void upload_fileOverThresholdUnderCeiling_isResizedAndFitsLimit() throws IOException {
        setBaseUrl();
        byte[] oversizedButValidJpeg = padJpegPastThreshold(11L * 1024 * 1024);
        MockMultipartFile file = new MockMultipartFile(
                "file", "photo.jpg", "image/jpeg", oversizedButValidJpeg);

        when(mediaStorageService.store(anyString(), anyString(), any())).thenReturn("site/42/uuid.jpg");
        when(mediaAssetRepository.save(any())).thenAnswer(inv -> inv.getArgument(0));

        MediaAssetDTO result = mediaService.upload(new MediaUploadRequest(
                file, TargetType.SITE, 42L,
                null, null, null, null, null, null, null, false, "admin"));

        assertTrue(result.resized());

        ArgumentCaptor<MediaAsset> captor = ArgumentCaptor.forClass(MediaAsset.class);
        verify(mediaAssetRepository).save(captor.capture());
        assertEquals("image/jpeg", captor.getValue().getMimeType());
        assertTrue(captor.getValue().getFileSizeBytes() <= 10L * 1024 * 1024,
                "resized file should fit under the 10 MB threshold");
    }

    @Test
    void upload_fileOverHardCeiling_rejectedWithoutAttemptingResize() {
        setBaseUrl();
        MockMultipartFile file = new MockMultipartFile(
                "file", "huge.jpg", "image/jpeg", new byte[(int) (51L * 1024 * 1024)]);

        MediaUploadRequest request = new MediaUploadRequest(file, TargetType.SITE, 42L,
                null, null, null, null, null, null, null, false, "admin");

        assertThrows(ResponseStatusException.class, () -> mediaService.upload(request));
        verifyNoInteractions(imageResizeService, mediaStorageService, mediaAssetRepository);
    }

    @Test
    void upload_oversizedCorruptFile_rejectedAsCorrupt() {
        setBaseUrl();
        // Declared size triggers the resize path, but the bytes aren't a real image —
        // ImageIO can't decode it, so it should be rejected rather than crash.
        byte[] garbage = new byte[(int) (11L * 1024 * 1024)];
        MockMultipartFile file = new MockMultipartFile(
                "file", "corrupt.jpg", "image/jpeg", garbage);

        MediaUploadRequest request = new MediaUploadRequest(file, TargetType.SITE, 42L,
                null, null, null, null, null, null, null, false, "admin");

        assertThrows(ResponseStatusException.class, () -> mediaService.upload(request));
        verifyNoInteractions(mediaStorageService, mediaAssetRepository);
    }

    // Builds a small, genuinely decodable JPEG and pads it with trailing zero bytes
    // past the given size — ImageIO stops at the JPEG EOI marker, so the padding is
    // ignored on decode while MultipartFile#getSize() still reports the padded length.
    private byte[] padJpegPastThreshold(long minSize) throws IOException {
        BufferedImage image = new BufferedImage(200, 150, BufferedImage.TYPE_INT_RGB);
        Graphics2D g = image.createGraphics();
        g.setColor(Color.CYAN);
        g.fillRect(0, 0, 200, 150);
        g.dispose();

        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        ImageIO.write(image, "jpg", baos);
        byte[] validJpeg = baos.toByteArray();

        byte[] padded = new byte[(int) minSize];
        System.arraycopy(validJpeg, 0, padded, 0, validJpeg.length);
        return padded;
    }

    private byte[] readTestFixture(String name) throws Exception {
        try (var in = getClass().getClassLoader().getResourceAsStream("media/" + name)) {
            assertNotNull(in, "Test fixture not found: " + name);
            return in.readAllBytes();
        }
    }
}
