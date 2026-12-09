package com.ruleup.ruleup_backend.notification.domain;

import java.time.Duration;
import java.util.Arrays;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static com.ruleup.ruleup_backend.notification.domain.NotificationParams.*;

/**
 * 알림 타입 레지스트리 <b>29종</b> — 백엔드 테크 스펙 5절, 공통 8절.
 *
 * <p>2026-09-19 {@link #VERIFICATION_FAIL_EXPECTED}(이의 필요) 가 추가돼 24종, 2026-09-28
 * {@link #INVITATION_RECEIVED}(설치 후 가입한 사람이 받은 초대, QA NAV-06) 가 추가돼 25종,
 * 2026-10-13 {@link #ROUTINE_MISSED}(수동 방 미체크) · {@link #DAILY_ROUTINES_COMPLETED}(오늘 루틴 모두 완료) 가
 * 추가돼 27종, 2026-11-11 {@link #OPERATOR_MESSAGE}(운영자 개별 메시지) 가 추가돼 28종,
 * 2026-12-09 {@link #ROUTINE_REMINDER_PERSONAL}(맞춤 시간 리마인더, 노션 「알림 개인화 추가」) 가 추가돼 29종이다.
 * 이 세 타입은 아직 노션 공통 8절 표에 행이 없다.
 *
 * <h4>23종 — 문서와 맞다</h4>
 * 한동안 코드가 문서보다 한 종 앞서 있었다. {@code CS_ANSWERED} 가 앱 운영 정책 §5.5 에만 있고
 * 알림 정책 §4 표에는 없었기 때문인데, <b>2026-09-13 에 세 문서 모두에 행이 추가돼</b>
 * (정책 §4 · 공통 8절 · 백엔드 5-1) 이제 어긋나지 않는다. 마이그레이션 파일명
 * ({@code V34__notification_registry_22_types})의 22 는 그 시점의 숫자라 그대로 둔다 —
 * 적용된 마이그레이션의 이름은 바꾸지 않는다.
 *
 * <p>⚠️ 정책 §4 표의 행 수와 이 enum 의 종 수는 <b>원래 1:1이 아니다</b>. 그 표는 「알림」 단위라
 * 모더레이션 거부가 닉네임·프로필 이미지·챌린지 제목으로 3행인데 코드는
 * {@code MODERATION_REJECTED} 한 종이고, 운영자 공지는 그 표에 행이 없다. 숫자를 맞대 놓고
 * 세지 말고 <b>타입 코드 단위인 공통 8절 표</b>와 대조해야 한다.
 *
 * <h4>테이블이 아니라 코드 enum이다</h4>
 * {@code notification_types} 레지스트리 테이블은 2026-09-08 제거됐다. 타입 코드 · 토글 그룹 ·
 * 딥링크 · {@code pushable} · 억제 인터벌 · 탭이 전부 여기 불변 값으로 있다.
 * <b>대가를 알고 간다</b> — 인터벌의 무배포 변경이 불가능해지고 타입별 킬 스위치가 없어진다.
 * 다만 컨슈머 정지가 더 강한 대체 수단이다: 적재는 계속되고 푸시만 멈추므로 절대 규칙 1을
 * 지키면서 전면 차단이 된다.
 *
 * <h4>두 종류의 키는 층이 다르다</h4>
 * <ul>
 *   <li>{@link #dedupKey} — <b>1회성 멱등.</b> UNIQUE 가 INSERT 단계에서 막는다. 전 타입이 가진다.
 *   <li>{@link #suppressKey} — <b>반복성 억제.</b> 같은 키가 여러 행에 반복해 붙고, 발송 단계에서
 *       {@code pushed_at} 조회로 판정한다. <b>6종만</b> 쓴다.
 * </ul>
 * 하나로 합칠 수 없다. UNIQUE 로 억제까지 하면 두 번째 알림이 <b>알림 센터에도 안 들어가서</b>
 * 절대 규칙 1(모든 알림은 예외 없이 적재된다)을 어긴다.
 *
 * <h4>타입 코드는 구현 이름 기준이다</h4>
 * {@code notifications.type} 이 적재된 값이라 개명은 데이터 마이그레이션이다(공통 8절).
 */
