package com.fleet.vts.gateway.web;

import com.fleet.vts.testsupport.VtsContainers;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Instant;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Çok duraklı görev + teslimat kanıtı + sürücü fotoğrafları, gerçek DB'ye (V55 migration) karşı:
 * durak sırası, araç izolasyonu, tek aktif görev, fotoğrafın yalnızca sahibi araca ve bir kez
 * bağlanması, kontrol kaydına bağlama ve saklama/orphan temizliği. Plaka önekiyle
 * temizle-sonra-ekle → tekrar koşulabilir.
 */
class JobStopsAndPhotosIT {

    private static final long TENANT = 1L;
    private static final byte[] JPEG = {(byte) 0xFF, (byte) 0xD8, (byte) 0xFF, (byte) 0xE0, 1, 2, 3, 4, 5, 6, 7, 8};

    @TempDir
    static Path photoDir;

    private static JdbcTemplate jdbc;
    private static PhotoStore store;
    private static PhotoService photos;
    private static JobStopService svc;
    private static long vehicleA;
    private static long vehicleB;

    @BeforeAll
    static void seed() {
        jdbc = new JdbcTemplate(new DriverManagerDataSource(
                VtsContainers.postgresJdbcUrl(), VtsContainers.postgresUsername(), VtsContainers.postgresPassword()));
        jdbc.update("DELETE FROM vehicle WHERE plate LIKE 'IT-STOP-%'");   // CASCADE: görev, durak, foto, kontrol
        vehicleA = insertVehicle("IT-STOP-A");
        vehicleB = insertVehicle("IT-STOP-B");
        store = new PhotoStore(photoDir.toString());
        photos = new PhotoService(jdbc, store);
        svc = new JobStopService(jdbc, photos);
    }

    private static long insertVehicle(String plate) {
        return jdbc.queryForObject("INSERT INTO vehicle (tenant_id, plate, fuel_type, status, odometer_km) "
                + "VALUES (?, ?, 'GASOLINE', 'ACTIVE', 0) RETURNING id", Long.class, TENANT, plate);
    }

    private static long threeStopJob(long vehicleId) {
        return svc.createJob(TENANT, vehicleId, "Dağıtım", List.of(
                new JobStopService.StopInput("Depo", 41.00, 29.00),
                new JobStopService.StopInput("Müşteri 1", 41.01, 29.01),
                new JobStopService.StopInput("Müşteri 2", 41.02, 29.02)));
    }

    private static String jobStatus(long jobId) {
        return jdbc.queryForObject("SELECT status FROM dispatch_job WHERE id = ?", String.class, jobId);
    }

    private static long photo(long vehicleId, String kind) throws Exception {
        return photos.create(TENANT, vehicleId, kind, "image/jpeg", JPEG);
    }

    @Nested
    class Stops {

        @Test
        void shouldStoreStopsInOrderAndUseLastStopAsFinalDestination() {
            long job = threeStopJob(vehicleA);

            List<JobStopService.Stop> stops = svc.stops(job);

            assertThat(stops).extracting(JobStopService.Stop::seq).containsExactly(1, 2, 3);
            assertThat(stops).allSatisfy(s -> assertThat(s.status()).isEqualTo("PENDING"));
            Map<String, Object> dest = jdbc.queryForMap("SELECT dest_label, dest_lat FROM dispatch_job WHERE id = ?", job);
            assertThat(dest).containsEntry("dest_label", "Müşteri 2").containsEntry("dest_lat", 41.02);
        }

        @Test
        void shouldCancelPreviousActiveJobOfSameVehicle() {
            long first = threeStopJob(vehicleA);
            long second = threeStopJob(vehicleA);

            assertThat(jobStatus(first)).isEqualTo("CANCELLED");
            assertThat(jobStatus(second)).isEqualTo("ASSIGNED");
        }

        @Test
        void shouldWalkStopsInOrderAndFinishJobAfterLastStop() throws Exception {
            long job = threeStopJob(vehicleA);
            List<JobStopService.Stop> s = svc.stops(job);

            assertThat(svc.arrive(job, vehicleA).outcome()).isEqualTo(JobStopService.Outcome.OK);
            assertThat(jobStatus(job)).isEqualTo("ARRIVED");

            // Sıra atlanamaz: 3. durak şu anki durak değil.
            assertThat(svc.complete(job, s.get(2).id(), vehicleA, null, null, List.of()).outcome())
                    .isEqualTo(JobStopService.Outcome.NOT_CURRENT);

            long p = photo(vehicleA, "PHOTO");
            JobStopService.StepResult r1 = svc.complete(job, s.get(0).id(), vehicleA, "  Ali  ", "kapıya bırakıldı", List.of(p));
            assertThat(r1.outcome()).isEqualTo(JobStopService.Outcome.OK);
            assertThat(r1.jobStatus()).isEqualTo("EN_ROUTE");
            assertThat(r1.nextStopId()).isEqualTo(s.get(1).id());

            JobStopService.Stop done = svc.stops(job).get(0);
            assertThat(done.status()).isEqualTo("DONE");
            assertThat(done.recipient()).isEqualTo("Ali");
            assertThat(done.arrivedAt()).isNotNull();
            assertThat(done.completedAt()).isNotNull();
            assertThat(photos.refsByStop(List.of(done.id())).get(done.id()))
                    .extracting(PhotoService.PhotoRef::id).containsExactly(p);

            svc.complete(job, null, vehicleA, null, null, List.of());                   // 2. durak (kanıtsız)
            JobStopService.StepResult last = svc.complete(job, s.get(2).id(), vehicleA, null, null, null);
            assertThat(last.jobStatus()).isEqualTo("DONE");
            assertThat(last.nextStopId()).isNull();
            assertThat(jdbc.queryForObject("SELECT completed_at IS NOT NULL FROM dispatch_job WHERE id = ?",
                    Boolean.class, job)).isTrue();

            // Bitmiş görev artık ilerletilemez.
            assertThat(svc.arrive(job, vehicleA).outcome()).isEqualTo(JobStopService.Outcome.NOT_FOUND);
            assertThat(svc.vehicleHistory(vehicleA, 20)).anySatisfy(h -> {
                assertThat(h.jobId()).isEqualTo(job);
                assertThat(h.stopCount()).isEqualTo(3);
                assertThat(h.doneCount()).isEqualTo(3);
            });
            assertThat(svc.tenantCompleted(TENANT, 30)).extracting(JobStopService.JobSummary::jobId).contains(job);
        }

