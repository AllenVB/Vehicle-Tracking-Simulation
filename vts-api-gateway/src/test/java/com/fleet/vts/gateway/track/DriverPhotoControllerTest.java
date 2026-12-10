package com.fleet.vts.gateway.track;

import com.fleet.vts.gateway.web.PhotoService;
import com.fleet.vts.gateway.web.PhotoStore;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockMultipartFile;

import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * Sürücü fotoğraf yükleme. Oturumsuz, bilinmeyen tür, fazla büyük ve görüntü olmayan dosya
 * hiçbir şey yazılmadan reddedilir; içerik türü istemcinin beyanından değil baytlardan gelir;
 * saatlik tavan aşılınca 429.
 */
class DriverPhotoControllerTest {

    private static final long VEHICLE = 5L;
    private static final byte[] JPEG = {(byte) 0xFF, (byte) 0xD8, (byte) 0xFF, (byte) 0xE0, 0, 0x10, 'J', 'F', 'I', 'F', 0, 1, 2};
    private static final byte[] PNG = {(byte) 0x89, 'P', 'N', 'G', 0x0D, 0x0A, 0x1A, 0x0A, 0, 0, 0, 0x0D, 'I'};

    private final DriverSessionService sessions = mock(DriverSessionService.class);
    private final JdbcTemplate jdbc = mock(JdbcTemplate.class);
    private final PhotoService photos = mock(PhotoService.class);
    private final DriverPhotoController controller = new DriverPhotoController(sessions, jdbc, photos);

    private void signedIn() {
        when(sessions.identify(anyString())).thenReturn(Optional.of(new DriverSessionService.Identity(VEHICLE, "dev")));
        when(jdbc.queryForList(anyString(), eq(Long.class), eq(VEHICLE))).thenReturn(List.of(1L));
    }

    private static MockMultipartFile file(byte[] data, String declaredType) {
        return new MockMultipartFile("file", "x", declaredType, data);
    }

    @Nested
    class Rejections {

        @Test
        void shouldReturn401WithoutSession() throws Exception {
            when(sessions.identify(any())).thenReturn(Optional.empty());

            assertThat(controller.upload(file(JPEG, "image/jpeg"), "PHOTO", null).getStatusCode().value()).isEqualTo(401);
            verifyNoInteractions(jdbc, photos);
        }

        @Test
        void shouldReturn400ForUnknownKind() throws Exception {
            signedIn();

            assertThat(controller.upload(file(JPEG, "image/jpeg"), "VIDEO", "tok").getStatusCode().value()).isEqualTo(400);
            verifyNoInteractions(photos);
        }

        @Test
        void shouldReturn413WhenLargerThanLimit() throws Exception {
            signedIn();
            byte[] big = new byte[PhotoStore.MAX_BYTES + 1];
            System.arraycopy(JPEG, 0, big, 0, JPEG.length);

            assertThat(controller.upload(file(big, "image/jpeg"), "PHOTO", "tok").getStatusCode().value()).isEqualTo(413);
            verifyNoInteractions(photos);
        }

        @Test
        void shouldReturn415WhenBytesAreNotAnImageEvenIfDeclaredAsOne() throws Exception {
            signedIn();
            byte[] html = "<html><script>alert(1)</script></html>".getBytes();

            assertThat(controller.upload(file(html, "image/jpeg"), "PHOTO", "tok").getStatusCode().value()).isEqualTo(415);
            verifyNoInteractions(photos);
        }

        @Test
        void shouldReturn429WhenHourlyQuotaExceeded() throws Exception {
            signedIn();
            when(photos.uploadQuotaExceeded(VEHICLE)).thenReturn(true);

            assertThat(controller.upload(file(JPEG, "image/jpeg"), "PHOTO", "tok").getStatusCode().value()).isEqualTo(429);
        }
    }

    @Nested
    class Upload {

        @Test
        void shouldStoreWithSniffedTypeForOwnVehicleAndReturnId() throws Exception {
            signedIn();
            when(photos.create(eq(1L), eq(VEHICLE), eq("SIGNATURE"), eq("image/png"), any())).thenReturn(42L);

            ResponseEntity<Map<String, Object>> res =
                    controller.upload(file(PNG, "application/octet-stream"), "signature", "tok");

            assertThat(res.getStatusCode().value()).isEqualTo(201);
            assertThat(res.getBody()).containsEntry("photoId", 42L);
        }
    }

    @Nested
    class Sniff {

        @Test
        void shouldRecognizeJpegPngWebpAndRejectOthers() {
            byte[] webp = {'R', 'I', 'F', 'F', 0, 0, 0, 0, 'W', 'E', 'B', 'P'};

            assertThat(PhotoStore.sniffType(JPEG)).isEqualTo("image/jpeg");
            assertThat(PhotoStore.sniffType(PNG)).isEqualTo("image/png");
            assertThat(PhotoStore.sniffType(webp)).isEqualTo("image/webp");
            assertThat(PhotoStore.sniffType("GIF89a......".getBytes())).isNull();
            assertThat(PhotoStore.sniffType(new byte[3])).isNull();
            assertThat(PhotoStore.sniffType(null)).isNull();
        }
    }
}
