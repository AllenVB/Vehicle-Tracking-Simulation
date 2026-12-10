package com.fleet.vts.gateway.track;

import com.fleet.vts.gateway.repository.ReportingQueryRepository;
import com.fleet.vts.gateway.web.GeoEta;
import com.fleet.vts.gateway.web.ScorecardService;
import com.fleet.vts.gateway.web.ShareTokenService;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Sürücü uygulamasının "kendine dönük" uçları: kendi karnesi, en yakın akaryakıt istasyonları ve
 * kendi aracının canlı konum paylaşım linki. {@code /api/v1/track} ailesi gibi JWT'siz; kimlik
 * {@code X-Device-Session} ile çözülür, böylece sürücü yalnızca tuttuğu aracın verisine erişir
 * (başka araç kimliği parametre olarak hiç alınmaz).
 */
@RestController
@RequestMapping("/api/v1/track")
public class DriverInsightsController {

    static final int TREND_DAYS = 7;
    static final int RECENT_LIMIT = 5;
    static final int NEAREST_FUEL_LIMIT = 3;
    /** Var olan link en az bu kadar daha geçerliyse yeniden kullanılır (yoksa yenisi üretilir). */
    static final Duration SHARE_MIN_REMAINING = Duration.ofHours(1);

    private final DriverSessionService sessions;
    private final JdbcTemplate jdbc;
    private final ScorecardService scorecard;
    private final ReportingQueryRepository reporting;
    private final ShareTokenService shareTokens;
    private final ZoneId zone;

    public DriverInsightsController(DriverSessionService sessions, JdbcTemplate jdbc,
                                    ScorecardService scorecard, ReportingQueryRepository reporting,
                                    ShareTokenService shareTokens,
                                    @Value("${vts.driver.time-zone:Europe/Istanbul}") String zone) {
        this.sessions = sessions;
        this.jdbc = jdbc;
        this.scorecard = scorecard;
        this.reporting = reporting;
        this.shareTokens = shareTokens;
        this.zone = ZoneId.of(zone);
    }

    public record DriverScorecard(int score, String grade, int rank, int fleetSize, int fleetAverage,
                                  long violations, long severe, int windowDays,
                                  List<ScorecardService.DayCount> trend,
                                  List<ScorecardService.RecentViolation> recent) {
    }

    public record NearbyFuelStation(String name, String brand, double lat, double lon, double distanceKm) {
    }

    public record ShareLink(String token, Instant expiresAt, String path) {
    }

    /** Sürücünün kendi karnesi: puan, sıra, filo ortalaması, son 7 gün eğilimi ve son ihlaller. */
    @GetMapping("/scorecard")
    public ResponseEntity<DriverScorecard> scorecard(
            @RequestHeader(value = "X-Device-Session", required = false) String session) {
        Optional<DriverSessionService.Identity> id = sessions.identify(session);
        if (id.isEmpty()) {
            return ResponseEntity.status(401).build();
        }
        long vehicleId = id.get().vehicleId();
        Long tenant = tenantOf(vehicleId);
        if (tenant == null) {
            return ResponseEntity.notFound().build();
        }

        List<Map<String, Object>> ranking = scorecard.ranking(tenant);
        Optional<Map<String, Object>> mine = ranking.stream()
                .filter(r -> ((Number) r.get("vehicleId")).longValue() == vehicleId)
                .findFirst();
        if (mine.isEmpty()) {
            return ResponseEntity.notFound().build();
        }
        int fleetAverage = (int) Math.round(ranking.stream()
                .mapToInt(r -> (int) r.get("score")).average().orElse(0));
        Map<String, Object> m = mine.get();

        return ResponseEntity.ok(new DriverScorecard(
                (int) m.get("score"),
                (String) m.get("grade"),
                (int) m.get("rank"),
                ranking.size(),
                fleetAverage,
                ((Number) m.get("violations")).longValue(),
                ((Number) m.get("severe")).longValue(),
                ScorecardService.WINDOW_DAYS,
                scorecard.dailyCounts(vehicleId, tenant, zone, TREND_DAYS),
                scorecard.recent(vehicleId, tenant, RECENT_LIMIT)));
    }

    /** Verilen konuma kuş uçuşu en yakın akaryakıt istasyonları (kiracının istasyon listesinden). */
    @GetMapping("/fuel-stations/nearest")
    public ResponseEntity<List<NearbyFuelStation>> nearestFuel(
            @RequestParam(required = false) Double lat,
            @RequestParam(required = false) Double lon,
            @RequestHeader(value = "X-Device-Session", required = false) String session) {
        Optional<DriverSessionService.Identity> id = sessions.identify(session);
        if (id.isEmpty()) {
            return ResponseEntity.status(401).build();
        }
        if (lat == null || lon == null || !Double.isFinite(lat) || !Double.isFinite(lon)
                || Math.abs(lat) > 90 || Math.abs(lon) > 180) {
            return ResponseEntity.badRequest().build();
        }
        Long tenant = tenantOf(id.get().vehicleId());
        if (tenant == null) {
            return ResponseEntity.notFound().build();
        }

        List<NearbyFuelStation> nearest = reporting.findFuelStations(tenant).stream()
                .map(s -> new NearbyFuelStation(s.name(), s.brand(), s.lat(), s.lon(),
                        Math.round(GeoEta.haversineKm(lat, lon, s.lat(), s.lon()) * 10) / 10.0))
                .sorted(Comparator.comparingDouble(NearbyFuelStation::distanceKm))
                .limit(NEAREST_FUEL_LIMIT)
                .toList();
        return ResponseEntity.ok(nearest);
    }

    /**
     * Sürücü kendi aracının 24 saatlik canlı konum linkini alır (ör. müşteriye göndermek için).
     * Geçerli bir link zaten varsa o döner — tekrar basmak yeni satır üretmez.
     */
    @PostMapping("/share")
    public ResponseEntity<ShareLink> share(
            @RequestHeader(value = "X-Device-Session", required = false) String session) {
        Optional<DriverSessionService.Identity> id = sessions.identify(session);
        if (id.isEmpty()) {
            return ResponseEntity.status(401).build();
        }
        long vehicleId = id.get().vehicleId();
        Long tenant = tenantOf(vehicleId);
        if (tenant == null) {
            return ResponseEntity.notFound().build();
        }
        ShareTokenService.ShareToken t = shareTokens.activeOrCreate(vehicleId, tenant, SHARE_MIN_REMAINING);
        return ResponseEntity.ok(new ShareLink(t.token(), t.expiresAt().toInstant(), "/share.html?t=" + t.token()));
    }

    private Long tenantOf(long vehicleId) {
        List<Long> rows = jdbc.queryForList("SELECT tenant_id FROM vehicle WHERE id = ?", Long.class, vehicleId);
        return rows.isEmpty() ? null : rows.get(0);
    }
}