        @Test
        void shouldNotLetAnotherVehicleTouchTheJob() {
            long job = threeStopJob(vehicleA);

            assertThat(svc.arrive(job, vehicleB).outcome()).isEqualTo(JobStopService.Outcome.NOT_FOUND);
            assertThat(svc.complete(job, null, vehicleB, null, null, List.of()).outcome())
                    .isEqualTo(JobStopService.Outcome.NOT_FOUND);
            assertThat(jobStatus(job)).isEqualTo("ASSIGNED");
        }

        @Test
        void shouldReturnNotFoundForStopOfAnotherJob() {
            long jobB = threeStopJob(vehicleB);
            long foreignStop = svc.stops(jobB).get(0).id();
            long jobA = threeStopJob(vehicleA);

            assertThat(svc.complete(jobA, foreignStop, vehicleA, null, null, List.of()).outcome())
                    .isEqualTo(JobStopService.Outcome.NOT_FOUND);
        }
    }

    @Nested
    class Photos {

        @Test
        void shouldAttachOnlyOwnUnattachedPhotos() throws Exception {
            long mine = photo(vehicleA, "PHOTO");
            long theirs = photo(vehicleB, "PHOTO");
            long inspection = jdbc.queryForObject("INSERT INTO vehicle_inspection (tenant_id, vehicle_id, overall, items) "
                    + "VALUES (?, ?, 'DEFECT', '{\"tires\":\"defect\"}'::jsonb) RETURNING id", Long.class, TENANT, vehicleA);

            int n = photos.attachToInspection(List.of(mine, theirs), vehicleA, inspection);

            assertThat(n).isEqualTo(1);
            assertThat(photos.idsByInspection(List.of(inspection)).get(inspection)).containsExactly(mine);
            // Zaten bağlı fotoğraf ikinci kez başka yere bağlanamaz.
            assertThat(photos.attachToInspection(List.of(mine), vehicleA, inspection)).isZero();
        }

        @Test
        void shouldLoadOnlyWithinTenant() throws Exception {
            long id = photo(vehicleA, "SIGNATURE");

            assertThat(photos.load(id, TENANT)).hasValueSatisfying(p -> {
                assertThat(p.contentType()).isEqualTo("image/jpeg");
                assertThat(p.data()).isEqualTo(JPEG);
            });
            assertThat(photos.load(id, 999L)).isEmpty();
        }

        @Test
        void shouldPurgeStaleUnattachedPhotosAndOrphanFilesButKeepAttachedOnes() throws Exception {
            long stale = photo(vehicleA, "PHOTO");
            long kept = photo(vehicleA, "PHOTO");
            long inspection = jdbc.queryForObject("INSERT INTO vehicle_inspection (tenant_id, vehicle_id, overall, items) "
                    + "VALUES (?, ?, 'OK', '{\"tires\":\"ok\"}'::jsonb) RETURNING id", Long.class, TENANT, vehicleA);
            photos.attachToInspection(List.of(kept), vehicleA, inspection);
            jdbc.update("UPDATE driver_photo SET created_at = now() - interval '2 days' WHERE id IN (?, ?)", stale, kept);
            String staleRef = jdbc.queryForObject("SELECT ref FROM driver_photo WHERE id = ?", String.class, stale);
            String orphanRef = "00000000-0000-0000-0000-000000000001";
            Path orphan = photoDir.resolve(orphanRef);
            Files.write(orphan, JPEG);
            Files.setLastModifiedTime(orphan, FileTime.from(Instant.now().minusSeconds(3 * 86400)));

            PhotoService.PurgeResult r = photos.purge(90, 24);

            assertThat(r.rows()).isGreaterThanOrEqualTo(1);
            assertThat(r.orphanFiles()).isGreaterThanOrEqualTo(1);
            assertThat(Files.exists(photoDir.resolve(staleRef))).isFalse();
            assertThat(Files.exists(orphan)).isFalse();
            assertThat(photos.load(stale, TENANT)).isEmpty();
            assertThat(photos.load(kept, TENANT)).isPresent();   // bağlı ve 90 günden yeni
        }
    }
}
