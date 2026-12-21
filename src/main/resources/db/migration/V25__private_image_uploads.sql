-- 비공개 업로드 사진 — 이의 증빙·고객 문의 사진(둘 다 POST /api/v1/appeals/images 로 올라온다).
-- #379 소유 기록·미제출 정리, #380 공개 /files/** 경로 차단.
--
-- 이 표에 있는 파일은 /files/{파일명} 으로 서빙하지 않는다. 문의 작성자는 문의 상세 응답의 단기 주소로,
-- 운영자는 관리자 콘솔의 단기 주소로만 본다. 새 업로드는 파일명이 'p-' 로 시작하고, 그 전에 올라온 파일은
-- 아래 이관분으로만 구분된다.
--
-- attached_at 이 NULL 인 채 24시간이 지나면 정리 배치가 파일과 행을 지운다(이의·문의에 붙지 않은 사진).
-- FK 를 걸지 않는다 — 회원 완전 삭제 스크립트가 이의·문의를 지울 때 순서에 묶이지 않게.
CREATE TABLE `private_image_uploads` (
  `filename` varchar(200) CHARACTER SET ascii COLLATE ascii_bin NOT NULL COMMENT '저장소 파일명(/files/ 뒤)',
  `user_id` binary(16) NOT NULL COMMENT '올린 회원',
  `attached_at` datetime(6) DEFAULT NULL COMMENT '이의·문의에 붙은 시각(NULL = 미제출 — 24시간 뒤 정리 대상)',
  `created_at` datetime(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
  PRIMARY KEY (`filename`),
  KEY `idx_private_uploads_cleanup` (`attached_at`,`created_at`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci COMMENT='비공개 업로드 사진 — 이의 증빙·문의 사진';

-- 이관: 이미 이의·문의에 붙어 있는 사진. 붙지 않은 옛 업로드는 주소를 아는 사람이 올린 본인뿐이라 옮기지 않는다.
INSERT IGNORE INTO `private_image_uploads` (`filename`, `user_id`, `attached_at`)
SELECT SUBSTRING_INDEX(SUBSTRING_INDEX(a.`imageUrl`, '/files/', -1), '?', 1), a.`userId`, NOW(6)
FROM `verification_appeals` a
WHERE a.`imageUrl` LIKE '%/files/%';

INSERT IGNORE INTO `private_image_uploads` (`filename`, `user_id`, `attached_at`)
SELECT SUBSTRING_INDEX(SUBSTRING_INDEX(j.`url`, '/files/', -1), '?', 1), i.`user_id`, NOW(6)
FROM `inquiries` i,
     JSON_TABLE(i.`image_urls`, '$[*]' COLUMNS (`url` varchar(500) PATH '$')) j
WHERE i.`image_urls` IS NOT NULL AND j.`url` LIKE '%/files/%';
