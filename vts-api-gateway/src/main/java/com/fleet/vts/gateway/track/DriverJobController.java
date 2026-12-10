package com.fleet.vts.gateway.track;

import com.fleet.vts.gateway.web.GeoEta;
import com.fleet.vts.gateway.web.JobController;
import com.fleet.vts.gateway.web.JobStopService;
import com.fleet.vts.gateway.web.PositionReader;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Sürücünün kendi aracına atanmış görevi görüp ilerlettiği uç (public, {@code /api/v1/track}
 * ailesi). Kimlik {@code X-Device-Session} ile çözülür — sürücü yalnızca tuttuğu aracın
 * görevine dokunabilir. Görev sıralı duraklardan oluşur; sürücü "Yola çıktım → Vardım →
 * Teslim et" akışını her durak için yürütür, teslimde alıcı adı, not, fotoğraf ve imza
 * (teslimat kanıtı) ekleyebilir.
 */
@RestController
@RequestMapping("/api/v1/track")
public class DriverJobController {

    static final int HISTORY_LIMIT = 20;

    private final DriverSessionService sessions;
    private final JdbcTemplate jdbc;
    private final PositionReader positions;
    private final JobStopService stops;

    public DriverJobController(DriverSessionService sessions, JdbcTemplate jdbc,
                               PositionReader positions, JobStopService stops) {
        this.sessions = sessions;
        this.jdbc = jdbc;
        this.positions = positions;
        this.stops = stops;
    }

    /**
     * Bu aracın aktif görevi (varsa): duraklar, şu anki durak ({@code dest*} alanları) ve oraya
     * kalan mesafe/ETA; yoksa boş gövde.
     */
    @GetMapping("/job")
    public ResponseEntity<Map<String, Object>> current(
            @RequestHeader(value = "X-Device-Session", required = false) String session) {
        Optional<DriverSessionService.Identity> id = sessions.identify(session);
        if (id.isEmpty()) {
            return ResponseEntity.status(401).build();
        }
        long vehicleId = id.get().vehicleId();
        List<Map<String, Object>> rows = jdbc.queryForList("""
                SELECT id, title, status
                FROM dispatch_job
                WHERE vehicle_id = ? AND status IN ('ASSIGNED', 'EN_ROUTE', 'ARRIVED')
                ORDER BY created_at DESC
                LIMIT 1
                """, vehicleId);
        if (rows.isEmpty()) {
            return ResponseEntity.ok(Map.of());   // aktif görev yok
        }
        Map<String, Object> job = rows.get(0);
        long jobId = ((Number) job.get("id")).longValue();
        List<JobStopService.Stop> all = stops.stops(jobId);
        Optional<JobStopService.Stop> cur = JobStopService.current(all);
        if (cur.isEmpty()) {
            return ResponseEntity.ok(Map.of());   // tutarsız (durağı kalmamış) aktif görev: gösterme
        }

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("jobId", jobId);
        out.put("title", job.get("title"));
        out.put("status", job.get("status"));
        out.put("currentStopId", cur.get().id());
        out.put("destLabel", cur.get().label());
        out.put("destLat", cur.get().lat());
        out.put("destLon", cur.get().lon());
        out.put("stopCount", all.size());
        out.put("doneCount", all.stream().filter(JobStopService.Stop::done).count());
        out.put("stops", all.stream().map(s -> {
            Map<String, Object> v = new LinkedHashMap<>();
            v.put("stopId", s.id());
            v.put("seq", s.seq());
            v.put("label", s.label());
            v.put("lat", s.lat());
            v.put("lon", s.lon());
            v.put("status", s.status());
            return v;
        }).toList());
        PositionReader.Pos p = positions.read(vehicleId);
        if (p.known()) {
            double km = GeoEta.haversineKm(p.lat(), p.lon(), cur.get().lat(), cur.get().lon());
            out.put("remainingKm", Math.round(km * 10) / 10.0);
            out.put("etaMin", GeoEta.etaMinutes(km, p.speedKmh()));
        }
        return ResponseEntity.ok(out);
    }

