package com.ruleup.ruleup_backend.common.image;

import lombok.RequiredArgsConstructor;
import net.javacrumbs.shedlock.spring.annotation.SchedulerLock;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.List;

/**
 * 이의·문의에 붙지 않은 비공개 사진 정리(#379) — 챌린지 사진 정리({@code ChallengeCleanupService})와 같은 방식이다.
 *
 * <ul>
 *   <li>한 건씩 행을 잠그고 다시 확인한 뒤 <b>파일 → 행</b> 순으로 지운다. 파일 삭제가 실패하면 그 건만
 *       롤백돼 행이 남고 다음 회차에 다시 시도된다(#382 와 같은 이유).</li>
 *   <li>지우기 직전에 이의·문의가 그 파일을 실제로 가리키는지 한 번 더 본다. 붙었다는 표시가 어떤
 *       이유로든 빠졌다면 지우지 않고 표시를 채운다 — 잘못 지운 증빙은 되살릴 수 없다.</li>
 * </ul>
 */
@Component
@RequiredArgsConstructor
public class PrivateImageCleanup {

    private static final Logger log = LoggerFactory.getLogger(PrivateImageCleanup.class);

    private static final String UNATTACHED =
            "attached_at IS NULL AND created_at < DATE_SUB(NOW(6), INTERVAL 24 HOUR)";

    private final JdbcTemplate jdbc;
    private final ImageObjectStore store;
    private final TransactionTemplate tx;

    @SchedulerLock(name = "PrivateImageCleanup.runDaily", lockAtMostFor = "PT1H", lockAtLeastFor = "PT1M")
    @Scheduled(cron = "0 50 3 * * *", zone = "Asia/Seoul")
    public void runDaily() {
        cleanupUnattached();
    }

    public void cleanupUnattached() {
        List<String> candidates = jdbc.queryForList(
                "SELECT filename FROM private_image_uploads WHERE " + UNATTACHED + " ORDER BY created_at", String.class);

        int deleted = 0, kept = 0, failed = 0;
        for (String filename : candidates) {
            try {
                Outcome o = tx.execute(status -> purge(filename));
                if (o == Outcome.DELETED) deleted++;
                else if (o == Outcome.KEPT_REFERENCED) kept++;
            } catch (RuntimeException e) {
                failed++;
                log.warn("미제출 비공개 사진 정리 실패 filename={}: {}", filename, e.toString());
            }
        }
        if (deleted > 0 || kept > 0 || failed > 0)
            log.info("미제출 비공개 사진 정리: {}건 삭제, {}건 참조 확인돼 유지, {}건 실패(다음 회차 재시도)",
                    deleted, kept, failed);
    }

    private enum Outcome { DELETED, KEPT_REFERENCED, SKIPPED }

    private Outcome purge(String filename) {
        List<String> row = jdbc.queryForList(
                "SELECT filename FROM private_image_uploads WHERE filename = ? AND " + UNATTACHED + " FOR UPDATE",
                String.class, filename);
        if (row.isEmpty()) return Outcome.SKIPPED;           // 그사이 붙었거나 이미 지워졌다

        if (referenced(filename)) {
            jdbc.update("UPDATE private_image_uploads SET attached_at = NOW(6) WHERE filename = ?", filename);
            log.warn("붙은 표시가 빠진 비공개 사진을 발견해 유지한다 filename={}", filename);
            return Outcome.KEPT_REFERENCED;
        }
        store.delete(filename);                               // 실패하면 예외 → 이 건만 롤백, 행 유지
        jdbc.update("DELETE FROM private_image_uploads WHERE filename = ?", filename);
        return Outcome.DELETED;
    }

    private boolean referenced(String filename) {
        String suffix = "%/files/" + filename;
        Integer n = jdbc.queryForObject(
                "SELECT (SELECT COUNT(*) FROM verification_appeals WHERE imageUrl LIKE ?) " +
                "     + (SELECT COUNT(*) FROM inquiries WHERE image_urls IS NOT NULL " +
                "          AND JSON_SEARCH(image_urls, 'one', ?) IS NOT NULL)",
                Integer.class, suffix, suffix);
        return n != null && n > 0;
    }
}
