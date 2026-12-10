package com.fleet.vts.gateway.web;

import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.oauth2.jwt.Jwt;

import java.util.Collections;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * Görev atama (admin). Eksik alan, geçersiz konum ve fazla durak veritabanına hiç dokunmadan
 * reddedilir; başka tenant'ın aracına görev atanamaz (araç sayımı 0 → 404); eski tek-hedef biçimi
 * tek duraklı göreve çevrilir; iptal, aktif olmayan/başka tenant görevinde 404 verir.
 */
class JobControllerTest {

    private final JdbcTemplate jdbc = mock(JdbcTemplate.class);
    private final PositionReader positions = mock(PositionReader.class);
    private final JobStopService stops = mock(JobStopService.class);
    private final PhotoService photos = mock(PhotoService.class);
    private final JobController controller = new JobController(jdbc, positions, stops, photos);

    private static final Jwt JWT = Jwt.withTokenValue("t").header("alg", "none")
            .subject("admin").claim("tenantId", 1L).build();

    private static JobController.StopRequest at(String label, double lat, double lon) {
        return new JobController.StopRequest(label, lat, lon);
    }

    @Nested
    class Validation {

        @Test
        void shouldRejectMissingTitleWithoutTouchingDatabase() {
            ResponseEntity<Map<String, Object>> res = controller.create(JWT,
                    new JobController.CreateRequest(7L, "  ", "Depo", 41.0, 29.0));

            assertThat(res.getStatusCode().value()).isEqualTo(400);
            verifyNoInteractions(jdbc, stops);
        }

        @Test
        void shouldRejectOutOfRangeLegacyDestinationWithoutTouchingDatabase() {
            ResponseEntity<Map<String, Object>> res = controller.create(JWT,
                    new JobController.CreateRequest(7L, "Teslimat", "Depo", 200.0, 29.0));

            assertThat(res.getStatusCode().value()).isEqualTo(400);
            verifyNoInteractions(jdbc, stops);
        }

        @Test
        void shouldRejectWhenAnyStopIsInvalid() {
            ResponseEntity<Map<String, Object>> res = controller.create(JWT, new JobController.CreateRequest(
                    7L, "Dağıtım", null, null, null, List.of(at("A", 41.0, 29.0), at("B", 41.0, Double.NaN))));

            assertThat(res.getStatusCode().value()).isEqualTo(400);
            verifyNoInteractions(jdbc, stops);
        }

        @Test
        void shouldRejectMoreThanMaxStops() {
            List<JobController.StopRequest> many =
                    Collections.nCopies(JobStopService.MAX_STOPS + 1, at("X", 41.0, 29.0));

            ResponseEntity<Map<String, Object>> res = controller.create(JWT,
                    new JobController.CreateRequest(7L, "Dağıtım", null, null, null, many));

            assertThat(res.getStatusCode().value()).isEqualTo(400);
            verifyNoInteractions(jdbc, stops);
        }
    }

    @Nested
    class Create {

        @Test
        void shouldReturn404WhenVehicleIsNotInTenant() {
            when(jdbc.queryForObject(anyString(), eq(Integer.class), any(), any())).thenReturn(0);

            ResponseEntity<Map<String, Object>> res = controller.create(JWT,
                    new JobController.CreateRequest(7L, "Teslimat", "Depo", 41.0, 29.0));

            assertThat(res.getStatusCode().value()).isEqualTo(404);
            verifyNoInteractions(stops);
        }

        @Test
        void shouldTurnLegacyDestinationIntoSingleStopJob() {
            when(jdbc.queryForObject(anyString(), eq(Integer.class), any(), any())).thenReturn(1);
            List<JobStopService.StopInput> expected = List.of(new JobStopService.StopInput("Kadıköy", 40.99, 29.02));
            when(stops.createJob(1L, 7L, "Teslimat", expected)).thenReturn(99L);

            ResponseEntity<Map<String, Object>> res = controller.create(JWT,
                    new JobController.CreateRequest(7L, " Teslimat ", "Kadıköy", 40.99, 29.02));

            assertThat(res.getStatusCode().value()).isEqualTo(201);
            assertThat(res.getBody()).containsEntry("jobId", 99L).containsEntry("stopCount", 1);
        }

        @Test
        void shouldCreateMultiStopJobInGivenOrderWithTrimmedLabels() {
            when(jdbc.queryForObject(anyString(), eq(Integer.class), any(), any())).thenReturn(1);
            when(stops.createJob(anyLong(), anyLong(), anyString(), any())).thenReturn(5L);

            ResponseEntity<Map<String, Object>> res = controller.create(JWT, new JobController.CreateRequest(
                    7L, "Dağıtım", null, null, null,
                    List.of(at(" Depo ", 41.0, 29.0), at("", 41.1, 29.1), at("Müşteri", 41.2, 29.2))));

            assertThat(res.getStatusCode().value()).isEqualTo(201);
            assertThat(res.getBody()).containsEntry("stopCount", 3);
            verify(stops).createJob(1L, 7L, "Dağıtım", List.of(
                    new JobStopService.StopInput("Depo", 41.0, 29.0),
                    new JobStopService.StopInput(null, 41.1, 29.1),      // boş etiket → null
                    new JobStopService.StopInput("Müşteri", 41.2, 29.2)));
        }
    }

    @Nested
    class Cancel {

        @Test
        void shouldReturn404WhenNothingActiveMatched() {
            when(jdbc.update(anyString(), any(Object[].class))).thenReturn(0);

            assertThat(controller.cancel(JWT, 5L).getStatusCode().value()).isEqualTo(404);
        }

        @Test
        void shouldReturn204WhenActiveJobCancelled() {
            when(jdbc.update(anyString(), any(Object[].class))).thenReturn(1);

            assertThat(controller.cancel(JWT, 5L).getStatusCode().value()).isEqualTo(204);
        }
    }
}
