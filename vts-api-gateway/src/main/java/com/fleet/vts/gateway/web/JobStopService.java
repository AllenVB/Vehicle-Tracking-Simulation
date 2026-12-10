package com.fleet.vts.gateway.web;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.stream.Collectors;

/**
 * Çok duraklı görevler. Bir görev sıralı duraklar taşır; sürücü durak durak ilerler:
 * {@code PENDING → ARRIVED → DONE}. "Şu anki durak" = DONE olmayan en küçük seq'li durak.
 * Görev durumu şu anki durağı yansıtır: durağa varınca {@code ARRIVED}, teslimden sonra bir
 * sonraki durağa {@code EN_ROUTE}, son durak teslim edilince {@code DONE}.
 *
 * <p>Sürücü işlemleri görev satırını {@code FOR UPDATE} ile kilitler ve hem araca hem aktif
 * duruma bağlıdır: başka aracın görevi ya da bitmiş görev 404 gibi davranır; eşzamanlı iki
 * "teslim et" aynı durağı iki kez tamamlayamaz.
 */
@Service
public class JobStopService {

    public static final int MAX_STOPS = 20;
    public static final int MAX_LABEL = 120;
    public static final int MAX_POD_TEXT = 500;
    static final String ACTIVE = "('ASSIGNED', 'EN_ROUTE', 'ARRIVED')";

    private final JdbcTemplate jdbc;
    private final PhotoService photos;

    public JobStopService(JdbcTemplate jdbc, PhotoService photos) {
        this.jdbc = jdbc;
        this.photos = photos;
    }

    public record StopInput(String label, double lat, double lon) {
    }

    public record Stop(long id, int seq, String label, double lat, double lon, String status,
                       Instant arrivedAt, Instant completedAt, String recipient, String note) {
        public boolean done() {
            return "DONE".equals(status);
        }
    }

    /** Sürücü işleminin sonucu: görev yok/aktif değil, durak sırası yanlış ya da başarılı. */
    public enum Outcome { NOT_FOUND, NOT_CURRENT, OK }

    public record StepResult(Outcome outcome, String jobStatus, Long nextStopId) {
        static StepResult of(Outcome o) {
            return new StepResult(o, null, null);
        }
    }

    public record JobSummary(long jobId, Long vehicleId, String plate, String title, String status,
                             Instant createdAt, Instant completedAt, int stopCount, int doneCount) {
    }

    /**
     * Yeni görev: aracın önceki aktif görevini iptal eder (araç başına tek aktif görev), görevi
     * ve duraklarını yazar. {@code dest_*} nihai varış = son durak.
     */
    @Transactional
    public long createJob(long tenantId, long vehicleId, String title, List<StopInput> stops) {
        jdbc.update("UPDATE dispatch_job SET status = 'CANCELLED', updated_at = now() "
                + "WHERE vehicle_id = ? AND tenant_id = ? AND status IN " + ACTIVE, vehicleId, tenantId);
        StopInput last = stops.get(stops.size() - 1);
        Long jobId = jdbc.queryForObject("""
                INSERT INTO dispatch_job (tenant_id, vehicle_id, title, dest_label, dest_lat, dest_lon, status)
                VALUES (?, ?, ?, ?, ?, ?, 'ASSIGNED') RETURNING id
                """, Long.class, tenantId, vehicleId, title, last.label(), last.lat(), last.lon());
        int seq = 1;
        for (StopInput s : stops) {
            jdbc.update("INSERT INTO dispatch_job_stop (job_id, seq, label, lat, lon) VALUES (?, ?, ?, ?, ?)",
                    jobId, seq++, s.label(), s.lat(), s.lon());
        }
        return jobId;
    }

    public List<Stop> stops(long jobId) {
        return stopsByJob(List.of(jobId)).getOrDefault(jobId, List.of());
    }

    public Map<Long, List<Stop>> stopsByJob(Collection<Long> jobIds) {
        Map<Long, List<Stop>> out = new LinkedHashMap<>();
        if (jobIds == null || jobIds.isEmpty()) {
            return out;
        }
        List<Long> ids = jobIds.stream().distinct().toList();
        String in = ids.stream().map(i -> "?").collect(Collectors.joining(","));
        jdbc.query("SELECT * FROM dispatch_job_stop WHERE job_id IN (" + in + ") ORDER BY job_id, seq",
                rs -> {
                    out.computeIfAbsent(rs.getLong("job_id"), k -> new java.util.ArrayList<>()).add(mapStop(rs));
                }, ids.toArray());
        return out;
    }

    /** DONE olmayan ilk durak (sıraya göre) — sürücünün şu anki hedefi. */
    public static Optional<Stop> current(List<Stop> stops) {
        return stops.stream().filter(s -> !s.done()).findFirst();
    }

    /** Sürücü şu anki durağa vardı. */
    @Transactional
    public StepResult arrive(long jobId, long vehicleId) {
        if (!lockActive(jobId, vehicleId)) {
            return StepResult.of(Outcome.NOT_FOUND);
        }
        Optional<Stop> cur = current(stops(jobId));
        if (cur.isEmpty()) {
            return StepResult.of(Outcome.NOT_FOUND);
        }
        jdbc.update("UPDATE dispatch_job_stop SET status = 'ARRIVED', arrived_at = COALESCE(arrived_at, now()) "
                + "WHERE id = ?", cur.get().id());
        jdbc.update("UPDATE dispatch_job SET status = 'ARRIVED', updated_at = now() WHERE id = ?", jobId);
        return new StepResult(Outcome.OK, "ARRIVED", cur.get().id());
    }

