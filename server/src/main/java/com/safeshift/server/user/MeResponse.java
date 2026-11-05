package com.safeshift.server.user;

import java.util.List;

/** GET /api/me 응답. 작업자는 구역이 0~1개, 관리자는 담당 구역 전체다. */
public record MeResponse(String name, String employeeNo, List<Zone> zones) {

    /** 구역 id와 이름. */
    public record Zone(long id, String name) {
    }
}