public enum NotificationType {

    // ===== 계정 그룹 13종 =====

    /** 강퇴 확정. 이미 나간 방으로 보낼 수 없어 제재 이력으로 보낸다. */
    CHALLENGE_KICKED(NotificationToggleGroup.ACCOUNT, "ruleup://me/sanctions",
            new String[]{EVENT_KEY}),

    /** 계정 잠금·정지. 사유와 해제일은 제재 이력이 소유한다. */
    ACCOUNT_SANCTION(NotificationToggleGroup.ACCOUNT, "ruleup://me/sanctions",
            new String[]{EVENT_KEY}),

    /** 휴면 전환 예고. */
    DORMANCY_NOTICE(NotificationToggleGroup.ACCOUNT, "ruleup://home",
            new String[]{EVENT_KEY}),

    /** 장기 미접속 탈퇴 예고. */
    INACTIVE_WITHDRAWAL_NOTICE(NotificationToggleGroup.ACCOUNT, "ruleup://home",
            new String[]{EVENT_KEY}),

    /**
     * 심사 거부 — 닉네임·프로필 사진은 같은 편집 화면이라 한 타입으로 충분하다.
     * 챌린지 제목·설명 거부만 진입점이 달라 발행부가 딥링크를 재정의한다.
     *
     * <p>키에 {@code event_key} 를 함께 넣는다. {@code target_key}(=nickname) 하나로 두면
     * UNIQUE 가 <b>평생</b> 두 번째 거부를 막아 재제출 후 거부가 알림함에 들어가지 않는다.
     */
    MODERATION_REJECTED(NotificationToggleGroup.ACCOUNT, "ruleup://profile/edit",
            new String[]{TARGET_KEY, EVENT_KEY}),

    /** 챌린지 대표 이미지 삭제. 같은 방에서 재발할 수 있어 {@code event_key} 를 함께 넣는다. */
    CHALLENGE_IMAGE_REMOVED(NotificationToggleGroup.ACCOUNT,
            "ruleup://challenges/{challenge_id}/edit",
            new String[]{CHALLENGE_ID, EVENT_KEY}),

    /**
     * 인증 권한 재허용 요청 — <b>방별</b> 인증 권한이라 딥링크가 방 설정이다(공통 8절 정정).
     *
     * <p>억제 키에 {@code challenge_id} 를 넣은 것이 핵심이다(9/8 변경). 유저 단위 24h 로 두면
     * <b>2개 방에서 권한이 막힌 유저가 한쪽 알림만 받고 다른 방은 2사이클 내 미해소로 강퇴</b>된다.
     */
    PERMISSION_REGRANT_REQUIRED(NotificationToggleGroup.ACCOUNT,
            "ruleup://challenges/{challenge_id}/setup",
            new String[]{EVENT_KEY},
            new String[]{PERMISSION, CHALLENGE_ID}, Duration.ofHours(24)),

    /**
     * 부정행위 검출 — 검출 1회가 곧 강퇴·영구 차단이다.
     *
     * <p>진입점은 <b>제재 이력으로 확정</b>됐다(공통 #18 종결, 2026-09-13). 별도
     * {@code me/cheat-history} 를 만들지 않는다 — {@code GET /users/me/sanctions} 의 자동 제재
     * 트랙이 이미 검출 건을 그릴 수 있게 내린다({@code reasonCode = CHEAT_DETECTED} ·
     * {@code permanent = true} · 방 제목 · 발생 시각).
     *
     * <p>#18 이 남겨 둔 「이의 기한 경과 안내까지 수행할 화면이 필요하다」는 요구는 <b>다른
     * 결정으로 이미 해소됐다</b>. 그 API 계약이 「열람 전용이며 이의 제기 버튼을 두지 않는다 —
     * 강퇴는 CS 문의로만 다툰다」로 정리했으므로, 부정행위 강퇴를 다투는 경로는 이의가 아니라
     * CS 문의({@link #CS_ANSWERED})다. 화면 하나를 더 만들 이유가 없다.
     */
    CHEAT_DETECTED(NotificationToggleGroup.ACCOUNT, "ruleup://me/sanctions",
            new String[]{EVENT_KEY}),

