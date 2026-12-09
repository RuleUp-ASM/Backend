-- 알림 개인화 — 멤버십별 평소 수동 체크 시각과 맞춤 리마인더 발송 시각.
-- 노션 「알림 개인화 추가」· 테크 스펙 백엔드 3절.
--
-- 행이 없으면 그 멤버십은 08·12·19시 고정 슬롯 대상이다. 매일 03:30 계산 배치가 upsert·삭제한다.
-- FK 를 걸지 않는다 — 탈퇴·종료된 멤버십 행은 계산 배치가 매일 정리하고, 발송 tick 이 멤버십 활성 여부를 다시 본다.
CREATE TABLE `routine_reminder_times` (
  `challenge_member_id` binary(16) NOT NULL COMMENT '멤버십 1행',
  `user_id` binary(16) NOT NULL COMMENT '유저 단위 묶음용 비정규화',
  `usual_minute` smallint NOT NULL COMMENT '대표 행동 시각 — KST 자정 기준 분 0~1439',
  `remind_minute` smallint NOT NULL COMMENT '발송 시각 — 10분 단위 480~1250(08:00~20:50)',
  `sample_count` smallint NOT NULL COMMENT '계산에 쓴 유효 표본 수',
  `spread_minutes` smallint NOT NULL COMMENT '표본 사분위 범위(IQR)',
  `holdout` tinyint NOT NULL DEFAULT '0' COMMENT '1 이면 측정용 대조군 — 행은 두되 발송은 고정 슬롯',
  `computed_at` datetime(3) NOT NULL COMMENT '마지막 계산 시각(UTC)',
  PRIMARY KEY (`challenge_member_id`),
  KEY `idx_reminder_times_tick` (`holdout`,`remind_minute`),
  KEY `idx_reminder_times_user` (`user_id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci COMMENT='맞춤 루틴 리마인더 시각 — 수동 인증 방만';
