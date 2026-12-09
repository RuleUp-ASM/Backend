package com.ruleup.ruleup_backend.notification;

import com.ruleup.ruleup_backend.notification.domain.NotificationTemplate;
import com.ruleup.ruleup_backend.notification.domain.NotificationType;

import java.time.Instant;
import java.util.Map;
import java.util.UUID;

/**
 * 도메인이 발행하는 알림 이벤트.
 *
 * <p>도메인은 "무엇이 일어났는지"만 알려주고, <b>언제 어떻게 전달할지는 이 모듈이 정한다</b>.
 *
 * <p>{@code params} 가 렌더링과 키 구성의 유일한 입력이다. 엔티티를 넘기지 않는 이유는
 * 적재가 도메인 트랜잭션 안에 있기 때문이다 — 템플릿이 엔티티를 들여다보다 터지면
 * <b>알림 버그가 강퇴 판정을 롤백시킨다</b>(백엔드 4-1).
 *
 * @param title 사람이 쓴 제목. <b>공지·캠페인·운영자 개별 메시지만</b> 값을 갖는다({@link #authored}) —
 *              나머지 타입은 null 이고 {@link NotificationTemplate} 이 렌더한다.
 * @param body 사람이 쓴 본문. 규칙은 {@code title} 과 같다.
 *
 * @param challengeId <b>카운터 귀속 전용</b>. {@code params} 의 챌린지 값과 의미가 다르다 —
 *                    감시자 통지는 챌린지에서 발생하지만 수신자가 방 멤버가 아니라 여기는 null 이다.
 * @param deeplinkOverride 레지스트리 기본 딥링크를 대체한다. <b>대상 종류에 따라 진입점이 갈리는
 *                    소수 타입만 쓴다</b> — 심사 거부는 닉네임·사진이면 프로필 편집으로,
 *                    챌린지 제목·설명이면 그 방 수정 화면으로 가야 해서 하나로 고정할 수 없다.
 * @param targetToken <b>이 기기로만</b> 보내라는 지정. 기기 로그아웃 고지만 쓴다 — 그 고지는
 *                    방금 내려간 기기에 닿아야 하는데, 발송 시점에 유저의 활성 토큰을 조회하면
 *                    이미 새 기기의 것이거나 비어 있다. <b>적재되지 않는다</b>: 전달 힌트일 뿐
 *                    고지의 내용이 아니라서 알림함에 남을 이유가 없다.
 * @param pushExpiresAt 이 시각이 지나면 <b>푸시를 버린다</b>(알림 센터 적재는 그대로). 리마인더처럼 때를 놓치면
 *                    의미가 없는 알림만 쓴다 — 19시 리마인더가 컨슈머 지연으로 21시를 넘기면 야간 보류에 걸려
 *                    다음 날 08:00 에 어제 루틴을 알리게 된다. {@code targetToken} 과 같은 전달 힌트라 적재하지 않는다.
 */
public record NotificationEvent(
        UUID userId,
        NotificationType type,
        String title,
        String body,
        UUID challengeId,
        Map<String, String> params,
        String deeplinkOverride,
        String targetToken,
        Instant pushExpiresAt) {

    public NotificationEvent {
        params = (params == null) ? Map.of() : Map.copyOf(params);
    }

    /**
     * 발행 — <b>문구는 레지스트리가 렌더한다</b>(백엔드 4-1 ①).
     *
     * <p>발행부는 무슨 일이 일어났는지만 {@code params} 로 알려주고 문구는 건드리지 않는다.
     * 제목·본문이 발행 지점마다 흩어져 있으면 기동 시 전 타입 더미 렌더 검증을 할 자리가 없다.
     */
    public static NotificationEvent of(UUID userId, NotificationType type,
                                       Map<String, String> params) {
        return new NotificationEvent(userId, type, null, null, null, params, null, null, null);
    }

    /**
     * 카운터가 뜰 방이 있는 알림. 감시자 통지에는 쓰지 않는다 — 수신자의 「내 챌린지」 목록에
     * 그 방이 없어 카운터가 뜰 자리가 없다.
     */
    public static NotificationEvent forChallenge(UUID userId, NotificationType type,
                                                 UUID challengeId, Map<String, String> params) {
        return new NotificationEvent(userId, type, null, null, challengeId, params, null, null, null);
    }

    /**
     * <b>사람이 쓴 문구</b>로 발행 — 운영자 공지·캠페인·개별 메시지뿐이다. 문장 자체가 내용이라
     * 템플릿으로 환원할 수 없다({@link NotificationTemplate#AUTHORED_TYPES}).
     */
    public static NotificationEvent authored(UUID userId, NotificationType type, String title,
                                             String body, Map<String, String> params) {
        return new NotificationEvent(userId, type, title, body, null, params, null, null, null);
    }

    public NotificationEvent withDeeplink(String deeplink) {
        return new NotificationEvent(userId, type, title, body, challengeId, params, deeplink,
                targetToken, pushExpiresAt);
    }

    public NotificationEvent withParams(Map<String, String> more) {
        java.util.Map<String, String> merged = new java.util.HashMap<>(params);
        merged.putAll(more);
        return new NotificationEvent(userId, type, title, body, challengeId, merged,
                deeplinkOverride, targetToken, pushExpiresAt);
    }

    /**
     * 이 기기로만 보낸다. 기기 로그아웃 고지가 유일한 사용처이며, <b>발행 시점에 붙잡은</b>
     * 토큰이어야 한다 — 발송 시점에는 그 기기가 이미 비활성이라 조회로는 찾을 수 없다.
     */
    public NotificationEvent withTargetToken(String token) {
        return new NotificationEvent(userId, type, title, body, challengeId, params,
                deeplinkOverride, token, pushExpiresAt);
    }

    /** 이 시각이 지나면 푸시를 버린다 — 리마인더 전용. 알림 센터 적재는 그대로다. */
    public NotificationEvent withPushExpiresAt(Instant expiresAt) {
        return new NotificationEvent(userId, type, title, body, challengeId, params,
                deeplinkOverride, targetToken, expiresAt);
    }

    /** 실제 진입 경로 — 재정의가 없으면 레지스트리 값을 쓴다. */
    public String resolvedDeeplink() {
        return (deeplinkOverride != null) ? deeplinkOverride : type.deeplink(params);
    }

    /**
     * 적재할 제목 — 발행부가 준 문구가 있으면 그것, 없으면 레지스트리 렌더 결과다.
     *
     * <p>둘 다 비면 null 을 준다. 적재 단계가 폴백 문구로 메우고 경고를 남긴다 — 여기서
     * 예외를 던지면 알림 문구 하나가 도메인 판정을 되돌린다(백엔드 4-1 ③).
     */
    public String resolvedTitle() {
        return (title != null) ? title : NotificationTemplate.render(type, params).title();
    }

    /** 적재할 본문. 규칙은 {@link #resolvedTitle()} 과 같다. */
    public String resolvedBody() {
        return (body != null) ? body : NotificationTemplate.render(type, params).body();
    }

    public String dedupKey() {
        return type.dedupKey(userId, params);
    }

    public String suppressKey() {
        return type.suppressKey(params);
    }
}