    /**
     * 이의 처리 결과. 이의 <b>상세</b>로 보내는 편이 낫지만 단건 조회 API 가 없어 현황 목록으로 간다.
     */
    APPEAL_RESULT(NotificationToggleGroup.ACCOUNT, "ruleup://me/appeals",
            new String[]{APPEAL_ID}),

    /** 약관 개정. 개별 약관 상세로 보내면 나머지 재동의 항목을 놓치므로 동의 목록으로 보낸다. */
    TERMS_UPDATED(NotificationToggleGroup.ACCOUNT, "ruleup://settings/agreements",
            new String[]{EVENT_KEY}),

    /**
     * 기기 로그아웃 — <b>딥링크 없음</b>. 이 알림을 받는 순간 그 기기는 로그아웃 상태라
     * 어디로 보내도 로그인 벽에 막힌다. 탭하면 클라이언트가 알림함으로 폴백한다.
     */
    DEVICE_LOGGED_OUT(NotificationToggleGroup.ACCOUNT, null,
            new String[]{EVENT_KEY}),

    /**
     * 받은 초대 — 앱이 없던 사람이 초대 링크로 설치·가입하면 그 초대를 알림함에 남긴다(09-28 결정, QA NAV-06).
     * 가입 화면 흐름은 일반 가입과 같으므로, 받은 초대로 돌아갈 자리가 알림함뿐이다.
     * 딥링크는 발행부가 받은 초대 링크(챌린지·감시자·친구)로 재정의한다. 가입당 한 번이다.
     */
    INVITATION_RECEIVED(NotificationToggleGroup.ACCOUNT, "ruleup://home",
            new String[]{EVENT_KEY}),

    /**
     * CS 답변 등록 — 앱 운영 정책 § 5.5(분류 일반 · 토글 계정 · 중복 인터벌 없음).
     *
     * <p><b>딥링크가 가리킬 화면은 실재한다</b> — 앱 운영 정책 § 5.9 의 「내 문의 내역」·
     * 「문의 상세 · 답변 완료」가 그것이다. 받침 화면이 없어 확정 목적지로 못 보내는
     * {@link #CHEAT_DETECTED} 와는 상황이 반대이고, 그래서 이쪽은 확정값을 그대로 쓴다.
     * 남은 것은 정책 §4 · 공통 8절 표에 행을 추가하는 문서 작업뿐이다.
     *
     * <p>억제 인터벌을 두지 않는다. 문의 하나에 답변은 하나뿐이고({@code inquiry_id} 가 곧
     * 멱등 키다) 여러 건을 접수한 사람은 <b>건마다 답을 받아야</b> 어느 문의가 처리됐는지 안다.
     *
     * <p>알림 정책 § 4 표에는 아직 이 행이 없다 — 앱 운영 정책의 미결 사항이 「CS 답변 행 추가
     * 필요」로 남겨 둔 그 값이며, 여기 속성은 그 제안값 그대로다.
     */
    CS_ANSWERED(NotificationToggleGroup.ACCOUNT, "ruleup://me/inquiries/{inquiry_id}",
            new String[]{INQUIRY_ID}),

    /**
     * 운영자가 <b>한 사람에게</b> 직접 쓴 메시지 — 관리자 콘솔 「회원에게 알림 보내기」(2026-11-11).
     *
     * <p>이의 사유 칸에 문의를 적는 등 답할 통로가 없는 사람에게 운영자가 먼저 말을 건다. 공지와 같이
     * <b>사람이 쓴 문장이 곧 내용</b>이라 템플릿이 없다({@link NotificationTemplate#AUTHORED_TYPES}).
     * 공지(전원 팬아웃)와 달리 받는 사람이 한 명이고 알림 탭에 쌓인다.
     *
     * <p>계정 그룹이다 — CS 답변과 같은 성격의 운영 연락이라 같은 토글을 따른다. 딥링크는 두지 않는다:
     * 받침 화면이 없고, 없으면 앱이 알림함에 머문다. 앱은 모르는 타입도 목록에 제목·본문으로 세우므로
     * <b>앱 수정 없이</b> 보인다. 멱등 키는 보낼 때마다 새로 만드는 {@code message_id} 다.
     */
    OPERATOR_MESSAGE(NotificationToggleGroup.ACCOUNT, null, new String[]{MESSAGE_ID}),