    /**
     * Şu anki durağı teslim edildi olarak kapatır (alıcı adı, not ve fotoğraf/imza ile — hepsi
     * opsiyonel) ve görevi ilerletir. {@code stopId} null ise şu anki durak kapatılır; verilmişse
     * şu anki durak olmalıdır (aksi halde {@code NOT_CURRENT}: sürücü sırayı atlayamaz).
     */
    @Transactional
    public StepResult complete(long jobId, Long stopId, long vehicleId, String recipient, String note,
                               Collection<Long> photoIds) {
        if (!lockActive(jobId, vehicleId)) {
            return StepResult.of(Outcome.NOT_FOUND);
        }
        List<Stop> all = stops(jobId);
        Optional<Stop> cur = current(all);
        if (cur.isEmpty()) {
            return StepResult.of(Outcome.NOT_FOUND);
        }
        if (stopId != null && stopId != cur.get().id()) {
            boolean belongs = all.stream().anyMatch(s -> s.id() == stopId);
            return StepResult.of(belongs ? Outcome.NOT_CURRENT : Outcome.NOT_FOUND);
        }
        long done = cur.get().id();
        jdbc.update("""
                UPDATE dispatch_job_stop
                   SET status = 'DONE', completed_at = now(), arrived_at = COALESCE(arrived_at, now()),
                       pod_recipient = ?, pod_note = ?
                 WHERE id = ?
                """, clip(recipient, MAX_LABEL), clip(note, MAX_POD_TEXT), done);
        photos.attachToStop(photoIds, vehicleId, done);

        Optional<Stop> next = all.stream().filter(s -> !s.done() && s.id() != done).findFirst();
        if (next.isPresent()) {
            jdbc.update("UPDATE dispatch_job SET status = 'EN_ROUTE', updated_at = now() WHERE id = ?", jobId);
            return new StepResult(Outcome.OK, "EN_ROUTE", next.get().id());
        }
        jdbc.update("UPDATE dispatch_job SET status = 'DONE', completed_at = now(), updated_at = now() WHERE id = ?",
                jobId);
        return new StepResult(Outcome.OK, "DONE", null);
    }

    /** Aracın son bitmiş/iptal edilmiş görevleri (en yeni önce). */
    public List<JobSummary> vehicleHistory(long vehicleId, int limit) {
        return jdbc.query(SUMMARY_SQL + " WHERE j.vehicle_id = ? AND j.status IN ('DONE', 'CANCELLED') "
                + SUMMARY_TAIL, (rs, i) -> mapSummary(rs), vehicleId, limit);
    }

    /** Kiracının son tamamlanan görevleri (operatör teslimat kanıtı görünümü). */
    public List<JobSummary> tenantCompleted(long tenantId, int limit) {
        return jdbc.query(SUMMARY_SQL + " WHERE j.tenant_id = ? AND j.status = 'DONE' "
                + SUMMARY_TAIL, (rs, i) -> mapSummary(rs), tenantId, limit);
    }

    private static final String SUMMARY_SQL = """
            SELECT j.id, j.vehicle_id, v.plate, j.title, j.status, j.created_at,
                   COALESCE(j.completed_at, j.updated_at) AS finished_at,
                   COUNT(s.id) AS stop_count,
                   COUNT(s.id) FILTER (WHERE s.status = 'DONE') AS done_count
            FROM dispatch_job j
            JOIN vehicle v ON v.id = j.vehicle_id
            LEFT JOIN dispatch_job_stop s ON s.job_id = j.id""";
    private static final String SUMMARY_TAIL =
            " GROUP BY j.id, v.plate ORDER BY finished_at DESC LIMIT ?";

    private boolean lockActive(long jobId, long vehicleId) {
        return !jdbc.queryForList("SELECT id FROM dispatch_job WHERE id = ? AND vehicle_id = ? AND status IN "
                + ACTIVE + " FOR UPDATE", Long.class, jobId, vehicleId).isEmpty();
    }

    static String clip(String s, int max) {
        if (s == null) {
            return null;
        }
        String t = s.trim();
        if (t.isEmpty()) {
            return null;
        }
        return t.length() > max ? t.substring(0, max) : t;
    }

    private static Stop mapStop(ResultSet rs) throws SQLException {
        return new Stop(rs.getLong("id"), rs.getInt("seq"), rs.getString("label"),
                rs.getDouble("lat"), rs.getDouble("lon"), rs.getString("status"),
                instant(rs, "arrived_at"), instant(rs, "completed_at"),
                rs.getString("pod_recipient"), rs.getString("pod_note"));
    }

    private static JobSummary mapSummary(ResultSet rs) throws SQLException {
        return new JobSummary(rs.getLong("id"), rs.getLong("vehicle_id"), rs.getString("plate"),
                rs.getString("title"), rs.getString("status"), instant(rs, "created_at"),
                instant(rs, "finished_at"), rs.getInt("stop_count"), rs.getInt("done_count"));
    }

    private static Instant instant(ResultSet rs, String col) throws SQLException {
        OffsetDateTime t = rs.getObject(col, OffsetDateTime.class);
        return t == null ? null : t.toInstant();
    }
}
