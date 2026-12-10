package com.fleet.vts.gateway.web;

import com.fleet.vts.testsupport.VtsContainers;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import java.time.Duration;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Sürücü uygulamasının karne/paylaşım uçlarının kullandığı özel sorgular, gerçek DB'ye karşı:
 * yerel takvim gününe göre günlük ihlal sayımı (boş günler 0), en yeni ihlaller ve paylaşım
 * tokeninin yeniden kullanımı. Plaka önekiyle temizle-sonra-ekle → tekrar koşulabilir.
 */
class DriverInsightsQueriesIT {

    private static final ZoneId IST = ZoneId.of("Europe/Istanbul");
    private static JdbcTemplate jdbc;
    private static long vehicle;
    private static long shareVehicle;

    @BeforeAll
    static void seed() {
        jdbc = new JdbcTemplate(new DriverManagerDataSource(
                VtsContainers.postgresJdbcUrl(), VtsContainers.postgresUsername(), VtsContainers.postgresPassword()));

        jdbc.update("DELETE FROM violation WHERE vehicle_id IN (SELECT id FROM vehicle WHERE plate LIKE 'IT-INSIGHT-%')");
        jdbc.update("DELETE FROM vehicle_share_token WHERE vehicle_id IN (SELECT id FROM vehicle WHERE plate LIKE 'IT-INSIGHT-%')");
        jdbc.update("DELETE FROM vehicle WHERE plate LIKE 'IT-INSIGHT-%'");

        vehicle = insertVehicle("IT-INSIGHT-A");
        shareVehicle = insertVehicle("IT-INSIGHT-S");

        violation(vehicle, "SPEED_LIMIT", "HIGH", "now() - interval '10 minutes'");
        violation(vehicle, "HARSH_BRAKE", "MEDIUM", "now() - interval '5 minutes'");
        violation(vehicle, "SPEED_LIMIT", "LOW", "now() - interval '2 days'");
        violation(vehicle, "SPEED_LIMIT", "LOW", "now() - interval '20 days'");   // 7 gün penceresi dışında
    }

    private static long insertVehicle(String plate) {
        return jdbc.queryForObject("INSERT INTO vehicle (tenant_id, plate, fuel_type, status, odometer_km) "
                + "VALUES (1, ?, 'GASOLINE', 'ACTIVE', 0) RETURNING id", Long.class, plate);
    }

    private static void violation(long vehicleId, String type, String severity, String occurredAtSql) {
        jdbc.update("INSERT INTO violation (tenant_id, vehicle_id, rule_id, rule_code, type, severity, occurred_at) "
                + "VALUES (1, ?, 10, ?, ?, ?, " + occurredAtSql + ")", vehicleId, type, type, severity);
    }

    private static long tokenRows() {
        return jdbc.queryForObject("SELECT count(*) FROM vehicle_share_token WHERE vehicle_id = ?", Long.class, shareVehicle);
    }

    @Nested
    class DailyCounts {

        @Test
        void shouldReturnExactlySevenLocalDaysOldestFirstWithZeroFilledGaps() {
            List<ScorecardService.DayCount> days = new ScorecardService(jdbc).dailyCounts(vehicle, 1L, IST, 7);

            assertThat(days).hasSize(7);
            assertThat(days.get(6).day()).isEqualTo(LocalDate.now(IST));
            assertThat(days.get(0).day()).isEqualTo(LocalDate.now(IST).minusDays(6));
            // 20 gün önceki ihlal pencere dışında: toplam 3.
            assertThat(days.stream().mapToLong(ScorecardService.DayCount::count).sum()).isEqualTo(3L);
            assertThat(days).anySatisfy(d -> assertThat(d.count()).isZero());
        }
    }

    @Nested
    class Recent {

        @Test
        void shouldReturnNewestFirstAndRespectLimit() {
            List<ScorecardService.RecentViolation> recent = new ScorecardService(jdbc).recent(vehicle, 1L, 2);

            assertThat(recent).hasSize(2);
            assertThat(recent).extracting(ScorecardService.RecentViolation::type)
                    .containsExactly("HARSH_BRAKE", "SPEED_LIMIT");
            assertThat(recent.get(0).at()).isAfter(recent.get(1).at());
        }

        @Test
        void shouldNotLeakOtherTenantsViolations() {
            assertThat(new ScorecardService(jdbc).recent(vehicle, 999L, 5)).isEmpty();
        }
    }

    @Nested
    class ShareTokens {

        @Test
        void shouldReuseLiveTokenInsteadOfCreatingNewRow() {
            ShareTokenService svc = new ShareTokenService(jdbc);

            ShareTokenService.ShareToken first = svc.activeOrCreate(shareVehicle, 1L, Duration.ofHours(1));
            long rowsAfterFirst = tokenRows();
            ShareTokenService.ShareToken second = svc.activeOrCreate(shareVehicle, 1L, Duration.ofHours(1));

            assertThat(second.token()).isEqualTo(first.token());
            assertThat(tokenRows()).isEqualTo(rowsAfterFirst);   // test sırasından bağımsız: satır eklenmedi
        }

        @Test
        void shouldCreateNewTokenWhenExistingOneExpiresTooSoon() {
            ShareTokenService svc = new ShareTokenService(jdbc);
            ShareTokenService.ShareToken live = svc.activeOrCreate(shareVehicle, 1L, Duration.ofHours(1));

            // Var olan token 24 saatten az kaldığı için 25 saat isteyince yenisi üretilmeli.
            ShareTokenService.ShareToken fresh = svc.activeOrCreate(shareVehicle, 1L, Duration.ofHours(25));

            assertThat(fresh.token()).isNotEqualTo(live.token());
        }
    }
}
