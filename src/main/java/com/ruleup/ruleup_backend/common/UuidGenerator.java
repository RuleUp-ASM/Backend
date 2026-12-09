package com.ruleup.ruleup_backend.common;

import com.github.f4b6a3.uuid.UuidCreator;
import java.util.UUID;

/**
 * 애플리케이션 전역에서 사용하는 ID 생성기.
 * 모든 엔티티의 PK는 UUID v7 (RFC 9562, 시간순 정렬 가능)을 사용한다.
 */
public final class UuidGenerator {
    private UuidGenerator() {}

    /** UUID v7 (시간순 정렬 가능) */
    public static UUID generate() {
        return UuidCreator.getTimeOrderedEpoch();
    }

    /**
     * 그 시각 이후에 만든 UUID v7 의 하한 — {@code id >= lowerBoundAt(t)} 가 {@code created_at >= t} 와 같다
     * (상위 48비트가 밀리초, 바이트 비교 = 부호 없는 비교).
     */
    public static UUID lowerBoundAt(java.time.Instant at) {
        return new UUID((at.toEpochMilli() << 16) | 0x7000L, 0L);
    }
}