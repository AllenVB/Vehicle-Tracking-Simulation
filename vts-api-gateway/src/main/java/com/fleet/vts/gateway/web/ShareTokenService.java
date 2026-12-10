package com.fleet.vts.gateway.web;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.security.SecureRandom;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.Base64;
import java.util.List;

/**
 * Müşteri takip linki tokenleri ({@code vehicle_share_token}). Operatör paneli ve sürücü
 * uygulaması aynı token biçimini ve süresini kullansın diye tek yerde üretilir.
 */
@Service
public class ShareTokenService {

    public static final Duration TTL = Duration.ofHours(24);
    private static final int TOKEN_BYTES = 18;          // 24 char base64url, tahmin edilemez

    private final JdbcTemplate jdbc;
    private final SecureRandom rng = new SecureRandom();

    public ShareTokenService(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public record ShareToken(String token, OffsetDateTime expiresAt) {
    }

    /** Her çağrıda yeni, bağımsız bir token üretir (süresi dolunca kendiliğinden geçersizleşir). */
    public ShareToken create(long vehicleId, long tenantId) {
        byte[] bytes = new byte[TOKEN_BYTES];
        rng.nextBytes(bytes);
        String token = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
        OffsetDateTime expiresAt = OffsetDateTime.now().plus(TTL);
        jdbc.update("""
                INSERT INTO vehicle_share_token (vehicle_id, tenant_id, token, expires_at)
                VALUES (?, ?, ?, ?)
                """, vehicleId, tenantId, token, expiresAt);
        return new ShareToken(token, expiresAt);
    }

    /**
     * Aracın en az {@code minRemaining} süresi kalmış geçerli bir tokeni varsa onu döner, yoksa
     * yenisini üretir. Sürücü "Paylaş"a tekrar tekrar bassa da tabloya satır yağmaz ve önceden
     * dağıttığı link çalışmaya devam eder.
     */
    public ShareToken activeOrCreate(long vehicleId, long tenantId, Duration minRemaining) {
        List<ShareToken> live = jdbc.query("""
                        SELECT token, expires_at
                        FROM vehicle_share_token
                        WHERE vehicle_id = ? AND tenant_id = ? AND expires_at > ?
                        ORDER BY expires_at DESC
                        LIMIT 1
                        """,
                (rs, i) -> new ShareToken(rs.getString("token"), rs.getObject("expires_at", OffsetDateTime.class)),
                vehicleId, tenantId, OffsetDateTime.now().plus(minRemaining));
        return live.isEmpty() ? create(vehicleId, tenantId) : live.get(0);
    }
}
