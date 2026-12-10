package com.fleet.vts.gateway.track;

import com.fleet.vts.gateway.web.PhotoService;
import com.fleet.vts.gateway.web.PhotoStore;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;

import java.io.IOException;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Sürücünün fotoğraf/imza yüklediği uç ({@code /api/v1/track}, JWT'siz; kimlik
 * {@code X-Device-Session}). Yüklenen dosya önce sahipsizdir; araç kontrolü gönderilirken ya da
 * durak teslim edilirken dönen {@code photoId} ile bağlanır. İçerik türü dosya imzasından
 * belirlenir — görüntü olmayan dosya reddedilir.
 */
@RestController
@RequestMapping("/api/v1/track")
public class DriverPhotoController {

    private final DriverSessionService sessions;
    private final JdbcTemplate jdbc;
    private final PhotoService photos;

    public DriverPhotoController(DriverSessionService sessions, JdbcTemplate jdbc, PhotoService photos) {
        this.sessions = sessions;
        this.jdbc = jdbc;
        this.photos = photos;
    }

    @PostMapping("/photos")
    public ResponseEntity<Map<String, Object>> upload(
            @RequestParam("file") MultipartFile file,
            @RequestParam(value = "kind", defaultValue = "PHOTO") String kind,
            @RequestHeader(value = "X-Device-Session", required = false) String session) throws IOException {
        Optional<DriverSessionService.Identity> id = sessions.identify(session);
        if (id.isEmpty()) {
            return ResponseEntity.status(401).body(Map.of("error", "NO_SESSION"));
        }
        String k = kind == null ? "" : kind.trim().toUpperCase(java.util.Locale.ROOT);
        if (!PhotoService.KINDS.contains(k)) {
            return ResponseEntity.badRequest().body(Map.of("error", "BAD_KIND"));
        }
        if (file == null || file.isEmpty() || file.getSize() > PhotoStore.MAX_BYTES) {
            return ResponseEntity.status(413).body(Map.of("error", "TOO_LARGE", "maxBytes", PhotoStore.MAX_BYTES));
        }
        byte[] data = file.getBytes();
        String type = PhotoStore.sniffType(data);
        if (type == null) {
            return ResponseEntity.status(415).body(Map.of("error", "NOT_AN_IMAGE"));
        }
        long vehicleId = id.get().vehicleId();
        List<Long> tenant = jdbc.queryForList("SELECT tenant_id FROM vehicle WHERE id = ?", Long.class, vehicleId);
        if (tenant.isEmpty()) {
            return ResponseEntity.notFound().build();
        }
        if (photos.uploadQuotaExceeded(vehicleId)) {
            return ResponseEntity.status(429).body(Map.of("error", "TOO_MANY_UPLOADS"));
        }
        long photoId = photos.create(tenant.get(0), vehicleId, k, type, data);
        return ResponseEntity.status(201).body(Map.of("photoId", photoId));
    }
}
