-- Faz 2: çok duraklı görevler, teslimat kanıtı (POD) ve sürücü fotoğrafları.
--
-- dispatch_job_stop: bir görevin sıralı durakları. Sürücü durak durak ilerler:
--   PENDING → ARRIVED (vardı) → DONE (teslim edildi; alıcı adı, not, foto/imza ile)
-- Görevin "şu anki hedefi" = DONE olmayan en küçük seq'li durak. dispatch_job.dest_* artık
-- görevin SON durağını (nihai varış) tutar; mevcut tek-hedefli görevler tek duraklı olur.
CREATE TABLE dispatch_job_stop (
    id            BIGSERIAL        PRIMARY KEY,
    job_id        BIGINT           NOT NULL REFERENCES dispatch_job(id) ON DELETE CASCADE,
    seq           INT              NOT NULL,
    label         TEXT,
    lat           DOUBLE PRECISION NOT NULL,
    lon           DOUBLE PRECISION NOT NULL,
    status        VARCHAR(12)      NOT NULL DEFAULT 'PENDING',   -- PENDING | ARRIVED | DONE
    arrived_at    TIMESTAMPTZ,
    completed_at  TIMESTAMPTZ,
    pod_recipient TEXT,
    pod_note      TEXT,
    CONSTRAINT uq_job_stop_seq UNIQUE (job_id, seq)
);

-- Var olan görevleri tek duraklı göreve çevir (durumları korunarak).
INSERT INTO dispatch_job_stop (job_id, seq, label, lat, lon, status, arrived_at, completed_at)
SELECT id, 1, dest_label, dest_lat, dest_lon,
       CASE status WHEN 'DONE' THEN 'DONE' WHEN 'ARRIVED' THEN 'ARRIVED' ELSE 'PENDING' END,
       CASE WHEN status IN ('ARRIVED', 'DONE') THEN updated_at END,
       CASE WHEN status = 'DONE' THEN updated_at END
FROM dispatch_job;

ALTER TABLE dispatch_job ADD COLUMN completed_at TIMESTAMPTZ;
UPDATE dispatch_job SET completed_at = updated_at WHERE status = 'DONE';

-- Sürücü geçmişi (son tamamlanan/iptal görevler) için.
CREATE INDEX ix_dispatch_vehicle_recent ON dispatch_job(vehicle_id, created_at DESC);

-- Sürücünün çektiği fotoğraflar ve imzalar. Dosya diskte (vts.photo.dir), satır yalnızca
-- referansı tutar (ses mesajlarıyla aynı model). Yükleme önce yapılır (sahipsiz), sonra
-- kontrol kaydına ya da durağa bağlanır; bir günde bağlanmayanlar ve 90 günü dolanlar silinir.
CREATE TABLE driver_photo (
    id            BIGSERIAL    PRIMARY KEY,
    tenant_id     BIGINT       NOT NULL,
    vehicle_id    BIGINT       NOT NULL REFERENCES vehicle(id) ON DELETE CASCADE,
    ref           VARCHAR(36)  NOT NULL UNIQUE,
    kind          VARCHAR(12)  NOT NULL,                -- PHOTO | SIGNATURE
    content_type  VARCHAR(32)  NOT NULL,
    size_bytes    INT          NOT NULL,
    inspection_id BIGINT       REFERENCES vehicle_inspection(id) ON DELETE CASCADE,
    stop_id       BIGINT       REFERENCES dispatch_job_stop(id) ON DELETE CASCADE,
    created_at    TIMESTAMPTZ  NOT NULL DEFAULT now(),
    CONSTRAINT ck_photo_single_owner CHECK (inspection_id IS NULL OR stop_id IS NULL)
);

CREATE INDEX ix_photo_inspection ON driver_photo(inspection_id) WHERE inspection_id IS NOT NULL;
CREATE INDEX ix_photo_stop ON driver_photo(stop_id) WHERE stop_id IS NOT NULL;
CREATE INDEX ix_photo_created ON driver_photo(created_at);