    // ===== 챌린지 그룹 11종 =====

    /**
     * 수동 인증 방에서 그날 체크하지 않고 하루가 지났다 — 귀속일 다음 날 자정 직후에 한 번.
     *
     * <p>수동 방은 미체크 날에 판정 행이 생기지 않는다. 그래서 실패 예정·확정 알림이 <b>하나도</b>
     * 가지 않았고, 사용자는 놓친 줄도 몰랐다. 행이 없으니 {@code verification_id} 대신
     * {@code (challenge_id, date)} 가 멱등 키다. 자동 방은 {@link #VERIFICATION_FAIL_EXPECTED} 가 같은 몫을 한다.
     */
    ROUTINE_MISSED(NotificationToggleGroup.CHALLENGE, "ruleup://challenge/{challenge_id}",
            new String[]{CHALLENGE_ID, DATE}),

    /**
     * 오늘 해야 할 루틴을 전부 성공한 순간 — 하루 한 번. 특정 방이 아니라 하루 전체라 홈으로 보낸다.
     *
     * <p>「해야 할 루틴」은 그날 판정 대상이고 <b>목표 달성형</b>인 것이다. 규칙 지키기형은 하루가 끝나야
     * (실은 이틀 뒤 확정에서야) 성공이 되므로 당일에 「완료」라 부를 수 없어 셈에서 뺀다.
     */
    DAILY_ROUTINES_COMPLETED(NotificationToggleGroup.CHALLENGE, "ruleup://home",
            new String[]{DATE}),

    /**
     * 인증 판정 결과 — 방 상세의 「오늘」 카드. 앱에 인증 상세 단독 화면이 없다.
     *
     * <p>딥링크는 {@code ruleup://challenge/{id}} (단수) 다 — 2026-09-19 Android 와 합의한 계약값이다
     * (QA NOTI-15). 다른 챌린지 그룹 타입의 {@code challenges/} 는 아직 정합 전이다.
     *
     * <p>멱등 키는 {@code (verification_id, variant)} 다. 한 판정이 결과를 바꿀 수 있어서다 — 수동 체크
     * (MANUAL_SUCCESS)를 당일 취소하면 같은 행이 이틀 뒤 CONFIRMED_FAILURE 로 굳는다. 키가
     * {@code verification_id} 하나였을 때는 실패 확정이 앞선 성공 알림의 UNIQUE 에 막혀 조용히 사라졌다.
     * 같은 변형의 재발행(재 sync·취소 후 재체크·배치 재실행)은 그대로 한 번이다.
     */
    VERIFICATION_RESULT(NotificationToggleGroup.CHALLENGE, "ruleup://challenge/{challenge_id}",
            new String[]{VERIFICATION_ID, VARIANT}),

    /**
     * 실패 예정 진입 — 「이의제기가 필요해요」(QA NOTI-16). 탭하면 <b>이의를 낼 수 있는 화면</b>으로 간다.
     *
     * <p>목적지는 <b>캘린더 일자 상세</b>다(2026-09-21 변경). 이의 버튼이 실재하는 화면이 거기뿐이라서다 —
     * {@code GET /me/calendar/{date}} 가 그날 건마다 {@code appeal.eligible}·기한을 함께 내리고
     * (마이프로필·캘린더 스펙 6.4) 화면이 그 값으로 버튼을 그린다. 직전 값 {@code ruleup://appeal/...} 은
     * 서버가 혼자 정한 경로라 앱에 받는 자리가 없었고, 탭하면 이의 <b>내역</b>으로 떨어졌다.
     * 내역은 이미 낸 이의를 보는 곳이지 낼 수 있는 곳이 아니다.
     *
     * <p>그래서 {@code date}(귀속일) 가 파라미터에 들어간다. 멱등 키는 {@code verification_id} 그대로다 —
     * 키에 날짜를 더하면 같은 건에 두 번 적재될 길이 열린다.
     *
     * <p>{@link #VERIFICATION_RESULT} 의 변형으로 두지 않는다. 타입이 다르면 앱이 목적지를 타입으로 가를 수
     * 있고, 처음 이렇게 나눈 이유였던 멱등 키 충돌(실패 예정이 이틀 뒤 「실패로 확정됐어요」를 막음)도 따로 막힌다.
     */
    VERIFICATION_FAIL_EXPECTED(NotificationToggleGroup.CHALLENGE, "ruleup://me/calendar/{date}",
            new String[]{VERIFICATION_ID}),

