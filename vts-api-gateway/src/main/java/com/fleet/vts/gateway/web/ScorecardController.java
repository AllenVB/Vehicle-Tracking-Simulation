package com.fleet.vts.gateway.web;

import com.fleet.vts.gateway.security.CurrentUser;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Map;

/**
 * Araç/sürücü karnesi (operatör paneli): kiracının tüm araçlarının güvenlik puanı, harf notu
 * ve sıralaması. Hesap {@link ScorecardService}'te — sürücü uygulaması da aynısını kullanır.
 */
@RestController
@RequestMapping("/api/v1/scorecard")
public class ScorecardController {

    private final ScorecardService scorecard;

    public ScorecardController(ScorecardService scorecard) {
        this.scorecard = scorecard;
    }

    @GetMapping
    public List<Map<String, Object>> list(@AuthenticationPrincipal Jwt jwt) {
        return scorecard.ranking(CurrentUser.tenantId(jwt));
    }
}
