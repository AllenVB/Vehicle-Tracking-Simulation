package com.fleet.vts.gateway.web;

import com.fleet.vts.gateway.security.CurrentUser;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * Görev atama (admin tarafı): bir araca hedef (varış noktası) atar, aktif görevleri canlı
 * konum + ETA ile listeler, iptal eder. Durumu <em>sürücü</em> ilerletir
 * (bkz. DriverJobController); admin atar, iptal eder ve izler.
 *
 * <p>Bir araç için aynı anda tek aktif görev tutulur: yeni atama, o aracın önceki aktif
 * görevini iptal eder — böylece hem sürücü hem müşteri linki tek net hedef görür. Görev bir ya
 * da daha çok sıralı durak taşır ({@link JobStopService}); listedeki {@code dest*} alanları
 * görevin <em>şu anki</em> durağıdır (sürücünün o an gittiği yer).
 *
 * <p>Not: {@code /api/v1/dispatch} zaten "en yakın araç" için kullanılıyor; bu yüzden bu özellik
 * {@code /api/v1/jobs} altındadır.
 */
@RestController
@RequestMapping("/api/v1/jobs")
public class JobController {

    /** Sürücünün ilerletebileceği durumlar (admin yalnızca ASSIGNED üretir / iptal eder). */
    public static final Set<String> DRIVER_STATUSES = Set.of("EN_ROUTE", "ARRIVED", "DONE");
    static final String ACTIVE = "('ASSIGNED', 'EN_ROUTE', 'ARRIVED')";

    static final int RECENT_LIMIT = 30;

    private final JdbcTemplate jdbc;
    private final PositionReader positions;
    private final JobStopService stops;
    private final PhotoService photos;

    public JobController(JdbcTemplate jdbc, PositionReader positions, JobStopService stops, PhotoService photos) {
        this.jdbc = jdbc;
        this.positions = positions;
        this.stops = stops;
        this.photos = photos;
    }

    public record StopRequest(String label, Double lat, Double lon) {
    }

    /**
     * {@code stops} verilirse çok duraklı görev; verilmezse eski tek hedefli biçim
     * ({@code destLabel/destLat/destLon}) tek duraklı göreve çevrilir.
     */
    public record CreateRequest(Long vehicleId, String title, String destLabel,
                                Double destLat, Double destLon, List<StopRequest> stops) {
        public CreateRequest(Long vehicleId, String title, String destLabel, Double destLat, Double destLon) {
            this(vehicleId, title, destLabel, destLat, destLon, null);
        }
    }

    /** İstekteki durakları doğrular; geçersizse boş döner (hiçbir şey yazılmaz). */
    static Optional<List<JobStopService.StopInput>> validStops(CreateRequest req) {
        List<StopRequest> raw = req.stops() != null && !req.stops().isEmpty()
                ? req.stops()
                : List.of(new StopRequest(req.destLabel(), req.destLat(), req.destLon()));
        if (raw.size() > JobStopService.MAX_STOPS) {
            return Optional.empty();
        }
        List<JobStopService.StopInput> out = new ArrayList<>();
        for (StopRequest s : raw) {
            if (s == null || s.lat() == null || s.lon() == null || !Double.isFinite(s.lat()) || !Double.isFinite(s.lon())
                    || Math.abs(s.lat()) > 90 || Math.abs(s.lon()) > 180) {
                return Optional.empty();
            }
            out.add(new JobStopService.StopInput(JobStopService.clip(s.label(), JobStopService.MAX_LABEL), s.lat(), s.lon()));
        }
        return Optional.of(out);
    }

    @PostMapping
    @PreAuthorize("hasAnyRole('ADMIN', 'FLEET_MANAGER')")
    public ResponseEntity<Map<String, Object>> create(@AuthenticationPrincipal Jwt jwt,
                                                       @RequestBody CreateRequest req) {
        long tenant = CurrentUser.tenantId(jwt);
        if (req == null || req.vehicleId() == null || req.title() == null || req.title().isBlank()) {
            return ResponseEntity.badRequest().body(Map.of("error", "vehicleId, title ve hedef konum gerekli"));
        }
        Optional<List<JobStopService.StopInput>> stopList = validStops(req);
        if (stopList.isEmpty()) {
            return ResponseEntity.badRequest().body(Map.of("error",
                    "Geçersiz hedef konum (1-" + JobStopService.MAX_STOPS + " durak, geçerli koordinat)"));
        }
        Integer owns = jdbc.queryForObject(
                "SELECT COUNT(*) FROM vehicle WHERE id = ? AND tenant_id = ?",
                Integer.class, req.vehicleId(), tenant);
        if (owns == null || owns == 0) {
            return ResponseEntity.notFound().build();
        }

        String title = JobStopService.clip(req.title(), 200);
        long id = stops.createJob(tenant, req.vehicleId(), title, stopList.get());
        return ResponseEntity.status(201).body(Map.of("jobId", id, "stopCount", stopList.get().size()));
    }