    /**
     * 연속 실패 경고 — 강퇴 직전 고지다.
     *
     * <p>인터벌 <b>24시간 확정</b>(백엔드 5-1 의 유일한 미정값, 2026-09-08 결정 → 2026-09-13
     * 알림 정책 §4 표에 반영). 억제 키가 {@code (challenge_id, routine_id)} 라 <b>방마다 따로</b>
     * 울리므로 이 억제가 막는 것은 「같은 방 같은 루틴의 경고가 하루에 두 번」뿐이다. 정책 §7 의
     * 기본값과도 같다.
     */
    CONSECUTIVE_FAILURE_WARNING(NotificationToggleGroup.CHALLENGE,
            "ruleup://challenges/{challenge_id}",
            new String[]{EVENT_KEY},
            new String[]{CHALLENGE_ID, ROUTINE_ID}, Duration.ofHours(24)),

    /** 챌린지 시작·종료. 진입점이 같아 한 타입이고 {@code phase} 로 가른다. */
    CHALLENGE_LIFECYCLE(NotificationToggleGroup.CHALLENGE, "ruleup://challenges/{challenge_id}",
            new String[]{CHALLENGE_ID, PHASE}),

    /** 감시자 초대 만료 — 초대를 보낸 생성자에게 간다. */
    WATCHER_INVITATION_EXPIRED(NotificationToggleGroup.CHALLENGE,
            "ruleup://challenges/{challenge_id}/watchers",
            new String[]{CHALLENGE_ID, WATCHER_ID}),

    /**
     * 매너 온도 티어 변동. <b>키에 {@code challenge_id} 를 넣으면 안 된다</b> — 유저 단위 점수라
     * 넣으면 3개 방 참여자가 같은 승급 알림을 3번 받는다.
     *
     * <p>{@code direction} 하나로 두면 UNIQUE 가 평생 두 번째 승급을 막으므로
     * {@code event_key}(티어 변동 이력 id)를 함께 넣는다.
     */
    TIER_CHANGED(NotificationToggleGroup.CHALLENGE, "ruleup://me/tier",
            new String[]{DIRECTION, EVENT_KEY}),

    /** 티어 경계 근접 — <b>1주</b> 억제. 억제 키에도 {@code challenge_id} 를 넣지 않는다. */
    TIER_BOUNDARY_NEAR(NotificationToggleGroup.CHALLENGE, "ruleup://me/tier",
            new String[]{EVENT_KEY},
            new String[]{DIRECTION}, Duration.ofDays(7)),

    /**
     * 감시자에게 가는 실패 통지 — <b>수신자가 방 멤버가 아니다</b>. 그래서 방 상세가 아니라
     * 수신 관리 화면으로 보내고, {@code notifications.challenge_id} 도 NULL 로 둔다
     * (감시자의 「내 챌린지」 목록에 그 방이 없어 카운터가 뜰 자리가 없다).
     */
    PENALTY_FAILURE_SHARED(NotificationToggleGroup.CHALLENGE, "ruleup://watching/notices/{notice_id}",
            new String[]{EVENT_KEY},
            new String[]{CHALLENGE_ID, ROUTINE_ID, TARGET_USER_ID}, Duration.ofHours(24)),

