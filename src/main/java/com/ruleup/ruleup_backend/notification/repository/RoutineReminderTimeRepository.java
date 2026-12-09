package com.ruleup.ruleup_backend.notification.repository;

import com.ruleup.ruleup_backend.notification.reminder.RoutineReminderTime;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.UUID;

public interface RoutineReminderTimeRepository extends JpaRepository<RoutineReminderTime, UUID> {

    /**
     * 이번 tick 에 발송 시각이 걸린 맞춤 행 — {@code idx_reminder_times_tick (holdout, remind_minute)} 범위 조회.
     * 대조군은 고정 슬롯으로 받으므로 빠진다.
     */
    @Query("SELECT t FROM RoutineReminderTime t WHERE t.holdout = false "
            + "AND t.remindMinute >= :from AND t.remindMinute < :to")
    List<RoutineReminderTime> findSendingBetween(@Param("from") int fromMinute, @Param("to") int toMinute);

    /** 고정 리마인더 배치가 유저 목록으로 맞춤 행을 묶어 읽는다 — {@code idx_reminder_times_user}. */
    @Query("SELECT t FROM RoutineReminderTime t WHERE t.holdout = false AND t.userId IN :userIds")
    List<RoutineReminderTime> findSendingByUserIdIn(@Param("userIds") Collection<UUID> userIds);

    /**
     * 이번 계산에서 손대지 않은 행 — 수동 방이 아니게 됐거나 멤버십이 끝난 것이다. 계산이 끝까지 돌았을
     * 때만 부른다(중간에 죽으면 아직 못 본 멤버십까지 지워진다).
     */
    @Modifying
    @Query("DELETE FROM RoutineReminderTime t WHERE t.computedAt < :before")
    int deleteComputedBefore(@Param("before") Instant before);
}
