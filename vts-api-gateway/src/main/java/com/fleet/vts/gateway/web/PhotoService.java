package com.fleet.vts.gateway.web;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * Sürücü fotoğraf/imza kayıtları ({@code driver_photo}) + dosyaları ({@link PhotoStore}).
 * Akış: sürücü önce yükler (sahipsiz satır), sonra kontrol kaydı ya da durak tamamlanırken
 * id'leri gönderir ve fotoğraflar oraya bağlanır. Bağlama yalnızca aynı aracın, henüz
 * bağlanmamış fotoğraflarına yapılır — başka aracın fotoğrafı "sahiplenilemez".
 */
@Service
public class PhotoService {

    public static final Set<String> KINDS = Set.of("PHOTO", "SIGNATURE");
    /** Bir kontrol kaydına / durağa bağlanabilecek en fazla fotoğraf (imza dahil). */
    public static final int MAX_ATTACH = 6;
    /** Bir aracın saatte yükleyebileceği en fazla fotoğraf — diski doldurmaya karşı tavan. */
    public static final int MAX_UPLOADS_PER_HOUR = 60;

    private final JdbcTemplate jdbc;
    private final PhotoStore store;

    public PhotoService(JdbcTemplate jdbc, PhotoStore store) {
        this.jdbc = jdbc;
        this.store = store;
    }

    public record Photo(byte[] data, String contentType) {
    }

    public record PhotoRef(long id, String kind) {
    }

    public record PurgeResult(int rows, int orphanFiles) {
    }

    /** Doğrulanmış baytı saklar, yeni fotoğrafın id'sini döner. Satır yazılamazsa dosya geri silinir. */
    public long create(long tenantId, long vehicleId, String kind, String contentType, byte[] data) throws IOException {
        String ref = store.save(data);
        try {
            return jdbc.queryForObject("""
                    INSERT INTO driver_photo (tenant_id, vehicle_id, ref, kind, content_type, size_bytes)
                    VALUES (?, ?, ?, ?, ?, ?) RETURNING id
                    """, Long.class, tenantId, vehicleId, ref, kind, contentType, data.length);
        } catch (RuntimeException e) {
            store.delete(ref);
            throw e;
        }
    }

    public boolean uploadQuotaExceeded(long vehicleId) {
        Integer n = jdbc.queryForObject("SELECT COUNT(*) FROM driver_photo WHERE vehicle_id = ? "
                + "AND created_at > now() - interval '1 hour'", Integer.class, vehicleId);
        return n != null && n >= MAX_UPLOADS_PER_HOUR;
    }

    public int attachToInspection(Collection<Long> photoIds, long vehicleId, long inspectionId) {
        return attach("inspection_id", photoIds, vehicleId, inspectionId);
    }

    public int attachToStop(Collection<Long> photoIds, long vehicleId, long stopId) {
        return attach("stop_id", photoIds, vehicleId, stopId);
    }

    private int attach(String column, Collection<Long> photoIds, long vehicleId, long ownerId) {
        List<Long> ids = distinctCapped(photoIds);
        if (ids.isEmpty()) {
            return 0;
        }
        String in = ids.stream().map(i -> "?").collect(Collectors.joining(","));
        List<Object> args = new ArrayList<>();
        args.add(ownerId);
        args.add(vehicleId);
        args.addAll(ids);
        // column sabit bir izin listesinden gelir (iki private çağıran) — kullanıcı girdisi değil.
        return jdbc.update("UPDATE driver_photo SET " + column + " = ? WHERE vehicle_id = ? "
                + "AND inspection_id IS NULL AND stop_id IS NULL AND id IN (" + in + ")", args.toArray());
    }

    static List<Long> distinctCapped(Collection<Long> ids) {
        if (ids == null) {
            return List.of();
        }
        return ids.stream().filter(java.util.Objects::nonNull).distinct().limit(MAX_ATTACH).toList();
    }

    /** Kiracıya ait fotoğrafın baytı + türü; başka kiracınınsa ya da dosya yoksa boş. */
    public Optional<Photo> load(long photoId, long tenantId) throws IOException {
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT ref, content_type FROM driver_photo WHERE id = ? AND tenant_id = ?", photoId, tenantId);
        if (rows.isEmpty()) {
            return Optional.empty();
        }
        byte[] data = store.load((String) rows.get(0).get("ref"));
        return data == null ? Optional.empty() : Optional.of(new Photo(data, (String) rows.get(0).get("content_type")));
    }

    /** Kontrol kaydı id → fotoğraf id'leri (eskiden yeniye). */
    public Map<Long, List<Long>> idsByInspection(Collection<Long> inspectionIds) {
        return idsBy("inspection_id", inspectionIds).entrySet().stream().collect(Collectors.toMap(
                Map.Entry::getKey, e -> e.getValue().stream().map(PhotoRef::id).toList()));
    }

    /** Durak id → fotoğraf/imza referansları (eskiden yeniye). */
    public Map<Long, List<PhotoRef>> refsByStop(Collection<Long> stopIds) {
        return idsBy("stop_id", stopIds);
    }

    private Map<Long, List<PhotoRef>> idsBy(String column, Collection<Long> ownerIds) {
        Map<Long, List<PhotoRef>> out = new LinkedHashMap<>();
        if (ownerIds == null || ownerIds.isEmpty()) {
            return out;
        }
        List<Long> ids = ownerIds.stream().distinct().toList();
        String in = ids.stream().map(i -> "?").collect(Collectors.joining(","));
        jdbc.query("SELECT id, kind, " + column + " AS owner FROM driver_photo WHERE " + column
                        + " IN (" + in + ") ORDER BY id",
                rs -> {
                    out.computeIfAbsent(rs.getLong("owner"), k -> new ArrayList<>())
                            .add(new PhotoRef(rs.getLong("id"), rs.getString("kind")));
                }, ids.toArray());
        return out;
    }

    /**
     * Saklama: {@code retentionDays}'i dolan ve {@code orphanHours} içinde hiçbir yere bağlanmamış
     * fotoğrafları siler (önce dosya, sonra satır). Ardından diskte olup DB'de karşılığı olmayan
     * (ör. araç silinince CASCADE ile satırı gitmiş) eski dosyaları temizler.
     */
    public PurgeResult purge(int retentionDays, int orphanHours) throws IOException {
        String where = "created_at < now() - make_interval(days => ?) "
                + "OR (inspection_id IS NULL AND stop_id IS NULL AND created_at < now() - make_interval(hours => ?))";
        List<String> refs = jdbc.queryForList("SELECT ref FROM driver_photo WHERE " + where,
                String.class, retentionDays, orphanHours);
        refs.forEach(store::delete);
        int rows = jdbc.update("DELETE FROM driver_photo WHERE " + where, retentionDays, orphanHours);

        Set<String> known = new HashSet<>(jdbc.queryForList("SELECT ref FROM driver_photo", String.class));
        long cutoff = System.currentTimeMillis() - orphanHours * 3_600_000L;
        int orphans = 0;
        for (String ref : store.listRefs().toList()) {
            long mod = store.modifiedMillis(ref);
            if (!known.contains(ref) && mod >= 0 && mod < cutoff) {
                store.delete(ref);
                orphans++;
            }
        }
        return new PurgeResult(rows, orphans);
    }
}