    /** 감시자가 남긴 응원 반응 — 수신자는 감시자가 아니라 <b>실패 당사자</b>다. */
    WATCHER_REACTION(NotificationToggleGroup.CHALLENGE, "ruleup://me/calendar",
            new String[]{EVENT_KEY},
            new String[]{CHALLENGE_ID, SENDER_ID}, Duration.ofHours(24)),

    // ===== 그룹 없음 3종 =====

    /**
     * 루틴 리마인더 — 08:00 · 12:00 · 19:00 KST. <b>그룹 토글이 없다</b>(상시).
     *
     * <p>키에 슬롯이 있어 억제가 불필요하다. 멀티 태스크 중복 실행은 이 UNIQUE 하나로 막으며
     * ShedLock 이 필요 없는 이유다.
     */
    ROUTINE_REMINDER(NotificationToggleGroup.NONE, "ruleup://challenges/{challenge_id}",
            new String[]{DATE, SLOT}),

    /**
     * 맞춤 시간 루틴 리마인더 — 멤버십별 평소 체크 시각 30분 전(노션 「알림 개인화 추가」).
     * 그룹 토글이 없다(상시) — 기존 리마인더와 같은 마스터·음소거 규칙을 따른다.
     *
     * <p>키의 {@code slot} 이 {@code P{HHmm}}(tick) 이라 억제가 불필요하다. 앱은 모르는 타입을 범용
     * 경로(title·body·deeplink)로 표시하므로 앱 배포 없이 나간다.
     */
    ROUTINE_REMINDER_PERSONAL(NotificationToggleGroup.NONE, "ruleup://challenges/{challenge_id}",
            new String[]{DATE, SLOT}),

    /**
     * 운영자 공지 — 공지 탭에 적재하고 푸시도 발송한다(2026-09-18, QA NOTI-14).
     * 별도 그룹 토글은 없으며 마스터 토글·읽음·야간 보류 규칙을 따른다.
     */
    ANNOUNCEMENT(NotificationToggleGroup.NONE, NotificationTab.ANNOUNCEMENT, true, null,
            new String[]{ANNOUNCEMENT_ID}, null, null),

    // ===== 마케팅 1종 =====

    /**
     * 광고성 프로모션 — 수신 동의자에게 08~21시에만. 딥링크는 캠페인이 발행 시 재정의한다.
     *
     * <p>인터벌은 캠페인별이라고 스펙이 적었으나 캠페인 레지스트리가 아직 없다. 억제 키가
     * {@code campaign_id} 라 <b>새 캠페인은 이전 캠페인에 막히지 않으므로</b>, 여기 24시간은
     * 한 캠페인 안의 중복 발송만 막는다.
     */
    MARKETING(NotificationToggleGroup.MARKETING, null,
            new String[]{EVENT_KEY},
            new String[]{CAMPAIGN_ID}, Duration.ofHours(24));

    private final NotificationToggleGroup toggleGroup;
    private final NotificationTab tab;
    private final boolean pushable;
    private final String deeplinkTemplate;
    private final String[] dedupParams;
    private final String[] suppressParams;
    private final Duration suppressInterval;

    NotificationType(NotificationToggleGroup toggleGroup, String deeplinkTemplate,
                     String[] dedupParams) {
        this(toggleGroup, NotificationTab.NOTIFICATION, true, deeplinkTemplate,
                dedupParams, null, null);
    }

    NotificationType(NotificationToggleGroup toggleGroup, String deeplinkTemplate,
                     String[] dedupParams, String[] suppressParams, Duration suppressInterval) {
        this(toggleGroup, NotificationTab.NOTIFICATION, true, deeplinkTemplate,
                dedupParams, suppressParams, suppressInterval);
    }

    NotificationType(NotificationToggleGroup toggleGroup, NotificationTab tab, boolean pushable,
                     String deeplinkTemplate, String[] dedupParams,
                     String[] suppressParams, Duration suppressInterval) {
        this.toggleGroup = toggleGroup;
        this.tab = tab;
        this.pushable = pushable;
        this.deeplinkTemplate = deeplinkTemplate;
        this.dedupParams = dedupParams;
        this.suppressParams = suppressParams;
        this.suppressInterval = suppressInterval;
    }

    // ===== 레지스트리 속성 =====

