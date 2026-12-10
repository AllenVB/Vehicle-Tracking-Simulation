package com.fleet.vts.gateway.track;

import com.fleet.vts.gateway.web.JobStopService;
import com.fleet.vts.gateway.web.PositionReader;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.List;
import java.util.Map;
import java.util.Optional;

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
 * Sürücünün görevini ilerlettiği uçlar. Kimlik {@code X-Device-Session}'dan gelir; durum sabit
 * izin listesinden olmalı; her işlem oturumdaki araca kilitli (servis, aracın olmayan ya da
 * aktif olmayan görevde NOT_FOUND döner → 404) ve sıra atlanamaz (NOT_CURRENT → 409).
 */
@SuppressWarnings("unchecked")
class DriverJobControllerTest {

    private static final long VEHICLE = 5L;

    private final DriverSessionService sessions = mock(DriverSessionService.class);
    private final JdbcTemplate jdbc = mock(JdbcTemplate.class);
    private final PositionReader positions = mock(PositionReader.class);
    private final JobStopService stops = mock(JobStopService.class);
    private final DriverJobController controller = new DriverJobController(sessions, jdbc, positions, stops);

    private void signedIn() {
        when(sessions.identify(anyString())).thenReturn(Optional.of(new DriverSessionService.Identity(VEHICLE, "dev")));
    }

    private static JobStopService.Stop stop(long id, int seq, String status) {
        return new JobStopService.Stop(id, seq, "D" + seq, 41.0 + seq / 100.0, 29.0, status, null, null, null, null);
    }

    @Nested
    class WithoutSession {

        @Test
        void shouldReturn401AndTouchNothingWhenNoSession() {
            when(sessions.identify(any())).thenReturn(Optional.empty());

            assertThat(controller.setStatus(1L, new DriverJobController.StatusRequest("EN_ROUTE"), null)
                    .getStatusCode().value()).isEqualTo(401);
            assertThat(controller.completeStop(1L, 2L, null, null).getStatusCode().value()).isEqualTo(401);
            assertThat(controller.history(null).getStatusCode().value()).isEqualTo(401);
            assertThat(controller.current(null).getStatusCode().value()).isEqualTo(401);

            verifyNoInteractions(jdbc, stops);
        }
    }

    @Nested
    class Status {

        @Test
        void shouldRejectUnknownStatusWithoutTouchingDatabase() {
            signedIn();

            ResponseEntity<?> res = controller.setStatus(1L, new DriverJobController.StatusRequest("HACK"), "tok");

            assertThat(res.getStatusCode().value()).isEqualTo(400);
            verifyNoInteractions(jdbc, stops);
        }

        @Test
        void shouldReturn404WhenStartingJobThatIsNotThisVehiclesOrNotStartable() {
            signedIn();
            when(jdbc.update(anyString(), any(), any())).thenReturn(0);

            ResponseEntity<?> res = controller.setStatus(9L, new DriverJobController.StatusRequest("en_route"), "tok");

            assertThat(res.getStatusCode().value()).isEqualTo(404);
            verify(jdbc).update(anyString(), eq(9L), eq(VEHICLE));
        }

        @Test
        void shouldMarkCurrentStopArrivedViaServiceWhenArrived() {
            signedIn();
            when(stops.arrive(1L, VEHICLE)).thenReturn(
                    new JobStopService.StepResult(JobStopService.Outcome.OK, "ARRIVED", 11L));

            ResponseEntity<?> res = controller.setStatus(1L, new DriverJobController.StatusRequest("ARRIVED"), "tok");

            assertThat(res.getStatusCode().value()).isEqualTo(200);
            assertThat((Map<String, Object>) res.getBody()).containsEntry("status", "ARRIVED");
        }

        @Test
        void shouldCompleteCurrentStopWithoutProofWhenDone() {
            signedIn();
            when(stops.complete(1L, null, VEHICLE, null, null, List.of())).thenReturn(
                    new JobStopService.StepResult(JobStopService.Outcome.OK, "DONE", null));

            ResponseEntity<?> res = controller.setStatus(1L, new DriverJobController.StatusRequest("done"), "tok");

            assertThat(res.getStatusCode().value()).isEqualTo(200);
            assertThat((Map<String, Object>) res.getBody()).containsEntry("status", "DONE").containsEntry("jobId", 1L);
        }
    }

    @Nested
    class CompleteStop {

        @Test
        void shouldPassProofOfDeliveryForOwnVehicleAndReturnNextStop() {
            signedIn();
            List<Long> photoIds = List.of(7L, 8L);
            when(stops.complete(1L, 2L, VEHICLE, "Ayşe", "kapıya", photoIds)).thenReturn(
                    new JobStopService.StepResult(JobStopService.Outcome.OK, "EN_ROUTE", 3L));

            ResponseEntity<?> res = controller.completeStop(1L, 2L,
                    new DriverJobController.CompleteRequest("Ayşe", "kapıya", photoIds), "tok");

            assertThat(res.getStatusCode().value()).isEqualTo(200);
            assertThat((Map<String, Object>) res.getBody())
                    .containsEntry("status", "EN_ROUTE").containsEntry("nextStopId", 3L);
        }

        @Test
        void shouldReturn409WhenStopIsNotTheCurrentOne() {
            signedIn();
            when(stops.complete(anyLong(), any(), anyLong(), any(), any(), any())).thenReturn(
                    new JobStopService.StepResult(JobStopService.Outcome.NOT_CURRENT, null, null));

            assertThat(controller.completeStop(1L, 3L, null, "tok").getStatusCode().value()).isEqualTo(409);
        }

        @Test
        void shouldReturn404WhenJobIsNotThisVehicles() {
            signedIn();
            when(stops.complete(anyLong(), any(), anyLong(), any(), any(), any())).thenReturn(
                    new JobStopService.StepResult(JobStopService.Outcome.NOT_FOUND, null, null));

            assertThat(controller.completeStop(99L, 3L, null, "tok").getStatusCode().value()).isEqualTo(404);
        }
    }

    @Nested
    class Current {

        @Test
        void shouldReturnEmptyBodyWhenNoActiveJob() {
            signedIn();
            when(jdbc.queryForList(anyString(), eq(VEHICLE))).thenReturn(List.of());

            ResponseEntity<Map<String, Object>> res = controller.current("tok");

            assertThat(res.getStatusCode().value()).isEqualTo(200);
            assertThat(res.getBody()).isEmpty();
            verifyNoInteractions(positions);
        }

        @Test
        void shouldTargetFirstUndeliveredStopAndReportProgress() {
            signedIn();
            when(jdbc.queryForList(anyString(), eq(VEHICLE)))
                    .thenReturn(List.of(Map.of("id", 1L, "title", "Dağıtım", "status", "EN_ROUTE")));
            when(stops.stops(1L)).thenReturn(List.of(stop(10L, 1, "DONE"), stop(11L, 2, "PENDING"), stop(12L, 3, "PENDING")));
            when(positions.read(VEHICLE)).thenReturn(new PositionReader.Pos(null, null, null));

            Map<String, Object> body = controller.current("tok").getBody();

            assertThat(body).containsEntry("currentStopId", 11L)
                    .containsEntry("destLabel", "D2")
                    .containsEntry("stopCount", 3)
                    .containsEntry("doneCount", 1L);
            assertThat((List<Map<String, Object>>) body.get("stops")).hasSize(3);
            assertThat(body).doesNotContainKey("etaMin");   // konum bilinmiyor
        }
    }
}
