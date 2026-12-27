package com.blinkut.inventory.api;

import jakarta.servlet.http.HttpServletRequest;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;
import org.springframework.stereotype.Component;

@Component
public class ReservationBuyer {
    public String require(HttpServletRequest request) {
        if (request.getUserPrincipal() instanceof JwtAuthenticationToken jwt && jwt.isAuthenticated()) {
            return jwt.getToken().getSubject();
        }
        throw new Unauthenticated();
    }

    static class Unauthenticated extends RuntimeException {}
}