    public NotificationToggleGroup toggleGroup() {
        return toggleGroup;
    }

    public NotificationTab tab() {
        return tab;
    }

    /**
     * 큐에 넣을지. <b>현재는 23종 전부 true</b> 다 — 운영 공지도 푸시한다
     * (2026-09-18 결정, {@code docs/notification/spec-alignment.md}).
     *
     * <p>이 주석이 한동안 「공지만 false」로 남아 있었다. 값은 바뀌었는데 설명이 안 바뀌어서,
     * 푸시가 안 온다는 제보를 조사할 때 여기서 「공지는 원래 안 나간다」고 접고 실제 원인을
     * 더 안 보게 만든다. 값을 바꿀 때 이 문장을 같이 고친다.
     */
    public boolean isPushable() {
        return pushable;
    }

    /** null 이면 인터벌 억제를 적용하지 않는다 — 23종 중 6종만 값이 있다. */
    public Duration suppressInterval() {
        return suppressInterval;
    }

    /**
     * 치환 전 원본 템플릿. 기동 검증이 치환자 이름을 확인하는 데 쓴다 — 렌더된 결과에는
     * 자리가 남아 있지 않아 오타를 볼 수 없다.
     */
    public String deeplinkTemplate() {
        return deeplinkTemplate;
    }

    // ===== 키 =====

    /**
     * 발행 멱등 키 — {@code {TYPE}:{userId}:{식별자}}. 전 타입이 선언하고 있다.
     *
     * <p><b>파라미터가 하나라도 비면 null 을 준다 — 예외를 던지지 않는다.</b> 적재가 도메인
     * 트랜잭션 안에 있으므로 여기서 던지면 알림 파라미터 누락이 강퇴 판정을 롤백시킨다(4-1).
     * 키가 없으면 멱등 보호만 잃고 적재는 그대로 되므로 절대 규칙 1 은 지켜진다.
     * 발행부의 실수는 발행 시점 경고 로그로 드러난다.
     *
     * <p>빈 값을 조용히 이어 붙이지 않는 것도 같은 이유다 — 서로 다른 사건이 같은 키를 갖게 되면
     * UNIQUE 가 뒤 사건의 <b>적재 자체를</b> 삼켜 규칙 1 위반이 조용히 일어난다.
     */
    public String dedupKey(UUID userId, Map<String, String> params) {
        String id = join(dedupParams, params);
        return id == null ? null : name() + ":" + userId + ":" + id;
    }

    /** 인터벌 억제 키 — {@code {TYPE}:{식별자}}. 억제를 쓰지 않는 타입은 <b>null</b> 이다. */
    public String suppressKey(Map<String, String> params) {
        if (suppressParams == null) return null;
        String id = join(suppressParams, params);
        return id == null ? null : name() + ":" + id;
    }

    /** 선언한 파라미터를 순서대로 잇는다. 하나라도 비면 null. */
    private String join(String[] keys, Map<String, String> params) {
        StringBuilder sb = new StringBuilder();
        for (String key : keys) {
            String value = (params == null) ? null : params.get(key);
            if (value == null || value.isBlank()) return null;
            if (!sb.isEmpty()) sb.append(':');
            sb.append(value);
        }
        return sb.toString();
    }

    // ===== 딥링크 =====

    /**
     * {@code {param}} 을 치환한 진입 경로. 필요한 값이 없으면 <b>링크를 주지 않는다</b> —
     * 깨진 경로로 보내느니 클라이언트가 알림함으로 폴백하는 편이 낫다.
     */
    public String deeplink(Map<String, String> params) {
        return Placeholders.render(deeplinkTemplate, params);
    }

    /**
     * DB 에 저장된 문자열을 타입으로. <b>모르는 값이면 empty</b> 다 — 타입 추가가 DDL 없이
     * 가능해야 하므로, 롤백 후 남은 행 때문에 알림함이 깨지면 안 된다.
     */
    public static Optional<NotificationType> find(String raw) {
        if (raw == null) return Optional.empty();
        return Arrays.stream(values()).filter(t -> t.name().equals(raw)).findFirst();
    }

}
