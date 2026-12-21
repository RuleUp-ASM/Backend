package com.ruleup.ruleup_backend.common.image;

import com.ruleup.ruleup_backend.common.UuidGenerator;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.nio.ByteBuffer;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/**
 * 비공개 업로드 사진 — 이의 증빙과 고객 문의 사진(#379·#380).
 *
 * <h4>왜 공개 사진과 나누나</h4>
 * 프로필·챌린지 사진은 남에게 보이라고 올리는 것이라 {@code /files/{파일명}} 을 누구나 연다.
 * 증빙·문의 사진은 본인과 운영자만 봐야 하는데 같은 경로를 쓰고 있어, 주소만 알면 로그인 없이
 * 열렸다. 그래서 이 사진들은 {@code /files/} 가 서빙하지 않고({@link ImageFileController}),
 * <b>문의 작성자에게는 문의 상세 응답에 단기 주소를</b>, 운영자에게는 콘솔의 단기 주소를 준다.
 * 앱은 받은 주소를 그대로 그리므로 앱 수정이 필요 없다.
 *
 * <h4>구분은 파일명으로, 옛 파일만 표로</h4>
 * 이미지 한 장 서빙마다 DB 를 보지 않도록 새 업로드는 파일명이 {@value #FILENAME_PREFIX} 로 시작한다.
 * 그 전에 올라와 이미 이의·문의에 붙어 있던 파일은 V25 가 표로 옮겼고, 그 목록은 다시 늘지 않으므로
 * 프로세스마다 한 번 읽어 둔다.
 *
 * <h4>소유 기록과 정리</h4>
 * 업로드마다 행을 남기고, 이의·문의에 붙으면 {@code attached_at} 을 찍는다. 24시간 넘게 붙지 않은
 * 사진은 {@link PrivateImageCleanup} 이 지운다. 붙은 사진은 그 이의·문의가 남아 있는 동안 함께 남는다.
 */
@Component
@RequiredArgsConstructor
public class PrivateImages {

    static final String FILENAME_PREFIX = "p-";

    /** 문의 상세를 보는 동안 살아 있으면 된다. 앱이 상세를 다시 열면 새 주소를 받는다. */
    static final Duration VIEW_TTL = Duration.ofHours(1);

    private final JdbcTemplate jdbc;
    private final ImageObjectStore store;
    private final ImageStorageService storage;

    private volatile Set<String> legacy;

    /**
     * 검증된 사진을 비공개로 저장하고 {@code /files/{파일명}} 주소를 돌려준다.
     *
     * <p><b>행을 먼저 쓰고 바이트를 올린다.</b> 업로드가 실패하면 행만 남고, 정리 배치가 없는 파일을
     * 지우는 것(성공으로 취급)으로 끝난다. 반대 순서면 행을 못 쓴 파일이 아무도 모르는 쓰레기로 남는다.
     */
    public String store(UUID userId, ImageStorageService.ValidatedImage image) {
        String filename = FILENAME_PREFIX + UuidGenerator.generate() + "." + image.ext();
        jdbc.update("INSERT INTO private_image_uploads (filename, user_id) VALUES (?, ?)", filename, bytes(userId));
        store.put(filename, image.bytes(), image.mimeType());
        return storage.urlOf(filename);
    }

    /** {@code /files/} 로 서빙하면 안 되는 파일인가. */
    public boolean isPrivate(String filename) {
        if (filename == null) return false;
        return filename.startsWith(FILENAME_PREFIX) || legacy().contains(filename);
    }

    /**
     * 이의·문의에 붙었다고 적는다 — 호출부의 트랜잭션 안에서. 정리 배치도 같은 행을 잠그고 보므로
     * 둘이 겹치면 한쪽이 기다린다. <b>올린 본인의 사진만</b> 붙는다: 남의 사진 주소를 넣어도 그 사진의
     * 소유도, 아래 단기 주소도 얻지 못한다.
     */
    public void markAttached(UUID userId, Collection<String> urls) {
        for (String filename : filenamesOf(urls)) {
            jdbc.update("UPDATE private_image_uploads SET attached_at = NOW(6) " +
                    "WHERE filename = ? AND user_id = ? AND attached_at IS NULL", filename, bytes(userId));
        }
    }

    /**
     * 본인에게 보여 줄 주소. 본인이 올린 비공개 사진은 단기 주소로 바꾸고, 나머지는 그대로 둔다.
     *
     * <p>로컬 저장소는 단기 주소가 없어 원래 값을 돌려준다 — 개발 환경에서는 {@code /files/} 가 그대로 열린다.
     */
    public List<String> viewUrls(UUID ownerId, List<String> urls) {
        if (urls == null || urls.isEmpty()) return List.of();
        List<String> out = new ArrayList<>(urls.size());
        for (String url : urls) {
            out.add(storage.filenameOf(url)
                    .filter(this::isPrivate)
                    .filter(filename -> ownedBy(filename, ownerId))
                    .flatMap(filename -> store.directUrl(filename, VIEW_TTL))
                    .orElse(url));
        }
        return out;
    }

    private boolean ownedBy(String filename, UUID userId) {
        Integer n = jdbc.queryForObject("SELECT COUNT(*) FROM private_image_uploads WHERE filename = ? AND user_id = ?",
                Integer.class, filename, bytes(userId));
        return n != null && n > 0;
    }

    private List<String> filenamesOf(Collection<String> urls) {
        if (urls == null) return List.of();
        return urls.stream().map(storage::filenameOf).flatMap(Optional::stream).filter(this::isPrivate).toList();
    }

    private Set<String> legacy() {
        Set<String> s = legacy;
        if (s == null) {
            s = Set.copyOf(new HashSet<>(jdbc.queryForList(
                    "SELECT filename FROM private_image_uploads WHERE filename NOT LIKE 'p-%'", String.class)));
            legacy = s;
        }
        return s;
    }

    private static byte[] bytes(UUID id) {
        return ByteBuffer.allocate(16).putLong(id.getMostSignificantBits()).putLong(id.getLeastSignificantBits()).array();
    }
}