    public record StatusRequest(String status) {
    }

    /**
     * Durum kısayolu: {@code EN_ROUTE} yola çıkış, {@code ARRIVED} şu anki durağa varış,
     * {@code DONE} şu anki durağı kanıtsız teslim (kanıtlı teslim için {@link #completeStop}).
     */
    @PostMapping("/job/{id}/status")
    public ResponseEntity<?> setStatus(@PathVariable Long id, @RequestBody StatusRequest req,
                                       @RequestHeader(value = "X-Device-Session", required = false) String session) {
        Optional<DriverSessionService.Identity> ident = sessions.identify(session);
        if (ident.isEmpty()) {
            return ResponseEntity.status(401).body(Map.of("error", "NO_SESSION"));
        }
        String status = req == null || req.status() == null ? "" : req.status().trim().toUpperCase(java.util.Locale.ROOT);
        if (!JobController.DRIVER_STATUSES.contains(status)) {
            return ResponseEntity.badRequest().body(Map.of("error", "BAD_STATUS"));
        }
        long vehicleId = ident.get().vehicleId();
        switch (status) {
            case "ARRIVED" -> {
                return step(id, stops.arrive(id, vehicleId));
            }
            case "DONE" -> {
                return step(id, stops.complete(id, null, vehicleId, null, null, List.of()));
            }
            default -> {
                int n = jdbc.update("""
                        UPDATE dispatch_job SET status = 'EN_ROUTE', updated_at = now()
                         WHERE id = ? AND vehicle_id = ? AND status IN ('ASSIGNED', 'EN_ROUTE')
                        """, id, vehicleId);
                if (n == 0) {
                    return ResponseEntity.notFound().build();
                }
                return ResponseEntity.ok(Map.of("jobId", id, "status", "EN_ROUTE"));
            }
        }
    }

    /** Teslimat kanıtı: alıcı adı, not ve önceden yüklenmiş fotoğraf/imza id'leri (hepsi opsiyonel). */
    public record CompleteRequest(String recipient, String note, List<Long> photoIds) {
    }

    @PostMapping("/job/{id}/stops/{stopId}/complete")
    public ResponseEntity<?> completeStop(@PathVariable Long id, @PathVariable Long stopId,
                                          @RequestBody(required = false) CompleteRequest req,
                                          @RequestHeader(value = "X-Device-Session", required = false) String session) {
        Optional<DriverSessionService.Identity> ident = sessions.identify(session);
        if (ident.isEmpty()) {
            return ResponseEntity.status(401).body(Map.of("error", "NO_SESSION"));
        }
        CompleteRequest r = req == null ? new CompleteRequest(null, null, List.of()) : req;
        return step(id, stops.complete(id, stopId, ident.get().vehicleId(), r.recipient(), r.note(), r.photoIds()));
    }

    /** Aracın son bitmiş/iptal edilmiş görevleri. */
    @GetMapping("/jobs/history")
    public ResponseEntity<List<JobStopService.JobSummary>> history(
            @RequestHeader(value = "X-Device-Session", required = false) String session) {
        Optional<DriverSessionService.Identity> ident = sessions.identify(session);
        if (ident.isEmpty()) {
            return ResponseEntity.status(401).build();
        }
        return ResponseEntity.ok(stops.vehicleHistory(ident.get().vehicleId(), HISTORY_LIMIT));
    }

    private static ResponseEntity<?> step(long jobId, JobStopService.StepResult r) {
        return switch (r.outcome()) {
            case NOT_FOUND -> ResponseEntity.notFound().build();
            case NOT_CURRENT -> ResponseEntity.status(409).body(Map.of("error", "NOT_CURRENT_STOP"));
            case OK -> {
                Map<String, Object> body = new LinkedHashMap<>();
                body.put("jobId", jobId);
                body.put("status", r.jobStatus());
                body.put("nextStopId", r.nextStopId());
                yield ResponseEntity.ok(body);
            }
        };
    }
}
