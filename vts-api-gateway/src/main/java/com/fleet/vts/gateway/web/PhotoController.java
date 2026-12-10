package com.fleet.vts.gateway.web;

import com.fleet.vts.gateway.security.CurrentUser;
import org.springframework.http.CacheControl;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.io.IOException;
import java.time.Duration;

/**
 * Operatörün sürücü fotoğraflarını (arıza, teslimat kanıtı, imza) görüntülediği uç. JWT'li;
 * yalnızca kendi kiracısının fotoğrafı döner, başkasınınki 404 (varlığı bile sızmaz).
 */
@RestController
@RequestMapping("/api/v1/photos")
public class PhotoController {

    private final PhotoService photos;

    public PhotoController(PhotoService photos) {
        this.photos = photos;
    }

    @GetMapping("/{id}")
    public ResponseEntity<byte[]> get(@AuthenticationPrincipal Jwt jwt, @PathVariable long id) throws IOException {
        return photos.load(id, CurrentUser.tenantId(jwt))
                .map(p -> ResponseEntity.ok()
                        .contentType(MediaType.parseMediaType(p.contentType()))
                        .cacheControl(CacheControl.maxAge(Duration.ofDays(7)).cachePrivate())   // içerik değişmez
                        .header("X-Content-Type-Options", "nosniff")
                        .body(p.data()))
                .orElseGet(() -> ResponseEntity.notFound().build());
    }
}
