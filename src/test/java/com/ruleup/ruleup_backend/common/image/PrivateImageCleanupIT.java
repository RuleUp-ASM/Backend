package com.ruleup.ruleup_backend.common.image;

import com.ruleup.ruleup_backend.TestcontainersConfiguration;
import com.ruleup.ruleup_backend.challenge.ChallengeApiSupport;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;

import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.reset;
import static org.mockito.Mockito.verify;
import static org.springframework.security.test.web.servlet.setup.SecurityMockMvcConfigurers.springSecurity;

/**
 * 이의·문의에 붙지 않은 비공개 사진 정리(#379).
 *
 *  - 24시간 넘게 붙지 않은 사진만 파일과 기록을 지운다.
 *  - 붙은 표시가 빠졌어도 이의·문의가 가리키는 사진은 지우지 않고 표시를 채운다.
 *  - 저장소 삭제가 실패하면 기록이 남아 다음 회차에 다시 지운다.
 */
@SpringBootTest
@Import(TestcontainersConfiguration.class)
class PrivateImageCleanupIT extends ChallengeApiSupport {

    @Autowired WebApplicationContext wac;
    @Autowired JdbcTemplate jdbcTemplate;
    @Autowired PrivateImageCleanup cleanup;
    @Autowired PrivateImages privateImages;
    @MockitoSpyBean ImageObjectStore store;

    MockMvc mvc;

    @Override protected MockMvc mvc() { return mvc; }
    @Override protected JdbcTemplate jdbc() { return jdbcTemplate; }

    @BeforeEach
    void setUp() {
        mvc = MockMvcBuilders.webAppContextSetup(wac).apply(springSecurity()).build();
        reset(store);
    }

    private String insert(UUID userId, int hoursAgo, boolean attached) {
        String filename = "p-" + UUID.randomUUID() + ".png";
        jdbcTemplate.update("INSERT INTO private_image_uploads (filename, user_id, attached_at, created_at) " +
                        "VALUES (?, ?, " + (attached ? "NOW(6)" : "NULL") + ", DATE_SUB(NOW(6), INTERVAL ? HOUR))",
                filename, bytes(userId), hoursAgo);
        return filename;
    }

    private int rows(String filename) {
        return jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM private_image_uploads WHERE filename = ?", Integer.class, filename);
    }

    @Test
    @DisplayName("24시간 넘게 붙지 않은 사진만 지운다 — 붙었거나 아직 하루가 안 된 사진은 남는다")
    void deletesOnlyStaleUnattached() throws Exception {
        Member m = member(uniq("priv-clean"));
        String stale = insert(m.id(), 25, false);
        String fresh = insert(m.id(), 2, false);
        String attached = insert(m.id(), 48, true);

        cleanup.cleanupUnattached();

        verify(store).delete(stale);
        assertThat(rows(stale)).isZero();
        verify(store, never()).delete(fresh);
        verify(store, never()).delete(attached);
        assertThat(rows(fresh)).isEqualTo(1);
        assertThat(rows(attached)).isEqualTo(1);
    }

    @Test
    @DisplayName("붙은 표시가 빠졌어도 문의가 가리키는 사진은 지우지 않고 표시를 채운다")
    void referencedPhotoIsKeptEvenWithoutMark() throws Exception {
        Member m = member(uniq("priv-ref"));
        String filename = insert(m.id(), 25, false);
        jdbcTemplate.update("INSERT INTO inquiries (id, user_id, category, origin_category, status, body, image_urls, created_at) " +
                        "VALUES (?, ?, 'VERIFICATION', 'VERIFICATION', 'RECEIVED', '사진 확인 부탁드립니다 열 글자', JSON_ARRAY(?), NOW(3))",
                bytes(UUID.randomUUID()), bytes(m.id()), "http://localhost/files/" + filename);

        cleanup.cleanupUnattached();

        verify(store, never()).delete(filename);
        assertThat(jdbcTemplate.queryForObject(
                "SELECT attached_at IS NOT NULL FROM private_image_uploads WHERE filename = ?", Boolean.class, filename))
                .isTrue();
    }

    @Test
    @DisplayName("저장소 삭제가 한 번 실패하면 기록이 남고, 다음 회차에 다시 지운다")
    void failedDeleteIsRetriedNextRun() throws Exception {
        Member m = member(uniq("priv-retry"));
        String filename = insert(m.id(), 25, false);
        doThrow(new IllegalStateException("S3 down")).when(store).delete(filename);

        cleanup.cleanupUnattached();
        assertThat(rows(filename)).as("실패한 건의 기록은 남는다").isEqualTo(1);

        reset(store);
        cleanup.cleanupUnattached();
        assertThat(rows(filename)).isZero();
    }

    @Test
    @DisplayName("이의·문의에 붙이면 본인 사진만 표시된다 — 남의 사진 주소를 넣어도 그 사진은 정리 대상으로 남는다")
    void markAttachedOnlyForOwner() throws Exception {
        Member owner = member(uniq("priv-own"));
        Member other = member(uniq("priv-oth"));
        String filename = insert(owner.id(), 1, false);
        String url = "http://localhost/files/" + filename;

        privateImages.markAttached(other.id(), java.util.List.of(url));
        assertThat(jdbcTemplate.queryForObject(
                "SELECT attached_at IS NULL FROM private_image_uploads WHERE filename = ?", Boolean.class, filename)).isTrue();

        privateImages.markAttached(owner.id(), java.util.List.of(url));
        assertThat(jdbcTemplate.queryForObject(
                "SELECT attached_at IS NULL FROM private_image_uploads WHERE filename = ?", Boolean.class, filename)).isFalse();
    }
}
