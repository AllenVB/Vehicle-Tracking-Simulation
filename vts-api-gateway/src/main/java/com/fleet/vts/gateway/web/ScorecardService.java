package com.fleet.vts.gateway.web;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Araç/sürücü karnesi hesabı — operatör paneli ({@link ScorecardController}) ve sürücü
 * uygulaması (kendi karnesi) aynı puanlamayı kullansın diye tek yerde.
 *
 * <p>Son {@value #WINDOW_DAYS} günün ihlallerinden her araca 0-100 güvenlik puanı ve harf notu
 * üretir; puan 100'den başlar, her ihlal ağırlığınca düşürür. İhlali olmayan araç 100 (A) alır.
 * Her araç bir sürücüye karşılık geldiği için sıralama pratikte sürücü sıralamasıdır.
 */
@Service
public class ScorecardService {

    public static final int WINDOW_DAYS = 30;
    private static final int PENALTY_SEVERE = 10;
    private static final int PENALTY_MEDIUM = 5;
    private static final int PENALTY_LOW = 2;

    private final JdbcTemplate jdbc;

    public ScorecardService(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** Kiracının tüm araçları, en yüksek puandan en düşüğe; her satırda {@code rank} (1'den). */
    public List<Map<String, Object>> ranking(long tenantId) {
        List<Map<String, Object>> rows = jdbc.query("""
                        SELECT v.id, v.plate,
                               count(vi.id)                                                          AS total,
                               count(vi.id) FILTER (WHERE upper(vi.severity) IN ('HIGH','CRITICAL')) AS high,
                               count(vi.id) FILTER (WHERE upper(vi.severity) IN ('MEDIUM','WARNING','WARN')) AS med
                        FROM vehicle v
                        LEFT JOIN violation vi
                               ON vi.vehicle_id = v.id AND vi.tenant_id = v.tenant_id
                              AND vi.occurred_at > now() - make_interval(days => ?)
                        WHERE v.tenant_id = ?
                        GROUP BY v.id, v.plate
                        """,
                (rs, i) -> {
                    long total = rs.getLong("total"), high = rs.getLong("high"), med = rs.getLong("med");
                    int score = score(total, high, med);
                    Map<String, Object> m = new LinkedHashMap<>();
                    m.put("vehicleId", rs.getLong("id"));
                    m.put("plate", rs.getString("plate"));
                    m.put("score", score);
                    m.put("grade", grade(score));
                    m.put("violations", total);
                    m.put("severe", high);
                    return m;
                }, WINDOW_DAYS, tenantId);

        // En yüksek puan önce; eşitlikte az ihlal, sonra plaka.
        List<Map<String, Object>> out = new ArrayList<>(rows);
        out.sort(Comparator
                .comparingInt((Map<String, Object> m) -> (int) m.get("score")).reversed()
                .thenComparingLong(m -> (long) m.get("violations"))
                .thenComparing(m -> String.valueOf(m.get("plate"))));
        for (int i = 0; i < out.size(); i++) {
            out.get(i).put("rank", i + 1);
        }
        return out;
    }

    /** Bir günün ihlal sayısı (yerel takvim günü). */
    public record DayCount(LocalDate day, long count) {
    }

    /** Sürücüye gösterilecek tek ihlal: ne, ne kadar ağır, ne zaman; ölçülen/eşik değer varsa. */
    public record RecentViolation(String type, String severity, Instant at, BigDecimal value, BigDecimal threshold) {
    }

    /**
     * Aracın son {@code days} takvim gününün ({@code zone}'a göre) günlük ihlal sayıları, eskiden
     * yeniye; ihlalsiz günler 0 ile doldurulur — grafik her zaman tam {@code days} çubuk çizer.
     */
    public List<DayCount> dailyCounts(long vehicleId, long tenantId, ZoneId zone, int days) {
        LocalDate today = LocalDate.now(zone);
        LocalDate first = today.minusDays(days - 1L);
        OffsetDateTime from = first.atStartOfDay(zone).toOffsetDateTime();
        Map<LocalDate, Long> byDay = new HashMap<>();
        jdbc.query("""
                        SELECT (occurred_at AT TIME ZONE ?)::date AS d, count(*) AS n
                        FROM violation
                        WHERE vehicle_id = ? AND tenant_id = ? AND occurred_at >= ?
                        GROUP BY 1
                        """,
                rs -> {
                    byDay.put(rs.getObject("d", LocalDate.class), rs.getLong("n"));
                },
                zone.getId(), vehicleId, tenantId, from);
        List<DayCount> out = new ArrayList<>(days);
        for (LocalDate d = first; !d.isAfter(today); d = d.plusDays(1)) {
            out.add(new DayCount(d, byDay.getOrDefault(d, 0L)));
        }
        return out;
    }

    /** Aracın en yeni {@code limit} ihlali, yeniden eskiye. */
    public List<RecentViolation> recent(long vehicleId, long tenantId, int limit) {
        return jdbc.query("""
                        SELECT type, severity, occurred_at, value, threshold
                        FROM violation
                        WHERE vehicle_id = ? AND tenant_id = ?
                        ORDER BY occurred_at DESC
                        LIMIT ?
                        """,
                (rs, i) -> new RecentViolation(
                        rs.getString("type"),
                        rs.getString("severity"),
                        rs.getObject("occurred_at", OffsetDateTime.class).toInstant(),
                        rs.getBigDecimal("value"),
                        rs.getBigDecimal("threshold")),
                vehicleId, tenantId, limit);
    }

    static int score(long total, long severe, long medium) {
        long low = total - severe - medium;
        long penalty = severe * PENALTY_SEVERE + medium * PENALTY_MEDIUM + low * PENALTY_LOW;
        return (int) Math.max(0, 100 - penalty);
    }

    public static String grade(int score) {
        if (score >= 90) return "A";
        if (score >= 75) return "B";
        if (score >= 60) return "C";
        return "D";
    }
}
