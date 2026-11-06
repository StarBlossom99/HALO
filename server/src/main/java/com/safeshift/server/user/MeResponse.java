package com.safeshift.server.user;

/** GET /api/me 응답. */
public record MeResponse(String name, String employeeNo) {
}
