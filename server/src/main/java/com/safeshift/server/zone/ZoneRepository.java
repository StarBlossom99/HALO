package com.safeshift.server.zone;

import java.util.List;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;

/** 근무 구역 저장소. */
public interface ZoneRepository extends JpaRepository<Zone, Long> {

    /** 사용 중인 구역을 표시 순서대로. 근무 시작 설문 블록과 담당 구역 고르기에 쓴다. */
    List<Zone> findByActiveTrueOrderBySortOrderAscIdAsc();

    /** 꺼진 구역까지 모두 표시 순서대로. 관리자 구역 관리·필터에 쓴다. */
    List<Zone> findAllByOrderBySortOrderAscIdAsc();

    /** 같은 이름의 구역이 있는지. 비교는 DB 정렬 규칙(대소문자 구분 없음)을 따라 UNIQUE 제약과 같다. */
    boolean existsByName(String name);

    /** 가장 큰 표시 순서. 구역이 없으면 0이다. 순서를 비우고 추가한 구역을 맨 뒤에 둘 때 쓴다(PR #46 리뷰 10). */
    @Query("select coalesce(max(z.sortOrder), 0) from Zone z")
    int maxSortOrder();

    /** [id]가 아닌 구역 중 같은 이름이 있는지. 이름 수정 때 쓴다. */
    boolean existsByNameAndIdNot(String name, Long id);
}
