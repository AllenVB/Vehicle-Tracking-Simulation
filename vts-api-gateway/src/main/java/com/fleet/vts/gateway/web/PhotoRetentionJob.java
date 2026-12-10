package com.fleet.vts.gateway.web;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.io.IOException;

/**
 * Sürücü fotoğraflarının (arıza + teslimat kanıtı + imza) saklama işi: {@link #RETENTION_DAYS}
 * gün sonra silinir; yüklenip {@link #ORPHAN_HOURS} saat içinde hiçbir kayda bağlanmayanlar da.
 * Her gece 03:45'te (ses retention'ından sonra) çalışır.
 */
@Component
public class PhotoRetentionJob {

    private static final Logger log = LoggerFactory.getLogger(PhotoRetentionJob.class);
    static final int RETENTION_DAYS = 90;
    static final int ORPHAN_HOURS = 24;

    private final PhotoService photos;

    public PhotoRetentionJob(PhotoService photos) {
        this.photos = photos;
    }

    @Scheduled(cron = "0 45 3 * * *")
    public void purgeExpired() {
        try {
            PhotoService.PurgeResult r = photos.purge(RETENTION_DAYS, ORPHAN_HOURS);
            if (r.rows() > 0 || r.orphanFiles() > 0) {
                log.info("Fotoğraf retention: {} satır, {} sahipsiz dosya silindi", r.rows(), r.orphanFiles());
            }
        } catch (IOException e) {
            log.warn("Fotoğraf retention çalışamadı: {}", e.getMessage());
        }
    }
}
