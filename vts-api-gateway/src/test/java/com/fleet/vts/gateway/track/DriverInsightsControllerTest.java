package com.fleet.vts.gateway.track;

import com.fleet.vts.gateway.repository.ReportingQueryRepository;
import com.fleet.vts.gateway.web.ScorecardService;
import com.fleet.vts.gateway.web.ShareTokenService;
import com.fleet.vts.gateway.web.dto.FuelStationDto;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;

import java.time.Duration;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * Sürücünün kendine dönük uçları (karne, en yakın akaryakıt, paylaşım linki). Kimlik yalnızca
 * {@code X-Device-Session}'dan gelir; oturum yoksa hiçbir servise/DB'ye dokunulmaz ve sürücü
 * yalnızca kendi aracının verisini görür.
 */
class DriverInsightsControllerTest {

    private static final long VEHICLE = 5L;
    private static final long TENANT = 1L;

    private final DriverSessionService sessions = mock(DriverSessionService.class);
    private final JdbcTemplate jdbc = mock(JdbcTemplate.class);
    private final ScorecardService scorecard = mock(ScorecardService.class);
    private final ReportingQueryRepository reporting = mock(ReportingQueryRepository.class);
    private final ShareTokenService shareTokens = mock(ShareTokenService.class);
    private final DriverInsightsController controller = new DriverInsightsController(
            sessions, jdbc, scorecard, reporting, shareTokens, "Europe/Istanbul");

    private void signedIn() {
        when(sessions.identify(anyString())).thenReturn(Optional.of(new DriverSessionService.Identity(VEHICLE, "dev")));
        when(jdbc.queryForList(anyString(), eq(Long.class), eq(VEHICLE))).thenReturn(List.of(TENANT));
    }

    private static Map<String, Object> row(long vehicleId, String plate, int score, int rank, long violations) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("vehicleId", vehicleId);
        m.put("plate", plate);
        m.put("score", score);
        m.put("grade", ScorecardService.grade(score));
        m.put("violations", violations);
        m.put("severe", 0L);
        m.put("rank", rank);
        return m;
    }

    @Nested
    class WithoutSession {

        @Test
        void shouldReturn401AndTouchNothingWhenNoSession() {
            when(sessions.identify(any())).thenReturn(Optional.empty());

            assertThat(controller.scorecard(null).getStatusCode().value()).isEqualTo(401);
            assertThat(controller.nearestFuel(41.0, 29.0, null).getStatusCode().value()).isEqualTo(401);
            assertThat(controller.share(null).getStatusCode().value()).isEqualTo(401);

            verifyNoInteractions(jdbc, scorecard, reporting, shareTokens);
        }
    }

    @Nested
    class Scorecard {

        @Test
        void shouldReturnOwnRowWithFleetAverageAndSizeWhenSignedIn() {
            signedIn();
            when(scorecard.ranking(TENANT)).thenReturn(List.of(
                    row(9L, "AA", 100, 1, 0),
                    row(VEHICLE, "MINE", 90, 2, 1),
                    row(7L, "BB", 50, 3, 5)));
            List<ScorecardService.DayCount> trend = List.of(new ScorecardService.DayCount(LocalDate.of(2026, 12, 10), 1));
            when(scorecard.dailyCounts(VEHICLE, TENANT, ZoneId.of("Europe/Istanbul"), DriverInsightsController.TREND_DAYS))
                    .thenReturn(trend);
            when(scorecard.recent(VEHICLE, TENANT, DriverInsightsController.RECENT_LIMIT)).thenReturn(List.of());

            ResponseEntity<DriverInsightsController.DriverScorecard> res = controller.scorecard("tok");

            assertThat(res.getStatusCode().value()).isEqualTo(200);
            DriverInsightsController.DriverScorecard body = res.getBody();
            assertThat(body).isNotNull();
            assertThat(body.score()).isEqualTo(90);
            assertThat(body.grade()).isEqualTo("A");
            assertThat(body.rank()).isEqualTo(2);
            assertThat(body.fleetSize()).isEqualTo(3);
            assertThat(body.fleetAverage()).isEqualTo(80);          // (100+90+50)/3
            assertThat(body.violations()).isEqualTo(1L);
            assertThat(body.windowDays()).isEqualTo(ScorecardService.WINDOW_DAYS);
            assertThat(body.trend()).isEqualTo(trend);
        }

        @Test
        void shouldReturn404WhenVehicleNoLongerExists() {
            when(sessions.identify(anyString())).thenReturn(Optional.of(new DriverSessionService.Identity(VEHICLE, "dev")));
            when(jdbc.queryForList(anyString(), eq(Long.class), eq(VEHICLE))).thenReturn(List.of());

            assertThat(controller.scorecard("tok").getStatusCode().value()).isEqualTo(404);
            verifyNoInteractions(scorecard);
        }
    }

    @Nested
    class NearestFuel {

        @Test
        void shouldReturn400WhenCoordinatesMissingOrOutOfRange() {
            signedIn();

            assertThat(controller.nearestFuel(null, 29.0, "tok").getStatusCode().value()).isEqualTo(400);
            assertThat(controller.nearestFuel(91.0, 29.0, "tok").getStatusCode().value()).isEqualTo(400);
            assertThat(controller.nearestFuel(41.0, -181.0, "tok").getStatusCode().value()).isEqualTo(400);
            assertThat(controller.nearestFuel(Double.NaN, 29.0, "tok").getStatusCode().value()).isEqualTo(400);
            verifyNoInteractions(reporting);
        }

        @Test
        void shouldReturnClosestStationsFirstLimitedAndRoundedWhenSignedIn() {
            signedIn();
            when(reporting.findFuelStations(TENANT)).thenReturn(List.of(
                    new FuelStationDto("Far", "X", 41.10, 29.00),
                    new FuelStationDto("Near", "Y", 41.001, 29.00),
                    new FuelStationDto("Mid", "Z", 41.02, 29.00),
                    new FuelStationDto("Farthest", "W", 41.50, 29.00)));

            ResponseEntity<List<DriverInsightsController.NearbyFuelStation>> res = controller.nearestFuel(41.0, 29.0, "tok");

            assertThat(res.getStatusCode().value()).isEqualTo(200);
            assertThat(res.getBody()).extracting(DriverInsightsController.NearbyFuelStation::name)
                    .containsExactly("Near", "Mid", "Far");
            assertThat(res.getBody().get(0).distanceKm()).isEqualTo(0.1);   // ~111 m → 0.1 km
        }
    }

    @Nested
    class Share {

        @Test
        void shouldReuseOrCreateTokenForOwnVehicleAndReturnSharePath() {
            signedIn();
            OffsetDateTime exp = OffsetDateTime.parse("2026-12-11T10:00:00Z");
            when(shareTokens.activeOrCreate(eq(VEHICLE), eq(TENANT), any(Duration.class)))
                    .thenReturn(new ShareTokenService.ShareToken("abc", exp));

            ResponseEntity<DriverInsightsController.ShareLink> res = controller.share("tok");

            assertThat(res.getStatusCode().value()).isEqualTo(200);
            assertThat(res.getBody()).isNotNull();
            assertThat(res.getBody().token()).isEqualTo("abc");
            assertThat(res.getBody().path()).isEqualTo("/share.html?t=abc");
            assertThat(res.getBody().expiresAt()).isEqualTo(exp.toInstant());
            verify(shareTokens).activeOrCreate(VEHICLE, TENANT, DriverInsightsController.SHARE_MIN_REMAINING);
        }
    }
}
