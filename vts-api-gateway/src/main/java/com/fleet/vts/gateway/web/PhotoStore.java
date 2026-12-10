package com.fleet.vts.gateway.web;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.UUID;
import java.util.stream.Stream;

/**
 * Sürücü fotoğrafı/imza dosya deposu ({@code vts.photo.dir}). {@link AudioStore} ile aynı model:
 * bayt diskte, DB satırında yalnızca sunucu üretimi UUID referansı; her okuma/silmede referans
 * doğrulanır, böylece istemci dizin dışına çıkamaz. İçerik türü istemcinin beyanından değil
 * dosyanın imzasından (magic bytes) çıkarılır: yalnızca JPEG/PNG/WebP kabul edilir.
 */
@Service
public class PhotoStore {

    /** İstemci fotoğrafı göndermeden önce küçültür; bu yalnızca üst sınır. */
    public static final int MAX_BYTES = 2 * 1024 * 1024;   // application.yml multipart sınırıyla aynı
    static final String UUID_RE = "[a-f0-9]{8}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{12}";

    private final Path dir;

    public PhotoStore(@Value("${vts.photo.dir:/data/photos}") String dir) {
        this.dir = Path.of(dir);
        try {
            Files.createDirectories(this.dir);
        } catch (IOException e) {
            throw new UncheckedIOException("Cannot create photo dir " + dir, e);
        }
    }

    /** Baytların gerçek görüntü türü (image/jpeg, image/png, image/webp) ya da tanınmıyorsa null. */
    public static String sniffType(byte[] b) {
        if (b == null || b.length < 12) {
            return null;
        }
        if ((b[0] & 0xFF) == 0xFF && (b[1] & 0xFF) == 0xD8 && (b[2] & 0xFF) == 0xFF) {
            return "image/jpeg";
        }
        if ((b[0] & 0xFF) == 0x89 && b[1] == 'P' && b[2] == 'N' && b[3] == 'G') {
            return "image/png";
        }
        if (b[0] == 'R' && b[1] == 'I' && b[2] == 'F' && b[3] == 'F'
                && b[8] == 'W' && b[9] == 'E' && b[10] == 'B' && b[11] == 'P') {
            return "image/webp";
        }
        return null;
    }

    public String save(byte[] data) throws IOException {
        String ref = UUID.randomUUID().toString();
        Files.write(dir.resolve(ref), data);
        return ref;
    }

    public byte[] load(String ref) throws IOException {
        if (ref == null || !ref.matches(UUID_RE)) {
            return null;
        }
        Path p = dir.resolve(ref);
        return Files.exists(p) ? Files.readAllBytes(p) : null;
    }

    public void delete(String ref) {
        if (ref == null || !ref.matches(UUID_RE)) {
            return;
        }
        try {
            Files.deleteIfExists(dir.resolve(ref));
        } catch (IOException e) {
            // best-effort: satır yine de silinir; artık dosya orphan taramasında temizlenir
        }
    }

    /** Dizindeki geçerli referans adları (orphan taraması için). */
    public Stream<String> listRefs() throws IOException {
        try (Stream<Path> s = Files.list(dir)) {
            return s.map(p -> p.getFileName().toString()).filter(n -> n.matches(UUID_RE)).toList().stream();
        }
    }

    /** Dosya son değişiklik zamanı (ms) ya da yoksa -1. */
    public long modifiedMillis(String ref) {
        try {
            return Files.getLastModifiedTime(dir.resolve(ref)).toMillis();
        } catch (IOException e) {
            return -1;
        }
    }
}