    /** Tenant'ın aktif görevleri: plaka + anlık konum + kalan mesafe/ETA ile. */
    @GetMapping
    public List<Map<String, Object>> list(@AuthenticationPrincipal Jwt jwt) {
        long tenant = CurrentUser.tenantId(jwt);
        List<Map<String, Object>> rows = jdbc.query("""
                        SELECT dj.id, dj.vehicle_id, v.plate, dj.title, dj.dest_label,
                               dj.dest_lat, dj.dest_lon, dj.status, dj.created_at
                        FROM dispatch_job dj
                        JOIN vehicle v ON v.id = dj.vehicle_id
                        WHERE dj.tenant_id = ? AND dj.status IN """ + ACTIVE + """
                        ORDER BY dj.created_at DESC
                        """,
                (rs, i) -> {
                    Map<String, Object> m = new LinkedHashMap<>();
                    m.put("jobId", rs.getLong("id"));
                    m.put("vehicleId", rs.getLong("vehicle_id"));
                    m.put("plate", rs.getString("plate"));
                    m.put("title", rs.getString("title"));
                    m.put("destLabel", rs.getString("dest_label"));
                    m.put("destLat", rs.getDouble("dest_lat"));
                    m.put("destLon", rs.getDouble("dest_lon"));
                    m.put("status", rs.getString("status"));
                    OffsetDateTime created = rs.getObject("created_at", OffsetDateTime.class);
                    m.put("createdAt", created == null ? null : created.toInstant());
                    return m;
                }, tenant);

        Map<Long, List<JobStopService.Stop>> byJob =
                stops.stopsByJob(rows.stream().map(r -> (Long) r.get("jobId")).toList());
        for (Map<String, Object> m : rows) {
            List<JobStopService.Stop> st = byJob.getOrDefault((Long) m.get("jobId"), List.of());
            m.put("stops", st.stream().map(JobController::stopView).toList());
            m.put("stopCount", st.size());
            m.put("doneCount", st.stream().filter(JobStopService.Stop::done).count());
            JobStopService.current(st).ifPresent(c -> {   // hedef = şu anki durak
                m.put("currentStopId", c.id());
                m.put("destLabel", c.label());
                m.put("destLat", c.lat());
                m.put("destLon", c.lon());
            });
            enrichEta(m, (Long) m.get("vehicleId"), (Double) m.get("destLat"), (Double) m.get("destLon"));
        }
        return new ArrayList<>(rows);
    }

    /**
     * Son tamamlanan görevler + her durağın teslimat kanıtı (alıcı, not, fotoğraf/imza id'leri).
     * Fotoğraflar {@code GET /api/v1/photos/{id}} ile yetkili olarak çekilir.
     */
    @GetMapping("/recent")
    public List<Map<String, Object>> recent(@AuthenticationPrincipal Jwt jwt) {
        List<JobStopService.JobSummary> jobs = stops.tenantCompleted(CurrentUser.tenantId(jwt), RECENT_LIMIT);
        Map<Long, List<JobStopService.Stop>> byJob =
                stops.stopsByJob(jobs.stream().map(JobStopService.JobSummary::jobId).toList());
        Map<Long, List<PhotoService.PhotoRef>> media = photos.refsByStop(
                byJob.values().stream().flatMap(List::stream).map(JobStopService.Stop::id).toList());
        List<Map<String, Object>> out = new ArrayList<>();
        for (JobStopService.JobSummary j : jobs) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("jobId", j.jobId());
            m.put("vehicleId", j.vehicleId());
            m.put("plate", j.plate());
            m.put("title", j.title());
            m.put("createdAt", j.createdAt());
            m.put("completedAt", j.completedAt());
            m.put("stops", byJob.getOrDefault(j.jobId(), List.of()).stream().map(s -> {
                Map<String, Object> v = stopView(s);
                List<PhotoService.PhotoRef> refs = media.getOrDefault(s.id(), List.of());
                v.put("photoIds", refs.stream().filter(r -> "PHOTO".equals(r.kind())).map(PhotoService.PhotoRef::id).toList());
                v.put("signatureId", refs.stream().filter(r -> "SIGNATURE".equals(r.kind()))
                        .map(PhotoService.PhotoRef::id).reduce((a, b) -> b).orElse(null));
                return v;
            }).toList());
            out.add(m);
        }
        return out;
    }

    static Map<String, Object> stopView(JobStopService.Stop s) {
        Map<String, Object> v = new LinkedHashMap<>();
        v.put("stopId", s.id());
        v.put("seq", s.seq());
        v.put("label", s.label());
        v.put("lat", s.lat());
        v.put("lon", s.lon());
        v.put("status", s.status());
        v.put("arrivedAt", s.arrivedAt());
        v.put("completedAt", s.completedAt());
        v.put("recipient", s.recipient());
        v.put("note", s.note());
        return v;
    }

    @PostMapping("/{id}/cancel")
    @PreAuthorize("hasAnyRole('ADMIN', 'FLEET_MANAGER')")
    public ResponseEntity<Void> cancel(@AuthenticationPrincipal Jwt jwt, @PathVariable Long id) {
        int n = jdbc.update("UPDATE dispatch_job SET status = 'CANCELLED', updated_at = now() "
                + "WHERE id = ? AND tenant_id = ? AND status IN " + ACTIVE,
                id, CurrentUser.tenantId(jwt));
        return n == 0 ? ResponseEntity.notFound().build() : ResponseEntity.noContent().build();
    }

    /** Anlık konumdan hedefe kalan mesafe (km) ve ETA (dk) ekler; konum yoksa null bırakır. */
    private void enrichEta(Map<String, Object> m, long vehicleId, double destLat, double destLon) {
        PositionReader.Pos p = positions.read(vehicleId);
        if (p.known()) {
            double km = GeoEta.haversineKm(p.lat(), p.lon(), destLat, destLon);
            m.put("remainingKm", Math.round(km * 10) / 10.0);
            m.put("etaMin", GeoEta.etaMinutes(km, p.speedKmh()));
        } else {
            m.put("remainingKm", null);
            m.put("etaMin", null);
        }
    }
}
