package com.ruleup.ruleup_backend.notification.reminder;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import lombok.AccessLevel;
import lombok.Getter;
import lombok.NoArgsConstructor;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

import java.time.Instant;
import java.util.UUID;

/**
 * 맞춤 리마인더 시각 ({@code routine_reminder_times}) — 멤버십 1행.
 *
 * <p>행이 없으면 그 멤버십은 08·12·19시 고정 슬롯 대상이다. 행이 있어도 {@link #holdout} 이면
 * 발송은 고정 슬롯이고, 행은 성공률 비교(대조군)를 위해 남겨 둔다.
 */
@Entity
@Table(name = "routine_reminder_times")
@Getter
@NoArgsConstructor(access = AccessLevel.PROTECTED)
public class RoutineReminderTime {

    @Id
    @JdbcTypeCode(SqlTypes.BINARY)
    @Column(name = "challenge_member_id", nullable = false, updatable = false)
    private UUID challengeMemberId;

    @JdbcTypeCode(SqlTypes.BINARY)
    @Column(name = "user_id", nullable = false)
    private UUID userId;

    /** 대표 행동 시각 — KST 자정 기준 분. */
    @Column(name = "usual_minute", nullable = false)
    private int usualMinute;

    /** 발송 시각 — KST 자정 기준 분, 10분 단위. */
    @Column(name = "remind_minute", nullable = false)
    private int remindMinute;

    @Column(name = "sample_count", nullable = false)
    private int sampleCount;

    @Column(name = "spread_minutes", nullable = false)
    private int spreadMinutes;

    @Column(name = "holdout", nullable = false)
    private boolean holdout;

    @Column(name = "computed_at", nullable = false)
    private Instant computedAt;

    public static RoutineReminderTime of(UUID challengeMemberId, UUID userId) {
        RoutineReminderTime t = new RoutineReminderTime();
        t.challengeMemberId = challengeMemberId;
        t.userId = userId;
        return t;
    }

    public void apply(ReminderTimePolicy.Eligible result, boolean holdout, Instant at) {
        this.usualMinute = result.usualMinute();
        this.remindMinute = result.remindMinute();
        this.sampleCount = result.sampleCount();
        this.spreadMinutes = result.spreadMinutes();
        this.holdout = holdout;
        this.computedAt = at;
    }
}
